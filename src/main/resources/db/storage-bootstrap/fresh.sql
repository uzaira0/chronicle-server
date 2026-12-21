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

-- What the separated data types work (19 Dec 2026) adds to the study records: a participant limit, each participant's
-- history (pauses, shared-phone answers, a new phone model under the same enrollment, silence form answers), dated
-- study-team notes and the server's own running record. Study erasure removes every row through study_id.

ALTER TABLE public.study_limits
    ADD COLUMN participant_limit integer CHECK (participant_limit IS NULL OR participant_limit BETWEEN 1 AND 100000);

CREATE TABLE public.participant_history (
    history_id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    study_id uuid NOT NULL,
    participant_id text NOT NULL,
    random_device_id uuid,
    occurred_at timestamptz NOT NULL,
    recorded_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    event_kind text NOT NULL CHECK (event_kind IN ('PARTICIPATION_STATUS', 'SHARED_DEVICE', 'DEVICE_MODEL', 'SILENCE_FORM')),
    platform text CHECK (platform IN ('android', 'ios')),
    value_before text CHECK (octet_length(value_before) <= 1024),
    value_after text NOT NULL CHECK (octet_length(value_after) <= 4096),
    CHECK ((event_kind IN ('DEVICE_MODEL', 'SILENCE_FORM')) <= (random_device_id IS NOT NULL)),
    FOREIGN KEY (study_id, participant_id) REFERENCES public.study_participants ON DELETE CASCADE
) USING tde_heap;
CREATE INDEX participant_history_participant_idx ON public.participant_history (study_id, participant_id, occurred_at);

-- The dated notes below replace the single free-text participant_notes field.
DROP VIEW public.study_participants_with_withdrawals;
ALTER TABLE public.study_participants DROP COLUMN participant_notes;
CREATE VIEW public.study_participants_with_withdrawals WITH (security_invoker='true') AS
 WITH withdrawals AS (
         SELECT mobile_withdrawal_requests.study_id,
            mobile_withdrawal_requests.participant_id,
            min(mobile_withdrawal_requests.created_at) AS withdrawn_at
           FROM public.mobile_withdrawal_requests
          GROUP BY mobile_withdrawal_requests.study_id, mobile_withdrawal_requests.participant_id
        )
 SELECT study_id,
    participant_id,
    COALESCE(p.candidate_id, '00000000-0000-0000-0000-000000000000'::uuid) AS candidate_id,
        CASE
            WHEN (w.withdrawn_at IS NOT NULL) THEN 'NOT_ENROLLED'::text
            ELSE p.participation_status
        END AS participation_status,
    p.participant_tags,
    p.processing_blocked_at,
    p.processing_block_reason,
    p.processing_blocked_by,
    w.withdrawn_at,
    COALESCE(p.status_revision, (0)::bigint) AS status_revision
   FROM (public.study_participants p
     FULL JOIN withdrawals w USING (study_id, participant_id));
GRANT SELECT,INSERT,DELETE,UPDATE ON TABLE public.study_participants_with_withdrawals TO chronicle_app;
GRANT ALL ON TABLE public.study_participants_with_withdrawals TO chronicle_admin;
GRANT SELECT ON TABLE public.study_participants_with_withdrawals TO chronicle;

-- Dated notes the study team writes about a participant in the dashboard. refers_to is the day the note is about.
-- Erasing the participant erases their notes.
CREATE TABLE public.study_team_notes (
    note_id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    study_id uuid NOT NULL,
    participant_id text NOT NULL,
    refers_to date NOT NULL,
    note text NOT NULL CHECK (btrim(note) <> '' AND octet_length(note) <= 65536),
    written_by text NOT NULL CHECK (btrim(written_by) <> '' AND octet_length(written_by) <= 512),
    written_at timestamptz NOT NULL DEFAULT now(),
    edited_by text CHECK (octet_length(edited_by) <= 512),
    edited_at timestamptz,
    CHECK ((edited_by IS NULL) = (edited_at IS NULL)),
    FOREIGN KEY (study_id, participant_id) REFERENCES public.study_participants ON DELETE CASCADE
) USING tde_heap;
CREATE INDEX study_team_notes_participant_idx ON public.study_team_notes (study_id, participant_id, refers_to);

