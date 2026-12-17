# shellcheck shell=bash
# Sourced by run.sh in the disposable fixture. Hold the participant row until
# the worker has demonstrably blocked, then wait longer than its entire lease.
sql <<'SQL'
UPDATE public.study_participants SET processing_blocked_at = clock_timestamp()
WHERE study_id = '00000000-0000-0000-0000-000000000001' AND participant_id = 'participant';
SQL

sql <<'SQL' &
SET LOCAL statement_timeout = '15s';
DO $$
BEGIN
    PERFORM FROM public.study_participants
    WHERE study_id = '00000000-0000-0000-0000-000000000001' AND participant_id = 'participant'
    FOR UPDATE;
    PERFORM pg_advisory_xact_lock(712, 19);
    WHILE NOT EXISTS (
        SELECT FROM pg_locks WHERE NOT granted AND pg_backend_pid() = ANY(pg_blocking_pids(pid))
    ) LOOP
        PERFORM pg_sleep(0.02);
    END LOOP;
    PERFORM pg_sleep(1.1);
END
$$;
SQL
lease_holder=$!

sql <<'SQL'
SAVEPOINT lease_fixture;
SET LOCAL statement_timeout = '15s';
CREATE TABLE public.data_deletion_operations (
    operation_id uuid PRIMARY KEY, study_id uuid NOT NULL, participant_id text,
    mode text NOT NULL, status text NOT NULL, worker_lease_token uuid, worker_lease_expires_at timestamptz
) USING tde_heap;
DO $$
DECLARE
    op uuid := gen_random_uuid();
    lease uuid := gen_random_uuid();
BEGIN
    WHILE NOT EXISTS (
        SELECT FROM pg_locks WHERE locktype = 'advisory' AND classid = 712 AND objid = 19 AND granted
    ) LOOP
        PERFORM pg_sleep(0.02);
    END LOOP;
    INSERT INTO public.data_deletion_operations VALUES
        (op, '00000000-0000-0000-0000-000000000001', 'participant', 'WITHDRAW_AND_ERASE',
         'ERASING', lease, clock_timestamp() + interval '1 second');
    BEGIN
        PERFORM public.chronicle_erase_storage(op, lease);
        RAISE EXCEPTION 'Worker deleted after waiting past lease expiry';
    EXCEPTION WHEN no_data_found THEN
        IF SQLERRM <> 'Erasure lease expired while locking storage' THEN RAISE; END IF;
    END;
    IF NOT EXISTS (SELECT FROM public.uploads WHERE device_id = 1) THEN
        RAISE EXCEPTION 'Missing uploads after expired lease';
    END IF;
END
$$;
ROLLBACK TO lease_fixture;
UPDATE public.study_participants SET processing_blocked_at = NULL
WHERE study_id = '00000000-0000-0000-0000-000000000001' AND participant_id = 'participant';
SQL
wait "$lease_holder"
echo 'Erasure lock wait passed'
