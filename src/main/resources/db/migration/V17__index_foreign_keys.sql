-- Use the migration session's timeout policy while the updater fences application writers.
SET LOCAL lock_timeout = 0;
SET LOCAL statement_timeout = 0;

-- Five foreign keys V1 declares have no index that leads with their columns, so each delete or key change on the
-- referenced row scans the referencing table, and the deployment's schema postcondition check (every public foreign
-- key has a valid, non-partial, non-expression index whose leading key columns are the key's columns) fails. Each
-- index below covers exactly its key's columns in the key's order. The tables are pilot-sized, so the indexes are
-- built inside Flyway's transaction while the updater fences writers (db/migration/README.md, Foreign-key indexes).

-- data_deletion_audit_outbox_operation_id_study_id_fkey: (operation_id, study_id) -> data_deletion_operations.
-- The unique (operation_id, event_type) index does not cover study_id.
-- squawk-ignore require-concurrent-index-creation
CREATE INDEX IF NOT EXISTS data_deletion_audit_outbox_operation_id_study_id_idx
    ON public.data_deletion_audit_outbox USING btree (operation_id, study_id);

-- participant_form_sessions_access_code_id_fkey: (access_code_id) -> participant_form_access_codes, ON DELETE CASCADE.
-- squawk-ignore require-concurrent-index-creation
CREATE INDEX IF NOT EXISTS participant_form_sessions_access_code_id_idx
    ON public.participant_form_sessions USING btree (access_code_id);

-- participant_form_submission_receipts_access_code_id_fkey: (access_code_id) -> participant_form_access_codes,
-- ON DELETE CASCADE.
-- squawk-ignore require-concurrent-index-creation
CREATE INDEX IF NOT EXISTS participant_form_submission_receipts_access_code_id_idx
    ON public.participant_form_submission_receipts USING btree (access_code_id);

-- study_deletion_schedule_operation_fk: (operation_id, study_id) -> data_deletion_operations. The unique
-- study_deletion_schedule_operation_idx is partial (operation_id IS NOT NULL) and does not cover study_id.
-- squawk-ignore require-concurrent-index-creation
CREATE INDEX IF NOT EXISTS study_deletion_schedule_operation_id_study_id_idx
    ON public.study_deletion_schedule USING btree (operation_id, study_id);

-- study_participants_candidate_id_fkey: (candidate_id) -> candidates.
-- squawk-ignore require-concurrent-index-creation
CREATE INDEX IF NOT EXISTS study_participants_candidate_id_idx
    ON public.study_participants USING btree (candidate_id);

-- IF NOT EXISTS skips a name that is already taken, whatever that index covers. Stop, and commit nothing, unless each
-- of the five keys now has a usable index: the test the deployment's schema postcondition check applies.
DO $$
DECLARE
    missing text;
BEGIN
    SELECT string_agg(k.relation || '.' || k.name, ', ' ORDER BY k.name)
    INTO missing
    FROM (VALUES
        ('data_deletion_audit_outbox', 'data_deletion_audit_outbox_operation_id_study_id_fkey'),
        ('participant_form_sessions', 'participant_form_sessions_access_code_id_fkey'),
        ('participant_form_submission_receipts', 'participant_form_submission_receipts_access_code_id_fkey'),
        ('study_deletion_schedule', 'study_deletion_schedule_operation_fk'),
        ('study_participants', 'study_participants_candidate_id_fkey')) AS k(relation, name)
    LEFT JOIN pg_constraint c
        ON c.contype = 'f' AND c.conname = k.name AND c.conrelid = to_regclass('public.' || k.relation)
    WHERE c.oid IS NULL
       OR NOT EXISTS (
          SELECT 1
          FROM pg_index i
          WHERE i.indrelid = c.conrelid
            AND i.indisvalid AND i.indisready AND i.indpred IS NULL AND i.indexprs IS NULL
            AND i.indnkeyatts >= cardinality(c.conkey)
            AND (i.indkey::smallint[])[0:cardinality(c.conkey) - 1] @> c.conkey);
    IF missing IS NOT NULL THEN
        RAISE EXCEPTION 'foreign keys missing or without a usable index after V17: %', missing
            USING HINT = 'If the key exists, an index under the name V17 gives it covers other columns, is partial or '
                || 'is invalid: inspect it (\d <table>), DROP INDEX CONCURRENTLY it and rerun the migration command '
                || '(db/migration/README.md, Foreign-key indexes).';
    END IF;
END
$$;

-- Query statistics. The server preloads pg_stat_statements (shared_preload_libraries in both Compose files); its view
-- and functions belong in the application database, where the deployment's schema postcondition check 7 reads
-- public.pg_stat_statements. pg_stat_statements is not a trusted extension: the migration role is the cluster's
-- bootstrap superuser (POSTGRES_USER) on every shipped deployment path (db/migration/README.md, Query statistics).
CREATE EXTENSION IF NOT EXISTS pg_stat_statements WITH SCHEMA public;

DO $$
BEGIN
    IF to_regclass('public.pg_stat_statements') IS NULL THEN
        RAISE EXCEPTION 'pg_stat_statements is installed outside the public schema'
            USING HINT = 'Move it with ALTER EXTENSION pg_stat_statements SET SCHEMA public and rerun the migration '
                || 'command (db/migration/README.md, Query statistics).';
    END IF;
END
$$;

-- The public schema's default privileges (docker/init-db-roles.sql) give every function created here to the runtime
-- roles; resetting the statistics stays with the schema owner, as the extension itself revokes it from PUBLIC.
REVOKE EXECUTE ON FUNCTION public.pg_stat_statements_reset FROM PUBLIC, chronicle_app, chronicle_admin, chronicle;
