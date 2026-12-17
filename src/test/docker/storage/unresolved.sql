-- Disposable restored fixture only, after all persistent mappings.
SET LOCAL plpgsql.check_asserts = on;
SET LOCAL row_security = off;
SAVEPOINT inventory_test;
DO $$
DECLARE
    usage_map public.v17_usage_identity;
    singleton public.v17_sensor_evidence;
    second_sample bigint;
BEGIN
    IF current_database() <> 'chronicle_migration_test' THEN
        RAISE EXCEPTION 'Only the disposable Flyway corpus database is supported';
    END IF;
    ASSERT NOT EXISTS (
        SELECT FROM pg_roles WHERE rolname IN ('chronicle', 'chronicle_admin', 'chronicle_app', 'chronicle_maintenance')
          AND has_table_privilege(oid, 'chronicle_v17.unresolved', 'SELECT')
    );
    ASSERT (SELECT count(*) = 22 AND count(DISTINCT source) = 22 AND sum(total_rows) = 33
              AND sum(unmapped_rows) = 2 AND bool_and(total_rows > 0)
              AND bool_and(unmapped_rows = CASE WHEN source = 'battery_telemetry' THEN 2 ELSE 0 END)
            FROM chronicle_v17.unresolved);
    ASSERT (SELECT total_rows = 8 FROM chronicle_v17.unresolved WHERE source = 'chronicle_usage_events');
    ASSERT (SELECT total_rows = 3 FROM chronicle_v17.unresolved WHERE source = 'battery_telemetry');
    ASSERT (SELECT total_rows = 3 FROM chronicle_v17.unresolved WHERE source = 'android_sensor_data');
    ASSERT NOT EXISTS (
        SELECT c.relname FROM pg_class c JOIN pg_attribute a ON a.attrelid = c.oid
        WHERE c.relnamespace = 'chronicle_v17'::regnamespace AND c.relkind = 'r'
          AND a.attname = 'legacy_row_id' AND NOT a.attisdropped
        EXCEPT SELECT source FROM chronicle_v17.unresolved
    );

    -- Only the selected NULL-ID receipt should lose its binding.
    SELECT * INTO STRICT usage_map FROM public.v17_usage_identity
        WHERE client_event_id IS NULL ORDER BY legacy_row_id LIMIT 1;
    BEGIN
        UPDATE public.android_usage_events SET application_label = 'changed'
            WHERE (stream_id, record_id) = (usage_map.stream_id, usage_map.record_id);
        ASSERT (SELECT unmapped_rows = 1 FROM chronicle_v17.unresolved WHERE source = 'chronicle_usage_events');
        RAISE SQLSTATE 'P1001';
    EXCEPTION WHEN SQLSTATE 'P1001' THEN NULL; END;
    UPDATE public.v17_usage_evidence SET recorded_ns = (recorded_ns + 1) % 1000
        WHERE legacy_row_id = usage_map.legacy_row_id;
    ASSERT (SELECT unmapped_rows = 1 FROM chronicle_v17.unresolved WHERE source = 'chronicle_usage_events');

    -- The same legacy row number can appear in several families.
    UPDATE public.v17_record_evidence SET source_sha256 = sha256(source_sha256)
        WHERE source = 'battery_telemetry' AND legacy_row_id =
            (SELECT legacy_row_id FROM chronicle_v17.mapped_records WHERE source = 'battery_telemetry');
    ASSERT (SELECT unmapped_rows = 3 FROM chronicle_v17.unresolved WHERE source = 'battery_telemetry');
    UPDATE public.v17_screen_time_evidence SET source_sha256 = sha256(source_sha256)
        WHERE legacy_row_id = (SELECT legacy_row_id FROM chronicle_v17.mapped_screen_time);
    ASSERT (SELECT unmapped_rows = 1 FROM chronicle_v17.unresolved WHERE source = 'ios_screen_time_usage');
    UPDATE public.v17_diagnostic_evidence SET source_sha256 = sha256(source_sha256)
        WHERE legacy_row_id = (SELECT legacy_row_id FROM chronicle_v17.mapped_diagnostics);
    ASSERT (SELECT unmapped_rows = 1 FROM chronicle_v17.unresolved WHERE source = 'upload_diagnostics');
    ASSERT (SELECT sum(unmapped_rows) = 6 FROM chronicle_v17.unresolved);

    SELECT * INTO STRICT singleton FROM public.v17_sensor_evidence WHERE sample_count = 1;
    SELECT source_row_id INTO STRICT second_sample FROM public.v17_sensor_evidence
        WHERE original_position = 1 AND upload_id = singleton.upload_id;
    BEGIN
        INSERT INTO public.participant_purge_cutoffs (study_id, participant_block_token, cutoff_at)
        SELECT study_id, public.chronicle_participant_block_token(study_id, participant_id),
               '2026-01-01 01:00:00.010+00' FROM public.study_participants
        WHERE study_id = '00000000-0000-4000-8000-000000000001' AND participant_id = 'fixture';
        ASSERT (SELECT unmapped_rows = 2 FROM chronicle_v17.unresolved WHERE source = 'android_sensor_data');
        RAISE SQLSTATE 'P1001';
    EXCEPTION WHEN SQLSTATE 'P1001' THEN NULL; END;
    BEGIN
        UPDATE public.uploads SET records_duplicate = records_sent, records_stored = 0
            WHERE upload_id = singleton.upload_id;
        UPDATE public.v17_sensor_evidence e SET receipt_sha256 = sha256(record_send(u))
            FROM public.uploads u WHERE e.upload_id = u.upload_id AND e.source_row_id = singleton.source_row_id;
        ASSERT (SELECT unmapped_rows = 3 FROM chronicle_v17.unresolved WHERE source = 'android_sensor_data');
        RAISE SQLSTATE 'P1001';
    EXCEPTION WHEN SQLSTATE 'P1001' THEN NULL; END;
    DELETE FROM public.historical_sensor_samples WHERE source_row_id = second_sample;
    ASSERT (SELECT unmapped_rows = 2 FROM chronicle_v17.unresolved WHERE source = 'android_sensor_data');
    UPDATE public.uploads SET wire_bytes = wire_bytes + 1 WHERE upload_id = singleton.upload_id;
    ASSERT (SELECT unmapped_rows = 3 FROM chronicle_v17.unresolved WHERE source = 'android_sensor_data');
END
$$;
ROLLBACK TO inventory_test;
RELEASE SAVEPOINT inventory_test;
SELECT * FROM chronicle_v17.unresolved ORDER BY source;
