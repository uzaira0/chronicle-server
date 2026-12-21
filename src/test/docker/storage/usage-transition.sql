-- Keep all eight verified mappings for the combined inventory. Roll back destructive probes.
SET LOCAL plpgsql.check_asserts = on;
DO $$
DECLARE
    study constant uuid := '00000000-0000-4000-8000-000000000001';
    phone constant uuid := '00000000-0000-4000-8000-000000000002';
    sid bigint;
    device integer;
    first_id bigint;
    rid bigint;
    service record;
    assigned uuid;
BEGIN
    ASSERT current_database() = 'chronicle_migration_test';
    ASSERT NOT EXISTS (
        SELECT FROM pg_roles r WHERE rolname IN ('chronicle', 'chronicle_admin', 'chronicle_app', 'chronicle_maintenance')
        AND (has_function_privilege(r.oid, 'public.chronicle_migrate_usage(bigint)', 'EXECUTE')
          OR has_function_privilege(r.oid, 'public.chronicle_v17_cutoff(uuid,text)', 'EXECUTE')
          OR has_table_privilege(r.oid, 'public.v17_usage_evidence', 'SELECT,INSERT,UPDATE,DELETE')
          OR has_table_privilege(r.oid, 'public.v17_usage_identity', 'SELECT,INSERT,UPDATE,DELETE')
          OR has_column_privilege(r.oid, 'public.v17_usage_identity', 'legacy_activity_class', 'SELECT')
          OR has_column_privilege(r.oid, 'public.v17_usage_identity', 'legacy_username', 'SELECT')
          OR has_table_privilege(r.oid, 'public.v17_usage_export', 'SELECT'))
    );
    ASSERT public.pg_tde_is_encrypted('public.v17_usage_identity'::regclass);
    ASSERT public.pg_tde_is_encrypted('public.v17_usage_evidence'::regclass);
    SELECT min(legacy_row_id) INTO first_id FROM chronicle_v17.chronicle_usage_events
    WHERE study_id = study::text AND participant_id = 'fixture' AND random_device_id = phone;
    ASSERT first_id IS NOT NULL;
    BEGIN
        PERFORM public.chronicle_migrate_usage(first_id);
        RAISE EXCEPTION 'Accepted a row with no authenticated evidence';
    EXCEPTION WHEN no_data_found THEN NULL; END;

    INSERT INTO public.streams (study_id, study_key, participant_id, device_id, source_id)
        SELECT study_id, study_key, participant_id, device_id, 1
        FROM public.devices JOIN public.studies USING (study_id)
        WHERE study_id = study AND participant_id = 'fixture' AND random_device_id = phone
        RETURNING stream_id, device_id INTO STRICT sid, device;
    INSERT INTO public.builds VALUES (DEFAULT, 'android', 'direct', 'usage-fixture', '102');
    INSERT INTO public.uploads (received_at, device_id, records_sent, records_stored, records_duplicate,
                               records_rejected, body_bytes, wire_bytes, family, outcome)
        SELECT uploaded_at, device, 1, 1, 0, 0, 300, 200, 23, 1
        FROM chronicle_v17.chronicle_usage_events
        WHERE study_id = study::text AND participant_id = 'fixture' AND random_device_id = phone;
    INSERT INTO public.v17_usage_evidence
        SELECT v.legacy_row_id, sha256(record_send(v)), sid, u.upload_id, sha256(record_send(u)),
               'android', 'direct', 'usage-fixture', '102', v.event_timestamp + interval '1 second',
               0, 0, 0, 0, CASE WHEN v.usage_identity_version = 2 THEN 2 ELSE 3 END, NULL
        FROM chronicle_v17.chronicle_usage_events v JOIN public.uploads u ON u.received_at = v.uploaded_at
        WHERE v.study_id = study::text AND v.participant_id = 'fixture' AND v.random_device_id = phone
          AND u.device_id = device AND u.family = 23;
    ASSERT (SELECT count(*) = 8 FROM public.v17_usage_evidence WHERE stream_id = sid);

    BEGIN
        UPDATE chronicle_v17.chronicle_usage_events SET application_label = 'changed'
            WHERE legacy_row_id = first_id;
        PERFORM public.chronicle_migrate_usage(first_id);
        RAISE EXCEPTION 'Modified source accepted';
    EXCEPTION WHEN check_violation THEN ASSERT SQLERRM = 'Unmatched V17 usage evidence'; END;
    BEGIN
        SELECT legacy_row_id INTO STRICT rid FROM chronicle_v17.chronicle_usage_events
            WHERE client_event_id = 'legacy usage / 3' AND random_device_id = phone;
        UPDATE chronicle_v17.chronicle_usage_events SET random_device_id = NULL WHERE legacy_row_id = rid;
        UPDATE public.v17_usage_evidence p SET source_sha256 = sha256(record_send(v))
            FROM chronicle_v17.chronicle_usage_events v WHERE p.legacy_row_id = rid AND v.legacy_row_id = rid;
        PERFORM public.chronicle_migrate_usage(rid);
        RAISE EXCEPTION 'Missing original device inferred from the stream';
    EXCEPTION WHEN check_violation THEN ASSERT SQLERRM = 'Unmatched V17 usage evidence'; END;
    BEGIN
        UPDATE public.v17_usage_evidence SET version = 'not-verified' WHERE legacy_row_id = first_id;
        PERFORM public.chronicle_migrate_usage(first_id);
        RAISE EXCEPTION 'Unmatched build accepted';
    EXCEPTION WHEN check_violation THEN ASSERT SQLERRM = 'Unmatched V17 usage evidence'; END;
    BEGIN
        UPDATE public.uploads SET body_bytes = body_bytes + 1 WHERE device_id = device AND family = 23;
        PERFORM public.chronicle_migrate_usage(first_id);
        RAISE EXCEPTION 'Altered receipt accepted';
    EXCEPTION WHEN check_violation THEN ASSERT SQLERRM = 'Unmatched V17 usage evidence'; END;
    BEGIN
        UPDATE public.devices SET device_type = 'Ios' WHERE device_id = device;
        PERFORM public.chronicle_migrate_usage(first_id);
        RAISE EXCEPTION 'Platform mismatch accepted';
    EXCEPTION WHEN check_violation THEN ASSERT SQLERRM = 'Unmatched V17 usage evidence'; END;
    BEGIN
        UPDATE public.v17_usage_evidence SET offset_seconds = 64801 WHERE legacy_row_id = first_id;
        PERFORM public.chronicle_migrate_usage(first_id);
        RAISE EXCEPTION 'Invalid capture metadata accepted';
    EXCEPTION WHEN check_violation THEN NULL; END;
    -- Exercise service start/stop, an absent class, and a non-service activity with fresh evidence.
    -- Roll back each probe so the original eight rows still drive the final comparison.
    FOR service IN SELECT * FROM (VALUES
        (19, 'org.example.Sync', 'org.example.Sync'), (20, 'org.example.Sync', 'org.example.Sync'),
        (19, '', NULL), (20, NULL, NULL), (1, 'org.example.MainActivity', NULL)
    ) AS cases(kind, original_class, expected_class) LOOP
        BEGIN
            UPDATE chronicle_v17.chronicle_usage_events SET event_type = service.kind,
                activity_class = service.original_class WHERE legacy_row_id = first_id;
            UPDATE public.v17_usage_evidence p SET source_sha256 = sha256(record_send(v))
                FROM chronicle_v17.chronicle_usage_events v
                WHERE p.legacy_row_id = first_id AND v.legacy_row_id = first_id;
            assigned := public.chronicle_migrate_usage(first_id);
            ASSERT public.chronicle_migrate_usage(first_id) = assigned;
            ASSERT (SELECT service_class IS NOT DISTINCT FROM service.expected_class
                    FROM public.android_usage_events WHERE stream_id = sid AND record_id = assigned);
            ASSERT (SELECT record_send(x) = record_send(v)
                    FROM public.v17_usage_export x JOIN chronicle_v17.chronicle_usage_events v USING (legacy_row_id)
                    WHERE x.legacy_row_id = first_id);
            IF service.expected_class IS NOT NULL THEN
                UPDATE public.android_usage_events SET service_class = 'changed'
                    WHERE stream_id = sid AND record_id = assigned;
                ASSERT NOT EXISTS (SELECT FROM public.v17_usage_export WHERE legacy_row_id = first_id);
                BEGIN
                    PERFORM public.chronicle_migrate_usage(first_id);
                    RAISE EXCEPTION 'Accepted changed service class';
                EXCEPTION WHEN check_violation THEN ASSERT SQLERRM = 'Conflicting V17 usage replay'; END;
            END IF;
            RAISE SQLSTATE 'P1001';
        EXCEPTION WHEN SQLSTATE 'P1001' THEN NULL; END;
    END LOOP;
    -- The first observation is exactly at the cutoff. Recording and receipt are later.
    BEGIN
        INSERT INTO public.participant_purge_cutoffs (study_id, participant_block_token, cutoff_at)
            SELECT study, public.chronicle_participant_block_token(study, 'fixture'), event_timestamp
            FROM chronicle_v17.chronicle_usage_events WHERE legacy_row_id = first_id;
        BEGIN
            UPDATE public.participant_purge_cutoffs SET cutoff_at = cutoff_at + interval '1 microsecond'
                WHERE study_id = study AND participant_block_token = public.chronicle_participant_block_token(study, 'fixture');
            PERFORM public.chronicle_migrate_usage(first_id);
            RAISE EXCEPTION 'Purged observation accepted because of a later receipt';
        EXCEPTION WHEN check_violation THEN ASSERT SQLERRM = 'V17 usage predates participant purge'; END;
        assigned := public.chronicle_migrate_usage(first_id);
        ASSERT public.chronicle_migrate_usage(first_id) = assigned;
        BEGIN
            UPDATE public.participant_purge_cutoffs SET cutoff_at = cutoff_at + interval '1 microsecond'
                WHERE study_id = study AND participant_block_token = public.chronicle_participant_block_token(study, 'fixture');
            PERFORM public.chronicle_migrate_usage(first_id);
            RAISE EXCEPTION 'Replay bypassed the advanced purge cutoff';
        EXCEPTION WHEN check_violation THEN ASSERT SQLERRM = 'V17 usage predates participant purge'; END;
        RAISE SQLSTATE 'P1001';
    EXCEPTION WHEN SQLSTATE 'P1001' THEN NULL; END;
    ASSERT NOT EXISTS (SELECT FROM public.android_usage_events WHERE stream_id = sid);
    ASSERT NOT EXISTS (SELECT FROM public.v17_usage_identity WHERE stream_id = sid);
    FOR rid IN SELECT legacy_row_id FROM public.v17_usage_evidence WHERE stream_id = sid ORDER BY legacy_row_id LOOP
        assigned := public.chronicle_migrate_usage(rid);
        ASSERT public.chronicle_migrate_usage(rid) = assigned;
    END LOOP;
    ASSERT (SELECT count(*) = 8 FROM public.android_usage_events WHERE stream_id = sid);
    ASSERT (SELECT count(*) = 8 AND count(*) FILTER (WHERE client_event_id IS NULL) = 2
                   AND bool_or(client_event_id IS NOT NULL AND NOT pg_input_is_valid(client_event_id, 'uuid'))
                   AND bool_or(usage_identity_version = 2 AND uncertain_reread)
            FROM public.v17_usage_export WHERE study_id = study::text AND participant_id = 'fixture' AND random_device_id = phone);
    ASSERT NOT EXISTS (
        SELECT FROM chronicle_v17.chronicle_usage_events v LEFT JOIN public.v17_usage_export x USING (legacy_row_id)
        WHERE v.study_id = study::text AND v.participant_id = 'fixture' AND v.random_device_id = phone
          AND to_jsonb(v) IS DISTINCT FROM to_jsonb(x)
    ), 'Reconstructed usage differs from restored V17 values';
    ASSERT NOT EXISTS (SELECT FROM public.android_usage_events WHERE stream_id = sid AND service_class IS NOT NULL);
    BEGIN
        UPDATE public.v17_usage_identity SET legacy_username = 'changed' WHERE legacy_row_id = first_id;
        PERFORM public.chronicle_migrate_usage(first_id);
        RAISE EXCEPTION 'Accepted a changed V17 user label';
    EXCEPTION WHEN check_violation THEN ASSERT SQLERRM = 'Conflicting V17 usage replay'; END;
    BEGIN
        UPDATE public.v17_usage_evidence SET recorded_ns = 1 WHERE legacy_row_id = first_id;
        PERFORM public.chronicle_migrate_usage(first_id);
        RAISE EXCEPTION 'Conflicting replay accepted';
    EXCEPTION WHEN check_violation THEN ASSERT SQLERRM = 'Conflicting V17 usage replay'; END;
    BEGIN
        DELETE FROM chronicle_v17.chronicle_usage_events WHERE legacy_row_id = first_id;
        ASSERT NOT EXISTS (SELECT FROM public.v17_usage_evidence WHERE legacy_row_id = first_id);
        ASSERT EXISTS (SELECT FROM public.v17_usage_export WHERE legacy_row_id = first_id);
        RAISE SQLSTATE 'P1001';
    EXCEPTION WHEN SQLSTATE 'P1001' THEN NULL; END;
