-- psql -1 after the sensor restore. Only the seed's evidence and verified mapping persist.
SET LOCAL plpgsql.check_asserts = on;
DO $$
DECLARE
    seed chronicle_v17.ios_screen_time_usage;
    sibling chronicle_v17.ios_screen_time_usage;
    proof public.v17_screen_time_evidence;
    sid bigint;
    phone integer;
    receipt bigint;
    producer integer;
    assigned uuid;
    correction uuid;
    generation uuid := gen_random_uuid();
    before_count bigint;
    hour_kind text;
BEGIN
    ASSERT current_database() = 'chronicle_migration_test';
    ASSERT NOT EXISTS (
        SELECT FROM pg_roles r WHERE rolname IN ('chronicle', 'chronicle_admin', 'chronicle_app', 'chronicle_maintenance')
        AND (has_function_privilege(r.oid, 'public.chronicle_migrate_screen_time(bigint)', 'EXECUTE')
          OR has_table_privilege(r.oid, 'public.v17_screen_time_evidence', 'SELECT,INSERT,UPDATE,DELETE')
          OR has_table_privilege(r.oid, 'public.v17_screen_time_identity', 'SELECT,INSERT,UPDATE,DELETE')
          OR has_table_privilege(r.oid, 'public.v17_screen_time_export', 'SELECT')
          OR has_table_privilege(r.oid, 'chronicle_v17.mapped_screen_time', 'SELECT'))
    );
    ASSERT public.pg_tde_is_encrypted('public.v17_screen_time_identity'::regclass);
    ASSERT public.pg_tde_is_encrypted('public.v17_screen_time_evidence'::regclass);
    SELECT * INTO STRICT seed FROM chronicle_v17.ios_screen_time_usage
    WHERE study_id = '00000000-0000-4000-8000-000000000001' AND participant_id = 'fixture'
      AND random_device_id = '00000000-0000-4000-8000-000000000003'
      AND record_id = '00000000-0000-4000-8000-000000000021';
    ASSERT seed.app_name = '  Exact.Ö  ' AND seed.category_name IS NULL AND seed.timezone = 'Etc/UTC';
    ASSERT seed.capture_labels_hash = chronicle_v17.screen_time_labels(seed.app_name, seed.bundle_identifier, NULL, NULL);
    ASSERT seed.capture_labels_hash <> chronicle_v17.screen_time_labels(seed.app_name, seed.bundle_identifier, NULL, '');
    BEGIN
        PERFORM public.chronicle_migrate_screen_time(seed.legacy_row_id);
        RAISE EXCEPTION 'Accepted Screen Time without evidence';
    EXCEPTION WHEN no_data_found THEN NULL; END;

    SELECT d.device_id INTO STRICT phone FROM public.devices d WHERE d.study_id = seed.study_id
        AND d.participant_id = seed.participant_id AND d.random_device_id = seed.random_device_id AND d.device_type = 'Ios';
    INSERT INTO public.streams (study_id, study_key, participant_id, device_id, source_id)
        SELECT seed.study_id, st.study_key, seed.participant_id, phone, src.source_id
        FROM public.studies st CROSS JOIN public.sources src
        WHERE st.study_id = seed.study_id AND src.name = 'ios_screen_time'
        ON CONFLICT (device_id, source_id) DO NOTHING;
    SELECT stream_id INTO STRICT sid FROM public.streams JOIN public.sources USING (source_id)
        WHERE device_id = phone AND name = 'ios_screen_time';
    SELECT count(*) INTO before_count FROM public.ios_screen_time_captures WHERE stream_id = sid;
    INSERT INTO public.builds VALUES (DEFAULT, 'ios', 'direct', 'screen-time-fixture', '102') ON CONFLICT DO NOTHING;
    SELECT build_id INTO STRICT producer FROM public.builds WHERE platform = 'ios' AND distribution = 'direct'
        AND version = 'screen-time-fixture' AND build_number = '102';
    INSERT INTO public.uploads (received_at, device_id, records_sent, records_stored, records_duplicate,
                               records_rejected, body_bytes, wire_bytes, family, outcome)
        VALUES (seed.uploaded_at, phone, 1, 1, 0, 0, 300, 200, 3, 1) RETURNING upload_id INTO receipt;
    INSERT INTO public.v17_screen_time_evidence
        SELECT seed.legacy_row_id, sha256(record_send(seed)), sid, receipt, sha256(record_send(u)),
               producer, sha256(record_send(b)), 0, 0, 0, NULL, NULL, NULL, NULL, 0, 0, 0, NULL, NULL, NULL, NULL, NULL
        FROM public.uploads u CROSS JOIN public.builds b WHERE u.upload_id = receipt AND b.build_id = producer
        RETURNING * INTO STRICT proof;

    BEGIN
        UPDATE chronicle_v17.ios_screen_time_usage SET app_name = trim(app_name) WHERE legacy_row_id = seed.legacy_row_id;
        PERFORM public.chronicle_migrate_screen_time(seed.legacy_row_id);
        RAISE EXCEPTION 'Accepted changed source label';
    EXCEPTION WHEN check_violation THEN ASSERT SQLERRM = 'Unmatched V17 Screen Time evidence'; END;
    BEGIN
        UPDATE public.uploads SET family = 1 WHERE upload_id = receipt;
        UPDATE public.v17_screen_time_evidence SET receipt_sha256 = sha256(record_send(u))
        FROM public.uploads u WHERE u.upload_id = receipt AND legacy_row_id = seed.legacy_row_id;
        PERFORM public.chronicle_migrate_screen_time(seed.legacy_row_id);
        RAISE EXCEPTION 'Accepted unrelated upload family';
    EXCEPTION WHEN check_violation THEN ASSERT SQLERRM = 'Unmatched V17 Screen Time evidence'; END;
    BEGIN
        UPDATE public.v17_screen_time_evidence SET observation_end_ns = 1000 WHERE legacy_row_id = seed.legacy_row_id;
        PERFORM public.chronicle_migrate_screen_time(seed.legacy_row_id);
        RAISE EXCEPTION 'Accepted out-of-range timestamp residue';
    EXCEPTION WHEN check_violation THEN NULL; END;
    BEGIN
        INSERT INTO public.participant_purge_cutoffs (study_id, participant_block_token, cutoff_at)
        VALUES (seed.study_id, public.chronicle_participant_block_token(seed.study_id, seed.participant_id),
                seed.observation_start + interval '1 microsecond');
        PERFORM public.chronicle_migrate_screen_time(seed.legacy_row_id);
        RAISE EXCEPTION 'Accepted a straddling hour';
    EXCEPTION WHEN check_violation THEN ASSERT SQLERRM = 'V17 Screen Time predates participant purge'; END;
    BEGIN
        UPDATE chronicle_v17.ios_screen_time_usage SET captured_at = observation_start - interval '1 microsecond'
            WHERE legacy_row_id = seed.legacy_row_id;
        UPDATE public.v17_screen_time_evidence p SET source_sha256 = sha256(record_send(v))
        FROM chronicle_v17.ios_screen_time_usage v WHERE p.legacy_row_id = seed.legacy_row_id AND p.legacy_row_id = v.legacy_row_id;
        INSERT INTO public.participant_purge_cutoffs (study_id, participant_block_token, cutoff_at)
        VALUES (seed.study_id, public.chronicle_participant_block_token(seed.study_id, seed.participant_id), seed.observation_start);
        PERFORM public.chronicle_migrate_screen_time(seed.legacy_row_id);
        RAISE EXCEPTION 'Accepted an early device capture before purge';
    EXCEPTION WHEN check_violation THEN ASSERT SQLERRM = 'V17 Screen Time predates participant purge'; END;
    ASSERT NOT EXISTS (SELECT FROM public.v17_screen_time_identity WHERE legacy_row_id = seed.legacy_row_id);

    -- Verify each hour shape with the genuine schema-2 receipt, then rehash the same
    -- receipt as schema 1. Only the family changes. Both controls roll back.
    FOREACH hour_kind IN ARRAY ARRAY['deviceHour', 'categoryHour'] LOOP
        BEGIN
            UPDATE chronicle_v17.ios_screen_time_usage SET row_kind = hour_kind, app_name = NULL,
                bundle_identifier = NULL, category_name = CASE WHEN hour_kind = 'categoryHour' THEN 'Games' END
                WHERE legacy_row_id = seed.legacy_row_id RETURNING * INTO STRICT sibling;
            UPDATE public.v17_screen_time_evidence SET source_sha256 = sha256(record_send(sibling))
                WHERE legacy_row_id = seed.legacy_row_id;
            BEGIN
                PERFORM public.chronicle_migrate_screen_time(seed.legacy_row_id);
                ASSERT EXISTS (SELECT FROM chronicle_v17.mapped_screen_time WHERE legacy_row_id = seed.legacy_row_id);
                RAISE SQLSTATE 'P1001';
            EXCEPTION WHEN SQLSTATE 'P1001' THEN NULL; END;
            UPDATE public.uploads SET family = 2 WHERE upload_id = receipt;
            UPDATE public.v17_screen_time_evidence SET receipt_sha256 = sha256(record_send(u))
                FROM public.uploads u WHERE u.upload_id = receipt AND legacy_row_id = seed.legacy_row_id;
            BEGIN
                PERFORM public.chronicle_migrate_screen_time(seed.legacy_row_id);
                RAISE EXCEPTION 'Accepted schema-1 receipt for %', hour_kind;
            EXCEPTION WHEN check_violation THEN ASSERT SQLERRM = 'Unmatched V17 Screen Time evidence'; END;
            RAISE SQLSTATE 'P1001';
        EXCEPTION WHEN SQLSTATE 'P1001' THEN NULL; END;
    END LOOP;

    assigned := public.chronicle_migrate_screen_time(seed.legacy_row_id);
    ASSERT public.chronicle_migrate_screen_time(seed.legacy_row_id) = assigned;
    ASSERT uuid_extract_version(assigned) = 7 AND assigned <> seed.record_id;
    ASSERT (SELECT count(*) = before_count + 1 FROM public.ios_screen_time_captures WHERE stream_id = sid);
    ASSERT (SELECT to_jsonb(x) = to_jsonb(seed) FROM public.v17_screen_time_export x WHERE legacy_row_id = seed.legacy_row_id);
    ASSERT (SELECT count(*) = 1 FROM chronicle_v17.mapped_screen_time WHERE legacy_row_id = seed.legacy_row_id);
    ASSERT pg_sequence_last_value(pg_get_serial_sequence('public.ios_screen_time_captures', 'capture_order')::regclass)
        >= seed.capture_order;
    BEGIN
        INSERT INTO public.participant_purge_cutoffs (study_id, participant_block_token, cutoff_at)
        VALUES (seed.study_id, public.chronicle_participant_block_token(seed.study_id, seed.participant_id), seed.observation_start);
        ASSERT public.chronicle_migrate_screen_time(seed.legacy_row_id) = assigned;
        UPDATE public.participant_purge_cutoffs SET cutoff_at = cutoff_at + interval '1 microsecond'
        WHERE study_id = seed.study_id AND participant_block_token = public.chronicle_participant_block_token(seed.study_id, seed.participant_id);
        ASSERT NOT EXISTS (SELECT FROM chronicle_v17.mapped_screen_time WHERE legacy_row_id = seed.legacy_row_id);
        PERFORM public.chronicle_migrate_screen_time(seed.legacy_row_id);
        RAISE EXCEPTION 'Replay bypassed purge';
    EXCEPTION WHEN check_violation THEN ASSERT SQLERRM = 'V17 Screen Time predates participant purge'; END;
    BEGIN
        UPDATE public.ios_screen_time_captures SET recorded_ns = 1 WHERE stream_id = sid AND record_id = assigned;
        ASSERT NOT EXISTS (SELECT FROM chronicle_v17.mapped_screen_time WHERE legacy_row_id = seed.legacy_row_id);
        PERFORM public.chronicle_migrate_screen_time(seed.legacy_row_id);
        RAISE EXCEPTION 'Replay accepted changed target';
    EXCEPTION WHEN check_violation THEN ASSERT SQLERRM = 'Damaged V17 Screen Time mapping'; END;
    BEGIN
        DELETE FROM public.ios_screen_time_captures WHERE stream_id = sid AND record_id = assigned;
        ASSERT NOT EXISTS (SELECT FROM public.v17_screen_time_identity WHERE legacy_row_id = seed.legacy_row_id);
        ASSERT NOT EXISTS (SELECT FROM public.v17_screen_time_evidence WHERE legacy_row_id = seed.legacy_row_id);
        PERFORM public.chronicle_migrate_screen_time(seed.legacy_row_id);
        RAISE EXCEPTION 'Replay recreated an erased target';
    EXCEPTION WHEN no_data_found THEN NULL; END;
    BEGIN
        UPDATE chronicle_v17.ios_screen_time_usage SET device_model = 'changed' WHERE legacy_row_id = seed.legacy_row_id;
        UPDATE public.v17_screen_time_evidence p SET source_sha256 = sha256(record_send(v))
        FROM chronicle_v17.ios_screen_time_usage v WHERE p.legacy_row_id = seed.legacy_row_id AND p.legacy_row_id = v.legacy_row_id;
        PERFORM public.chronicle_migrate_screen_time(seed.legacy_row_id);
        RAISE EXCEPTION 'Replaced captured model';
    EXCEPTION WHEN check_violation THEN ASSERT SQLERRM = 'Conflicting V17 Screen Time replay'; END;

    -- A reduced same-time correction, then its richer retry. Extra rows are local to this check.
    BEGIN
        INSERT INTO chronicle_v17.ios_screen_time_usage (study_id, participant_id, random_device_id, record_id,
            row_kind, captured_at, observation_start, observation_end, timezone, uploaded_at, app_name,
            bundle_identifier, duration_seconds, pickup_count, notification_count)
        VALUES (seed.study_id, seed.participant_id, seed.random_device_id, gen_random_uuid(), seed.row_kind,
            seed.captured_at, seed.observation_start, seed.observation_end, seed.timezone, seed.uploaded_at,
            seed.app_name, seed.bundle_identifier, seed.duration_seconds + 1, seed.pickup_count, seed.notification_count)
        RETURNING * INTO STRICT sibling;
        INSERT INTO public.uploads (received_at, device_id, records_sent, records_stored, records_duplicate,
                                   records_rejected, body_bytes, wire_bytes, family, outcome)
            VALUES (sibling.uploaded_at, phone, 1, 1, 0, 0, 300, 200, 2, 1) RETURNING upload_id INTO receipt;
        proof.upload_id := receipt;
        SELECT sha256(record_send(u)) INTO STRICT proof.receipt_sha256 FROM public.uploads u WHERE u.upload_id = receipt;
        proof.legacy_row_id := sibling.legacy_row_id;
        proof.source_sha256 := sha256(record_send(sibling));
        INSERT INTO public.v17_screen_time_evidence SELECT proof.*;
        correction := public.chronicle_migrate_screen_time(sibling.legacy_row_id);
        ASSERT correction <> assigned AND sibling.capture_order > seed.capture_order;
        UPDATE chronicle_v17.ios_screen_time_usage SET screen_time_updated_at = seed.captured_at, device_model = 'iPad'
            WHERE legacy_row_id = sibling.legacy_row_id RETURNING * INTO STRICT sibling;
        UPDATE public.v17_screen_time_evidence SET source_sha256 = sha256(record_send(sibling)),
            screen_time_updated_offset_seconds = 0, screen_time_updated_ns = 999 WHERE legacy_row_id = sibling.legacy_row_id;
        BEGIN
            UPDATE public.uploads SET wire_bytes = wire_bytes + 1 WHERE upload_id = receipt;
            UPDATE public.v17_screen_time_evidence SET receipt_sha256 = sha256(record_send(u))
                FROM public.uploads u WHERE u.upload_id = receipt AND legacy_row_id = sibling.legacy_row_id;
            PERFORM public.chronicle_migrate_screen_time(sibling.legacy_row_id);
            RAISE EXCEPTION 'A richer retry changed receipt provenance';
        EXCEPTION WHEN check_violation THEN ASSERT SQLERRM = 'Damaged V17 Screen Time mapping'; END;
        ASSERT public.chronicle_migrate_screen_time(sibling.legacy_row_id) = correction;
        ASSERT public.chronicle_migrate_screen_time(sibling.legacy_row_id) = correction;
        ASSERT (SELECT to_jsonb(x) = to_jsonb(sibling) FROM public.v17_screen_time_export x WHERE legacy_row_id = sibling.legacy_row_id);
        ASSERT (SELECT count(*) = 2 AND count(DISTINCT screen_time_item_id) = 1
                FROM public.ios_screen_time_captures WHERE stream_id = sid AND record_id IN (assigned, correction));
        ASSERT (SELECT record_id = correction FROM public.ios_screen_time_captures WHERE stream_id = sid
                AND record_id IN (assigned, correction) ORDER BY recorded_at DESC, capture_order DESC LIMIT 1);
        -- Equal sequenced captures with independent client IDs remain independent, even out of arrival order.
        INSERT INTO public.uploads (received_at, device_id, records_sent, records_stored, records_duplicate,
                                   records_rejected, body_bytes, wire_bytes, family, outcome)
            VALUES (seed.uploaded_at, phone, 2, 2, 0, 0, 300, 200, 3, 1) RETURNING upload_id INTO receipt;
        proof.upload_id := receipt;
        SELECT sha256(record_send(u)) INTO STRICT proof.receipt_sha256 FROM public.uploads u WHERE u.upload_id = receipt;
        FOR seq IN REVERSE 2..1 LOOP
            INSERT INTO chronicle_v17.ios_screen_time_usage (study_id, participant_id, random_device_id, record_id,
                row_kind, captured_at, observation_start, observation_end, timezone, uploaded_at, app_name,
                bundle_identifier, duration_seconds, capture_sequence_generation, capture_sequence)
            VALUES (seed.study_id, seed.participant_id, seed.random_device_id, gen_random_uuid(), seed.row_kind,
                seed.captured_at, seed.observation_start, seed.observation_end, seed.timezone, seed.uploaded_at,
                seed.bundle_identifier, seed.bundle_identifier, seed.duration_seconds, generation, seq)
            RETURNING * INTO STRICT sibling;
            proof.legacy_row_id := sibling.legacy_row_id;
            proof.source_sha256 := sha256(record_send(sibling));
            INSERT INTO public.v17_screen_time_evidence SELECT proof.*;
            PERFORM public.chronicle_migrate_screen_time(sibling.legacy_row_id);
            ASSERT (SELECT to_jsonb(x) = to_jsonb(sibling) FROM public.v17_screen_time_export x WHERE legacy_row_id = sibling.legacy_row_id);
        END LOOP;
        ASSERT (SELECT count(*) = 2 AND count(DISTINCT record_id) = 2 FROM public.v17_screen_time_export
                WHERE capture_sequence_generation = generation);
        ASSERT (SELECT capture_sequence = 2 FROM public.v17_screen_time_export WHERE capture_sequence_generation = generation
                ORDER BY capture_sequence DESC, captured_at DESC, capture_order DESC LIMIT 1);
        RAISE SQLSTATE 'P1001';
    EXCEPTION WHEN SQLSTATE 'P1001' THEN NULL; END;
    ASSERT (SELECT count(*) = before_count + 1 FROM public.ios_screen_time_captures WHERE stream_id = sid);
    ASSERT public.chronicle_migrate_screen_time(seed.legacy_row_id) = assigned;
END
$$;
SELECT 'V17 Screen Time conversion, correction, replay, cutoff and export passed' AS result;
