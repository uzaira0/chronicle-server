-- Conversion captures historical facts without acknowledging the copy.
SET LOCAL plpgsql.check_asserts = on;
DO $$
DECLARE
    withdrawal uuid := 'd9cc180f-f80c-4faf-b347-06ae915e20bf';
    operation uuid := '187315c4-3dd0-4ffc-bb88-354e0318f10a';
BEGIN
    ASSERT EXISTS (
        SELECT FROM public.mobile_withdrawal_requests w JOIN public.consent_recovery_outbox e
          ON e.kind='WITHDRAWAL' AND e.event_id=w.request_id AND e.study_id=w.study_id AND e.participant_id=w.participant_id
        WHERE w.request_id=withdrawal AND e.payload->>'api_key_id'=w.api_key_id::text
          AND e.payload->>'random_device_id'=w.random_device_id::text AND (e.payload->>'is_already_withdrawn')::boolean
          AND e.payload->>'created_at'='2026-01-01T19:32:03.004500Z'
          AND (e.payload->>'created_at')::timestamptz=w.created_at
          AND e.durable_at IS NULL AND NOT public.chronicle_withdrawal_durable(withdrawal,w.api_key_id)
    );
    ASSERT EXISTS (
        SELECT FROM public.data_deletion_operations d JOIN public.consent_recovery_outbox e
          ON e.kind='ERASURE' AND e.event_id=d.operation_id AND e.study_id=d.study_id
        WHERE d.operation_id=operation AND e.payload->>'mode'=d.mode AND e.participant_id IS NULL
          AND e.payload->>'requested_at'='2026-01-02T02:04:05.006000Z'
          AND e.payload->>'started_at'='2026-01-02T03:00:00.000007Z'
          AND (e.payload->>'requested_at')::timestamptz=d.created_at
          AND (e.payload->>'started_at')::timestamptz=d.started_at AND e.payload->>'idempotency_key'=d.idempotency_key::text
          AND e.durable_at IS NULL
    );
    ASSERT current_setting('TimeZone') = 'Asia/Kathmandu';
    ALTER DATABASE chronicle_migration_test RESET timezone;
END $$;