END
$$;

SAVEPOINT usage_restore;
DO $$
DECLARE
    study constant uuid := '00000000-0000-4000-8000-000000000001';
    first_id bigint;
    op uuid := gen_random_uuid();
    lease uuid := gen_random_uuid();
    ids bigint[];
    mapped chronicle_v17.mapped_records[];
    family text;
    remaining boolean;
    removed jsonb;
    other_study uuid := gen_random_uuid();
    kept bigint[];
BEGIN
    ids := ARRAY(SELECT stream_id FROM public.streams WHERE study_id = study AND participant_id = 'fixture');
    SELECT min(legacy_row_id) INTO first_id FROM public.v17_usage_identity WHERE stream_id = ANY(ids);
    ASSERT (SELECT count(*) = 3 FROM public.historical_sensor_samples WHERE stream_id = ANY(ids));
    ASSERT (SELECT count(*) = 1 FROM public.v17_screen_time_identity WHERE stream_id = ANY(ids));
    ASSERT (SELECT count(*) = 1 FROM public.v17_diagnostic_identity WHERE stream_id = ANY(ids));
    ASSERT (SELECT count(*) = 18 FROM public.v17_record_evidence WHERE stream_id = ANY(ids));
    mapped := ARRAY(SELECT m FROM chronicle_v17.mapped_records m
                    JOIN public.v17_record_evidence USING (source, legacy_row_id) WHERE stream_id = ANY(ids));
    ASSERT cardinality(mapped) = 18;
    UPDATE public.study_participants SET processing_blocked_at = now(), processing_block_reason = 'fixture',
        processing_blocked_by = 'fixture' WHERE study_id = study AND participant_id = 'fixture';
    BEGIN
        PERFORM public.chronicle_migrate_usage(first_id);
        RAISE EXCEPTION 'Replay bypassed a processing block';
    EXCEPTION WHEN check_violation THEN ASSERT SQLERRM = 'V17 collection unavailable'; END;
    INSERT INTO public.data_deletion_operations (operation_id, study_id, participant_id, mode, status,
        idempotency_key, requested_by, registry_version, operation_attempt_count, created_at, updated_at,
        worker_lease_token, worker_lease_expires_at)
    VALUES (op, study, 'fixture', 'WITHDRAW_AND_ERASE', 'ERASING', gen_random_uuid(), 'fixture',
            1, 1, now(), now(), lease, clock_timestamp() + interval '30 minutes');
    -- An old battery reading without a stream is still subject to erasure.
    -- Preserve a different participant and the same participant name in a different study.
    INSERT INTO chronicle_v17.battery_telemetry (study_id, participant_id, sample_id, sample_timestamp,
        timezone, uploaded_at, level_percent, charging_state)
    VALUES (study, 'other', 'keep-a', now(), 'Etc/UTC', now(), 30, 'CHARGING'),
           (other_study, 'fixture', 'keep-b', now(), 'Etc/UTC', now(), 40, 'CHARGING');
    kept := ARRAY(SELECT legacy_row_id FROM chronicle_v17.battery_telemetry
        WHERE sample_id IN ('keep-a','keep-b') ORDER BY legacy_row_id);

    BEGIN
        PERFORM public.chronicle_erase_storage(op, gen_random_uuid());
        RAISE EXCEPTION 'Archive erasure accepted an invalid lease';
    EXCEPTION WHEN no_data_found THEN NULL; END;
    ASSERT (SELECT count(*) = 5 FROM chronicle_v17.battery_telemetry);
    BEGIN
        ALTER TABLE chronicle_v17.upload_diagnostics RENAME TO unavailable_diagnostics;
        PERFORM public.chronicle_erase_storage(op, lease);
        RAISE EXCEPTION 'Missing archived family did not roll back the entire erasure';
    EXCEPTION WHEN undefined_table THEN NULL; END;
    ASSERT (SELECT count(*) = 5 FROM chronicle_v17.battery_telemetry);
    ASSERT (SELECT count(*) = 18 FROM public.v17_record_identity WHERE stream_id = ANY(ids));

    removed := public.chronicle_erase_storage(op, lease);
    ASSERT (SELECT count(*) = 22 AND sum(value::integer) = 33
            FROM jsonb_each_text(removed->'chronicle_v17'));
    ASSERT (removed->'chronicle_v17'->>'battery_telemetry')::integer = 3;
    ASSERT ARRAY(SELECT legacy_row_id FROM chronicle_v17.battery_telemetry ORDER BY legacy_row_id) = kept;
    FOR family IN SELECT jsonb_object_keys(removed->'chronicle_v17') LOOP
        EXECUTE format('SELECT EXISTS (SELECT FROM chronicle_v17.%I
                         WHERE study_id::uuid = $1 AND participant_id = $2)', family)
            INTO remaining USING study, 'fixture';
        ASSERT NOT remaining, family;
    END LOOP;
    ASSERT EXISTS (SELECT FROM chronicle_v17.diagnostic_text_erasures
        WHERE study_id = study AND participant_block_token = public.chronicle_participant_block_token(study, 'fixture')
          AND event_sha256 = sha256(convert_to('legacy diagnostic / 1','UTF8')));
    ASSERT (SELECT count(*) = 22 AND sum(value::integer) = 0
            FROM jsonb_each_text(public.chronicle_erase_storage(op, lease)->'chronicle_v17'));
    -- No converted rows remain to reveal a missing archive through their triggers.
    BEGIN
        -- A completed erasure already blocks late writes. Removing the archive alone
        -- must interrupt even an otherwise empty retry.
        ALTER SCHEMA chronicle_v17 RENAME TO unavailable_archive;
        PERFORM public.chronicle_erase_storage(op, lease);
        RAISE EXCEPTION 'Erasure ignored a missing V17 archive';
    EXCEPTION WHEN check_violation THEN ASSERT SQLERRM = 'Missing V17 archive on transitioned database'; END;
    ASSERT (removed->>'android_usage_events')::integer = 8;
    ASSERT (removed->>'android_sensor_bursts')::integer = 2;
    ASSERT (removed->>'ios_screen_time_captures')::integer = 1;
    ASSERT (removed->>'upload_diagnostics')::integer = 1;
    FOR family IN SELECT destination FROM chronicle_v17.record_families LOOP
        ASSERT (removed->>family)::integer = 1, family;
    END LOOP;
    FOREACH family IN ARRAY public.chronicle_stream_children() || ARRAY[
        'streams', 'stream_days', 'stream_status', 'historical_sensor_samples', 'v17_sensor_evidence',
        'v17_usage_identity', 'v17_usage_evidence', 'v17_diagnostic_identity', 'v17_diagnostic_evidence',
        'v17_screen_time_identity', 'v17_screen_time_evidence', 'v17_record_evidence', 'v17_record_identity'
    ] LOOP
        EXECUTE format('SELECT EXISTS (SELECT FROM public.%I WHERE stream_id = ANY($1))', family)
            INTO remaining USING ids;
        ASSERT NOT remaining, family;
    END LOOP;
    ASSERT NOT EXISTS (SELECT FROM public.uploads JOIN public.devices USING (device_id)
                       WHERE study_id = study AND participant_id = 'fixture');
    ASSERT NOT EXISTS (SELECT FROM chronicle_v17.mapped_records m WHERE m = ANY(mapped));
    ASSERT NOT EXISTS (SELECT FROM public.v17_usage_export WHERE study_id = study::text AND participant_id = 'fixture');
END
$$;
ROLLBACK TO usage_restore;
RELEASE SAVEPOINT usage_restore;
DO $$
DECLARE
    study constant uuid := '00000000-0000-4000-8000-000000000001';
BEGIN
    ASSERT (SELECT count(*) = 8 FROM public.v17_usage_export WHERE study_id = study::text AND participant_id = 'fixture');
    ASSERT (SELECT count(*) = 18 FROM chronicle_v17.mapped_records
            JOIN public.v17_record_evidence USING (source, legacy_row_id) JOIN public.streams USING (stream_id)
            WHERE study_id = study AND participant_id = 'fixture');
END
$$;
SELECT 'V17 usage transition, replay, export and erasure passed' AS result;
