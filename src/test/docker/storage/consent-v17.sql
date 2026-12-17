-- Synthetic restrictions already present when the outbox is installed.
DO $$
DECLARE
    study uuid := 'f39b0225-3446-4179-924e-69f59e7ed213';
BEGIN
    IF current_database() <> 'chronicle_migration_test' OR to_regclass('public.consent_recovery_outbox') IS NOT NULL THEN
        RAISE EXCEPTION 'Expected the disposable V17 fixture';
    END IF;
    INSERT INTO public.mobile_withdrawal_requests
        (request_id,api_key_id,study_id,participant_id,random_device_id,already_withdrawn,created_at)
    VALUES ('d9cc180f-f80c-4faf-b347-06ae915e20bf',gen_random_uuid(),study,'legacy',gen_random_uuid(),true,
            '2026-01-02 01:02:03.0045+05:30');
    INSERT INTO public.data_deletion_operations
        (operation_id,study_id,mode,status,requested_by,idempotency_key,registry_version,created_at,started_at)
    VALUES ('187315c4-3dd0-4ffc-bb88-354e0318f10a',study,'STUDY_ERASURE','FAILED','fixture',gen_random_uuid(),1,
            '2026-01-01 22:04:05.006-04:00','2026-01-02 08:30:00.000007+05:30');
    -- The transition runner opens a new psql session for each script in this disposable database.
    ALTER DATABASE chronicle_migration_test SET timezone = 'Asia/Kathmandu';
END $$;
