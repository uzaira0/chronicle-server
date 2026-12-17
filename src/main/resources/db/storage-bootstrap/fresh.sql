-- Empty, isolated PG19 target only. Execute this and storage.list in one owner transaction.
-- The operator provisions pg_tde, a separate database key and the service roles first.
SET LOCAL search_path = pg_catalog, public, pg_temp;
DO $$
BEGIN
    IF NOT (SELECT rolsuper FROM pg_roles WHERE rolname = current_user)
       OR current_user <> session_user
       OR current_setting('server_version_num')::integer / 10000 <> 19
       OR current_setting('default_table_access_method') <> 'tde_heap'
       OR NOT EXISTS (SELECT FROM pg_extension WHERE extname = 'pg_tde' AND extnamespace = 'public'::regnamespace)
       OR EXISTS (SELECT FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
                  WHERE n.nspname !~ '^pg_' AND n.nspname <> 'information_schema'
                    AND (n.nspname, c.relname) <> ('chronicle_secret_generation', 'chronicle_generated_key')
                    AND c.relkind IN ('r','p','v','m','S','f'))
       OR to_regnamespace('chronicle_v17') IS NOT NULL THEN
        RAISE EXCEPTION 'Expected an empty encrypted PostgreSQL 19 database';
    END IF;
    IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname = 'chronicle_app' AND rolcanlogin
                   AND NOT (rolsuper OR rolbypassrls OR rolcreaterole))
       OR pg_has_role('chronicle_app', 'chronicle_admin', 'MEMBER')
       OR pg_has_role('chronicle_app', current_user, 'MEMBER')
       OR has_schema_privilege('chronicle_app', 'public', 'CREATE') THEN
        RAISE EXCEPTION 'Unsafe PG19 request role';
    END IF;
END $$;

-- An interrupted offline recovery may have created only the partition owner.
DO $$
BEGIN
    IF to_regrole('chronicle_maintenance') IS NULL THEN
        CREATE ROLE chronicle_maintenance NOLOGIN;
    ELSIF EXISTS (SELECT FROM pg_roles WHERE rolname = 'chronicle_maintenance'
                  AND (rolcanlogin OR rolsuper OR rolbypassrls OR rolcreaterole OR rolcreatedb OR rolreplication))
       OR EXISTS (SELECT FROM pg_auth_members WHERE 'chronicle_maintenance'::regrole IN (roleid, member))
       OR EXISTS (SELECT FROM pg_shdepend WHERE refclassid = 'pg_authid'::regclass
                  AND refobjid = 'chronicle_maintenance'::regrole) THEN
        RAISE EXCEPTION 'Expected an unused non-login partition owner';
    END IF;
END $$;
ALTER DEFAULT PRIVILEGES IN SCHEMA public REVOKE ALL ON TABLES FROM chronicle_app, chronicle_admin, chronicle;
ALTER DEFAULT PRIVILEGES IN SCHEMA public REVOKE ALL ON SEQUENCES FROM chronicle_app, chronicle_admin, chronicle;
ALTER DEFAULT PRIVILEGES IN SCHEMA public REVOKE ALL ON FUNCTIONS FROM chronicle_app, chronicle_admin, chronicle;

CREATE EXTENSION pgcrypto WITH SCHEMA public;
CREATE EXTENSION pg_stat_statements WITH SCHEMA public;

SET LOCAL check_function_bodies = off;
\ir controls.sql
SET LOCAL check_function_bodies = on;

-- Only researcher-writable statuses belong in the row. Erasure is derived when reading.
ALTER TABLE ONLY public.study_participants
    DROP CONSTRAINT study_participants_participation_status_check,
    ADD CONSTRAINT study_participants_participation_status_check CHECK (
        participation_status IN ('ENROLLED', 'NOT_ENROLLED', 'PAUSED', 'COLLECTION_COMPLETED')
    );

-- Preserve the original proof on the immutable decision without retaining the study disclosure.
-- The 8 MiB phone response includes base64 and an escaped JSON revision.
-- Reserve 64 KiB before encoding for the decision, signature, envelope and response fields.
ALTER TABLE ONLY public.studies ADD CONSTRAINT study_receipt_size CHECK (
    settings -> 'DataCollection' IS NULL OR
    octet_length(to_jsonb(jsonb_build_array(settings -> 'DataCollection', modules,
        settings -> 'ParticipantPolicy', settings #> '{Withdrawal,mode}')::text)::text) <= 6225920
);
ALTER TABLE ONLY public.participant_collection_acknowledgment
    ADD COLUMN signing_generation bigint,
    ADD COLUMN receipt_signature bytea,
    ADD CONSTRAINT participant_collection_ack_proof CHECK (
        (receipt_provenance = 1 AND signing_generation IS NULL AND receipt_signature IS NULL)
        OR (receipt_provenance IN (2, 3) AND signing_generation IS NOT NULL AND signing_generation > 0
            AND receipt_signature IS NOT NULL AND octet_length(receipt_signature) = 64
            AND evidence_access_code_id IS NOT NULL AND evidence_api_key_id IS NOT NULL
            AND acknowledged_ns IS NOT NULL AND settings_version IS NOT NULL AND manifest_digest IS NOT NULL)
    );
ALTER TABLE ONLY public.participant_collection_acknowledgment ALTER COLUMN receipt_signature SET STATISTICS 0;

INSERT INTO public.participant_token_keys (key_bytes) VALUES (public.gen_random_bytes(32));
-- Seed only a new installation. Historical conversion keeps the high-water marks.
INSERT INTO public.id_gen (partition_index, msb, lsb)
SELECT partition_index, 0, -9223372036854775808
FROM generate_series(0, 65535) AS partition_index;