-- One row per server process: started at boot, ended_at moved forward while it runs. A gap between one row's
-- ended_at and the next row's started_at is time the server was down.
CREATE TABLE public.server_availability (
    run_id uuid PRIMARY KEY,
    started_at timestamptz NOT NULL,
    ended_at timestamptz NOT NULL,
    detail text CHECK (octet_length(detail) <= 256),
    CHECK (ended_at >= started_at)
) USING tde_heap;

-- Every status change is recorded where it happens, whoever writes it: a researcher, a study-wide pause, the
-- duration limit or a withdrawal.
CREATE FUNCTION public.chronicle_record_participation_status() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
BEGIN
    INSERT INTO public.participant_history (study_id, participant_id, occurred_at, event_kind, value_before, value_after)
    -- clock_timestamp(): several changes inside one transaction keep their order.
    VALUES (NEW.study_id, NEW.participant_id, clock_timestamp(), 'PARTICIPATION_STATUS',
            CASE WHEN TG_OP = 'UPDATE' THEN OLD.participation_status END, NEW.participation_status);
    RETURN NULL;
END
$$;
CREATE TRIGGER participant_history_status AFTER INSERT ON public.study_participants
    FOR EACH ROW EXECUTE FUNCTION public.chronicle_record_participation_status();
CREATE TRIGGER participant_history_status_change AFTER UPDATE OF participation_status ON public.study_participants
    FOR EACH ROW WHEN (OLD.participation_status IS DISTINCT FROM NEW.participation_status)
    EXECUTE FUNCTION public.chronicle_record_participation_status();
REVOKE ALL ON FUNCTION public.chronicle_record_participation_status() FROM PUBLIC;

DO $$
DECLARE
    target text;
BEGIN
    FOREACH target IN ARRAY ARRAY['participant_history', 'study_team_notes'] LOOP
        EXECUTE format('ALTER TABLE public.%I ENABLE ROW LEVEL SECURITY', target);
        EXECUTE format('ALTER TABLE ONLY public.%I FORCE ROW LEVEL SECURITY', target);
        EXECUTE format($policy$CREATE POLICY study_isolation_%1$s ON public.%1$I USING (
            (SELECT public.chronicle_rls_is_admin()) OR study_id IN (SELECT public.chronicle_authorized_study_ids())
        ) WITH CHECK (
            (SELECT public.chronicle_rls_is_admin()) OR study_id IN (SELECT public.chronicle_authorized_study_ids())
        )$policy$, target);
        EXECUTE format('GRANT SELECT, INSERT, DELETE ON TABLE public.%I TO chronicle_app', target);
        EXECUTE format('GRANT ALL ON TABLE public.%I TO chronicle_admin', target);
    END LOOP;
END $$;
-- History is appended; nothing edits a recorded row. The study team edits its own notes.
REVOKE UPDATE ON public.participant_history FROM chronicle_app;
GRANT UPDATE (note, refers_to, edited_by, edited_at) ON public.study_team_notes TO chronicle_app;
GRANT SELECT, INSERT, UPDATE ON TABLE public.server_availability TO chronicle_app;
GRANT ALL ON TABLE public.server_availability TO chronicle_admin;

-- The model the phone last reported in X-Chronicle-Device-Model. Enrollment stores the platform's own model name
-- (an iPhone enrolls as "iPhone"); a change of the reported model is a different phone under the same enrollment.
ALTER TABLE public.devices ADD COLUMN reported_model text CHECK (length(reported_model) <= 128);

INSERT INTO public.participant_token_keys (key_bytes) VALUES (public.gen_random_bytes(32));
-- Seed only a new installation. Historical conversion keeps the high-water marks.
INSERT INTO public.id_gen (partition_index, msb, lsb)
SELECT partition_index, 0, -9223372036854775808
FROM generate_series(0, 65535) AS partition_index;
