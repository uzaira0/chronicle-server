-- Reuse verify.sql and records.sql data, then restore them for the remaining fixtures.
SAVEPOINT withdrawal_fixture;
SET LOCAL plpgsql.check_asserts = on;
CREATE TABLE public.data_deletion_operations (
    operation_id uuid PRIMARY KEY, study_id uuid NOT NULL, participant_id text,
    mode text NOT NULL, status text NOT NULL, worker_lease_token uuid, worker_lease_expires_at timestamptz
) USING tde_heap;
INSERT INTO public.upload_loss_counts VALUES (8, 1, 2, '1970-01-01', 8, 1);
INSERT INTO public.uploads (received_at, device_id, records_sent, records_stored,
    records_duplicate, records_rejected, body_bytes, wire_bytes, family, outcome)
VALUES (now(), 2, 1, 0, 1, 0, 200, 100, 23, 1);
UPDATE public.study_participants SET participation_status = 'NOT_ENROLLED'
WHERE study_id = '00000000-0000-0000-0000-000000000001';
SET LOCAL ROLE chronicle_app;
SET LOCAL app.authorized_studies = '00000000-0000-0000-0000-000000000001';
DO $$
BEGIN
    ASSERT NOT has_function_privilege('public.chronicle_erase_storage(uuid,uuid)', 'EXECUTE');
    ASSERT EXISTS (SELECT FROM public.android_usage_events);
    ASSERT EXISTS (SELECT FROM public.android_sensor_bursts);
    BEGIN
        UPDATE public.upload_loss_counts SET loss_count = 42;
        RAISE EXCEPTION 'Late counter update accepted';
    EXCEPTION WHEN check_violation THEN ASSERT SQLERRM = 'Participant collection stopped'; END;
    BEGIN
        INSERT INTO public.uploads (received_at, device_id, records_sent, records_stored,
            records_duplicate, records_rejected, body_bytes, wire_bytes, family, outcome)
        VALUES (now(), 1, 1, 0, 1, 0, 200, 100, 23, 1);
        RAISE EXCEPTION 'Late duplicate-only upload accepted';
    EXCEPTION WHEN check_violation THEN ASSERT SQLERRM = 'Participant collection stopped'; END;
    BEGIN
        INSERT INTO public.screen_time_items (stream_id, row_kind, bundle_identifier)
        SELECT stream_id, 1, 'late' FROM public.screen_time_items LIMIT 1;
        RAISE EXCEPTION 'Late stream child accepted';
    EXCEPTION WHEN check_violation THEN ASSERT SQLERRM = 'Participant collection stopped'; END;
END
$$;
RESET ROLE;
DO $$
DECLARE
    op uuid := gen_random_uuid();
    lease uuid := gen_random_uuid();
    counts jsonb;
    uploads_before bigint := (SELECT count(*) FROM public.uploads WHERE device_id = 1);
BEGIN
    INSERT INTO public.data_deletion_operations VALUES
        (op, '00000000-0000-0000-0000-000000000001', 'participant',
         'WITHDRAW_AND_ERASE', 'QUARANTINED', lease, now() + interval '30 minutes');
    BEGIN
        PERFORM public.chronicle_erase_storage(op, lease);
        RAISE EXCEPTION 'Pending withdrawal erased data';
    EXCEPTION WHEN no_data_found THEN NULL; END;
    UPDATE public.data_deletion_operations SET status = 'ERASING' WHERE operation_id = op;
    BEGIN
        PERFORM public.chronicle_erase_storage(op, gen_random_uuid());
        RAISE EXCEPTION 'Wrong lease accepted';
    EXCEPTION WHEN no_data_found THEN NULL; END;
    UPDATE public.data_deletion_operations SET worker_lease_expires_at = now() WHERE operation_id = op;
    BEGIN
        PERFORM public.chronicle_erase_storage(op, lease);
        RAISE EXCEPTION 'Expired lease accepted';
    EXCEPTION WHEN no_data_found THEN NULL; END;
    UPDATE public.data_deletion_operations SET worker_lease_expires_at = now() + interval '30 minutes'
    WHERE operation_id = op;
    ASSERT EXISTS (SELECT FROM public.stream_days);
    ASSERT EXISTS (SELECT FROM public.ios_screen_time_captures);
    counts := public.chronicle_erase_storage(op, lease);
    ASSERT (counts->>'uploads')::bigint = uploads_before AND uploads_before > 0;
    ASSERT (counts->>'android_sensor_bursts')::bigint > 0;
    ASSERT (counts->>'screen_time_items')::bigint > 0;
    ASSERT NOT EXISTS (SELECT FROM public.streams WHERE device_id = 1);
    ASSERT NOT EXISTS (SELECT FROM public.stream_days);
    ASSERT NOT EXISTS (SELECT FROM public.stream_status);
    ASSERT NOT EXISTS (SELECT FROM public.uploads WHERE device_id = 1);
    ASSERT NOT EXISTS (SELECT FROM public.upload_loss_counts WHERE device_id = 1);
    ASSERT EXISTS (SELECT FROM public.upload_loss_counts WHERE device_id = 2 AND loss_count = 8);
    ASSERT EXISTS (SELECT FROM public.uploads WHERE device_id = 2);
    ASSERT (SELECT count(*) = 2 FROM public.study_participants WHERE participant_id = 'participant');
    ASSERT (public.chronicle_erase_storage(op, lease)->>'uploads')::bigint = 0;
END
$$;
ROLLBACK TO withdrawal_fixture;
RELEASE SAVEPOINT withdrawal_fixture;
SELECT 'Withdrawal and storage erasure passed' AS result;
