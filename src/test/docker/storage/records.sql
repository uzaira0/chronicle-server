-- verify.sql creates the studies, device, build and time zone used below.
SET plpgsql.check_asserts = on;
SET timezone = 'America/Chicago';
SET ROLE chronicle_app;
SET app.authorized_studies = '00000000-0000-0000-0000-000000000001';
INSERT INTO public.streams (study_id, study_key, participant_id, device_id, source_id)
SELECT study_id, study_key, participant_id, device_id, source_id
FROM public.devices JOIN public.studies USING (study_id) CROSS JOIN public.sources
WHERE name IN (
    'android_battery',
    'android_accessibility_interaction',
    'android_audio_activity',
    'android_audio_content',
    'android_notification_activity',
    'android_sleep_segments',
    'android_activity_recognition',
    'android_health_connect',
    'android_connectivity',
    'android_app_network_usage',
    'android_device_settings',
    'ios_screen_time',
    'ios_screen_state',
    'ios_motion_activity',
    'ios_pedometer',
    'ios_battery',
    'ios_network_path',
    'ios_sound_classification',
    'ios_user_identification',
    'android_upload_diagnostics',
    'ios_chronicle_diagnostics'
);

DO $$
DECLARE
    ts timestamptz := '1970-01-01 00:00:00.001999+00';
    reread timestamptz := '1970-01-02 00:00:00+00';
    rid uuid := '00000000-0001-7000-8000-000000000000';
    sid bigint;
    item integer;
    capture public.ios_screen_time_captures;
    sample public.android_battery_readings;
BEGIN
    SELECT stream_id INTO STRICT sid FROM public.streams JOIN public.sources USING (source_id)
        WHERE name = 'ios_screen_time';
    INSERT INTO public.screen_time_items (stream_id, row_kind, app_name, bundle_identifier)
        VALUES (sid, 1, 'org.example', 'org.example') RETURNING screen_time_item_id INTO item;
    BEGIN
        INSERT INTO public.screen_time_items (stream_id, row_kind, app_name, bundle_identifier)
            VALUES (sid, 1, 'org.example', 'org.example');
        RAISE EXCEPTION 'Duplicate nullable Screen Time key';
    EXCEPTION WHEN unique_violation THEN NULL; END;
    INSERT INTO public.screen_time_items (stream_id, row_kind, bundle_identifier)
        VALUES (sid, 1, 'org.example');
    ASSERT (SELECT count(*) = 2 FROM public.screen_time_items);

    SELECT stream_id INTO STRICT sid FROM public.streams JOIN public.sources USING (source_id)
        WHERE name = 'android_battery';
    INSERT INTO public.android_battery_readings VALUES
        (ts, 1, rid, sid, 1, 1, 1, 65540, 100000, 65540, 65540, 1, 1, 1, 1, 1, false);
    SELECT stream_id INTO STRICT sid FROM public.streams JOIN public.sources USING (source_id)
        WHERE name = 'android_accessibility_interaction';
    INSERT INTO public.android_interaction_events VALUES
        (ts, 1, rid, sid, 1, 1, 0.4827, 0.3719, -123.456789, 987.654321, 1, 1, 1, 1, 1, 1, 65540,
         65540, 65540, 65540, -32769, 65540, 65540, 65540, 65540, 65540, 65540, 65540, 65540, 65540,
         1, 1, 1, false, 'ep-1', '  Exact.Ö  ', '  Exact.Ö  ');
    ASSERT (SELECT normalized_x = 0.4827::double precision
               AND normalized_y = 0.3719::double precision
               AND scroll_velocity_x_pixels_per_second = -123.456789::double precision
               AND scroll_velocity_y_pixels_per_second = 987.654321::double precision
               AND node_bounds_left_pixels = -32769
               AND episode_id = 'ep-1'
            FROM public.android_interaction_events);
    SELECT stream_id INTO STRICT sid FROM public.streams JOIN public.sources USING (source_id)
        WHERE name = 'android_audio_activity';
    INSERT INTO public.android_audio_events VALUES
        (ts, 1, rid, sid, 1, 1, 1, 65540, 65540, 1, 1, 1, 1, 1, false, false, false, false,
         '  Exact.Ö  ', '  Exact.Ö  ');
    SELECT stream_id INTO STRICT sid FROM public.streams JOIN public.sources USING (source_id)
        WHERE name = 'android_audio_content';
    INSERT INTO public.android_audio_content_events VALUES
        (ts, 1, rid, sid, 1, 1, 1, 1, 1, 1, '  Exact.Ö  ', '  Exact.Ö  ', '  Exact.Ö  ',
        '  Exact.Ö  ');
    SELECT stream_id INTO STRICT sid FROM public.streams JOIN public.sources USING (source_id)
        WHERE name = 'android_notification_activity';
    INSERT INTO public.android_notification_events VALUES
        (ts, 1, rid, sid, 1, 1, 1, 65540, 1, 1, false, '  Exact.Ö  ', 'vendor.category.Ö');
    ASSERT (SELECT category = 'vendor.category.Ö' FROM public.android_notification_events);
    SELECT stream_id INTO STRICT sid FROM public.streams JOIN public.sources USING (source_id)
        WHERE name = 'android_sleep_segments';
    INSERT INTO public.android_sleep_events VALUES
        (ts, 1, rid, sid, ts, ts, 1, 1, 1, 1, 1, 65540, 65540, 65540, 1, 1, 1, 1, 1);
    SELECT stream_id INTO STRICT sid FROM public.streams JOIN public.sources USING (source_id)
        WHERE name = 'android_activity_recognition';
    INSERT INTO public.android_activity_recognition_events VALUES
        (ts, 1, rid, sid, 1, 1, 1, 65540, 1, 1, 1);
    SELECT stream_id INTO STRICT sid FROM public.streams JOIN public.sources USING (source_id)
        WHERE name = 'android_health_connect';
    INSERT INTO public.android_health_metrics VALUES
        (reread, 1, rid, sid, 1, ts, ts, 1, 1, 1, 1, 1, 1, 1, 1, 1, 'legacy μg/m³', '  Exact.Ö  ');
    SELECT stream_id INTO STRICT sid FROM public.streams JOIN public.sources USING (source_id)
        WHERE name = 'android_connectivity';
    INSERT INTO public.android_connectivity_events VALUES
        (ts, 1, rid, sid, 1, 1, 1, 1, 1, 1, false, false, false);
    SELECT stream_id INTO STRICT sid FROM public.streams JOIN public.sources USING (source_id)
        WHERE name = 'android_app_network_usage';
    INSERT INTO public.android_network_usage_buckets VALUES
        (reread, 1, rid, sid, 1, 1, ts, ts, 1, 1, 1, 1, 1, 1, 1, 1, 1, '  Exact.Ö  ');
    SELECT stream_id INTO STRICT sid FROM public.streams JOIN public.sources USING (source_id)
        WHERE name = 'android_device_settings';
    INSERT INTO public.android_settings_snapshots (recorded_at, upload_id, record_id, stream_id, storage_free_bytes,
        storage_total_bytes, font_scale, zone_id, offset_seconds, build_id, screen_brightness, media_volume,
        media_volume_max, ring_volume, ring_volume_max, notification_volume, notification_volume_max, alarm_volume,
        alarm_volume_max, recorded_ns, thermal_status, ringer_mode, is_dark_mode, is_accessibility_enabled,
        is_dnd_active, is_battery_saver, is_auto_rotate, is_location_enabled, is_screen_brightness_auto) VALUES
        (ts, 1, rid, sid, 1, 1, 1.123456789, 1, 1, 1, 65540, 65540, 65540, 65540, 65540, 65540,
         65540, 65540, 65540, 1, 1, 1, false, false, false, false, false, false, false);
    ASSERT (SELECT font_scale = 1.123456789::double precision
            FROM public.android_settings_snapshots);
    SELECT stream_id INTO STRICT sid FROM public.streams JOIN public.sources USING (source_id)
        WHERE name = 'ios_screen_time';
    INSERT INTO public.ios_screen_time_captures VALUES
        (ts, 1, rid, sid, ts, ts, ts, ts, ts + interval '1 microsecond', ts, gen_random_uuid(), 1, DEFAULT, NULL, 1, 1, 1,
        item, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, NULL, NULL, NULL, NULL, 1, 1, 1, 1, 1, 1, 1, NULL);
    SELECT stream_id INTO STRICT sid FROM public.streams JOIN public.sources USING (source_id)
        WHERE name = 'ios_screen_state';
    INSERT INTO public.ios_screen_state_events VALUES
        (ts, 1, rid, sid, 1, 1, 1, 1, 1, 1, '  Exact.Ö  ');
    SELECT stream_id INTO STRICT sid FROM public.streams JOIN public.sources USING (source_id)
        WHERE name = 'ios_motion_activity';
    INSERT INTO public.ios_motion_activities VALUES
        (ts, 1, rid, sid, ts, 1, 1, 1, 1, 1, 1, 1, false, false, false, false, false,
        false);
    SELECT stream_id INTO STRICT sid FROM public.streams JOIN public.sources USING (source_id)
        WHERE name = 'ios_pedometer';
    INSERT INTO public.ios_pedometer_bins VALUES
        (ts, 1, rid, sid, ts, ts, 2147483648, 123.456789, 0.123456789, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1);
    ASSERT (SELECT steps = 2147483648
               AND distance_meters = 123.456789::double precision
               AND average_active_pace_seconds_per_meter = 0.123456789::double precision
            FROM public.ios_pedometer_bins);
    SELECT stream_id INTO STRICT sid FROM public.streams JOIN public.sources USING (source_id)
        WHERE name = 'ios_battery';
    INSERT INTO public.ios_battery_readings VALUES
        (ts, 1, rid, sid, 0.6, 1, 1, 1, 1, 1, false, '  Exact.Ö  ');
    SELECT stream_id INTO STRICT sid FROM public.streams JOIN public.sources USING (source_id)
        WHERE name = 'ios_network_path';
    INSERT INTO public.ios_network_path_events VALUES
        (ts, 1, rid, sid, 1, 1, 1, 1, 1, false, false, '{1,2}');
    SELECT stream_id INTO STRICT sid FROM public.streams JOIN public.sources USING (source_id)
        WHERE name = 'ios_sound_classification';
    INSERT INTO public.ios_sound_classifications VALUES
        (ts, 1, rid, sid, ts, 1, 1, 1, 1, 1, 1, 1, '[]');
    SELECT stream_id INTO STRICT sid FROM public.streams JOIN public.sources USING (source_id)
        WHERE name = 'ios_user_identification';
    INSERT INTO public.ios_user_identifications VALUES
        (ts, 1, rid, sid, ts, ts, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 'Someone Else');
    SELECT stream_id INTO STRICT sid FROM public.streams JOIN public.sources USING (source_id)
        WHERE name = 'android_upload_diagnostics';
    INSERT INTO public.upload_diagnostics (recorded_at, upload_id, record_id, stream_id, first_occurred_at,
        last_occurred_at, build_id, diagnostic_day, occurrence_count, recorded_ns, module_family, issue_code,
        first_occurred_ns, last_occurred_ns, http_status, capture_hold_reason, error_type) VALUES
        (reread, 1, rid, sid, ts, ts, 1, DATE '1970-01-01', 65540, 1, 1, 1, 1, 1, 503, 1,
        'Example.CustomFailure');
    ASSERT (SELECT error_type = 'Example.CustomFailure' FROM public.upload_diagnostics);
    INSERT INTO public.release_spans (released_at, upload_id, record_id, stream_id, first_captured_at,
        last_captured_at, accept_mark, accept_system_identifier, build_id, row_count, accept_timeline,
        released_ns, first_captured_ns, last_captured_ns, source_id)
    SELECT ts, 1, rid, sid, ts, ts, current_lsn, system_identifier, 1, 1, timeline, 0, 0, 0, 8
    FROM public.chronicle_coverage();
    ASSERT NOT has_table_privilege('public.release_restores', 'INSERT,UPDATE,DELETE');
    ASSERT NOT has_function_privilege(
        'public.chronicle_record_release_restore(uuid,bigint,integer,bigint,integer,pg_lsn)', 'EXECUTE');
    BEGIN
        INSERT INTO public.release_spans VALUES
            (ts, 1, '00000000-0001-7000-8000-000000000001', sid, ts, ts, '0/1', 1, NULL,
             gen_random_uuid(), 1, 1, 1, 0, 0, 0, 8, 1);
        RAISE EXCEPTION 'Phone supplied a restore verdict';
    EXCEPTION WHEN insufficient_privilege THEN NULL; END;

    INSERT INTO public.upload_loss_counts VALUES (3, 2, 1, '1970-01-01', 8, 1);
    INSERT INTO public.upload_loss_counts VALUES (2, 1, 1, '1970-01-01', 8, 1)
        ON CONFLICT (device_id, count_day, source_id, reason) DO UPDATE
        SET loss_count = excluded.loss_count, counter_sequence = excluded.counter_sequence
        WHERE excluded.counter_sequence > upload_loss_counts.counter_sequence;
    ASSERT (SELECT loss_count = 3 FROM public.upload_loss_counts);
    ASSERT (SELECT occurrence_count = 65540 FROM public.upload_diagnostics);
    INSERT INTO public.upload_diagnostics
        SELECT (jsonb_populate_record(d, jsonb_build_object('stream_id', s.stream_id))).*
        FROM public.upload_diagnostics d CROSS JOIN public.streams s JOIN public.sources USING (source_id)
        WHERE name = 'ios_chronicle_diagnostics';
    ASSERT (SELECT count(*) = 2 FROM public.upload_diagnostics);
    ASSERT (SELECT source_package = '  Exact.Ö  ' AND unit = 'legacy μg/m³' FROM public.android_health_metrics);
    ASSERT (SELECT package_name = '  Exact.Ö  ' FROM public.android_network_usage_buckets);
    SELECT * INTO STRICT sample FROM public.android_battery_readings;
    ASSERT sample.battery_level = 65540 AND sample.battery_scale = 100000;
    BEGIN
        INSERT INTO public.android_battery_readings SELECT sample.*;
        RAISE EXCEPTION 'Duplicate record';
    EXCEPTION WHEN unique_violation THEN NULL; END;
    BEGIN
        sample.record_id := '00000000-0001-7000-8000-000000000001';
        sample.recorded_ns := 1000;
        INSERT INTO public.android_battery_readings SELECT sample.*;
        RAISE EXCEPTION 'Out-of-range nanosecond remainder';
    EXCEPTION WHEN check_violation THEN NULL; END;
    sample.recorded_ns := 999;
    BEGIN
        sample.offset_seconds := -64801;
        INSERT INTO public.android_battery_readings SELECT sample.*;
        RAISE EXCEPTION 'Out-of-range UTC offset';
    EXCEPTION WHEN check_violation THEN NULL; END;
    sample.offset_seconds := -64800;
    BEGIN
        sample.stream_id := sid;
        INSERT INTO public.android_battery_readings SELECT sample.*;
        RAISE EXCEPTION 'Wrong source';
    EXCEPTION WHEN insufficient_privilege THEN NULL; END;
    SELECT * INTO STRICT capture FROM public.ios_screen_time_captures;
    capture.record_id := '00000000-0001-7000-8000-000000000001';
    BEGIN
        capture.first_pickup_at := NULL;
        INSERT INTO public.ios_screen_time_captures OVERRIDING USER VALUE SELECT capture.*;
        RAISE EXCEPTION 'Partial optional timestamp';
    EXCEPTION WHEN check_violation THEN NULL; END;
    capture.first_pickup_ns := NULL;
    capture.first_pickup_offset_seconds := NULL;
    capture.capture_sequence_generation := NULL;
    BEGIN
        INSERT INTO public.ios_screen_time_captures OVERRIDING USER VALUE SELECT capture.*;
        RAISE EXCEPTION 'Unpaired Screen Time sequence';
    EXCEPTION WHEN check_violation THEN NULL; END;
    capture.capture_sequence := NULL;
    BEGIN
        capture.pickups_without_app_count := -1;
        INSERT INTO public.ios_screen_time_captures OVERRIDING USER VALUE SELECT capture.*;
        RAISE EXCEPTION 'Negative pickups';
    EXCEPTION WHEN check_violation THEN NULL; END;
    capture.pickups_without_app_count := 0;
    BEGIN
        capture.longest_activity_end_at := capture.longest_activity_start_at;
        INSERT INTO public.ios_screen_time_captures OVERRIDING USER VALUE SELECT capture.*;
        RAISE EXCEPTION 'Zero-length activity';
    EXCEPTION WHEN check_violation THEN NULL; END;
    capture.longest_activity_end_at := NULL;
    capture.longest_activity_end_offset_seconds := NULL;
    capture.longest_activity_end_ns := NULL;
    BEGIN
        INSERT INTO public.ios_screen_time_captures OVERRIDING USER VALUE SELECT capture.*;
        RAISE EXCEPTION 'One-sided activity';
    EXCEPTION WHEN check_violation THEN NULL; END;
    capture.longest_activity_start_at := NULL;
    capture.longest_activity_start_offset_seconds := NULL;
    capture.longest_activity_start_ns := NULL;
    capture.device_model := 'model-at-capture';
    INSERT INTO public.ios_screen_time_captures OVERRIDING USER VALUE SELECT capture.*;
    ASSERT (SELECT device_model = 'model-at-capture' FROM public.ios_screen_time_captures
            ORDER BY recorded_at DESC, capture_order DESC LIMIT 1);
END
$$;

DO $$
DECLARE
    family regclass;
    visible boolean;
    wrong_id uuid;
BEGIN
    FOREACH family IN ARRAY ARRAY[
        'public.android_battery_readings'::regclass,
        'public.android_interaction_events'::regclass,
        'public.android_audio_events'::regclass,
        'public.android_audio_content_events'::regclass,
        'public.android_notification_events'::regclass,
        'public.android_sleep_events'::regclass,
        'public.android_activity_recognition_events'::regclass,
        'public.android_health_metrics'::regclass,
        'public.android_connectivity_events'::regclass,
        'public.android_network_usage_buckets'::regclass,
        'public.android_settings_snapshots'::regclass,
        'public.ios_screen_time_captures'::regclass,
        'public.ios_screen_state_events'::regclass,
        'public.ios_motion_activities'::regclass,
        'public.ios_pedometer_bins'::regclass,
        'public.ios_battery_readings'::regclass,
        'public.ios_network_path_events'::regclass,
        'public.ios_sound_classifications'::regclass,
        'public.ios_user_identifications'::regclass,
        'public.upload_diagnostics'::regclass,
        'public.release_spans'::regclass,
        'public.screen_time_items'::regclass,
        'public.upload_loss_counts'::regclass
    ] LOOP
        ASSERT (SELECT relrowsecurity AND relforcerowsecurity AND public.pg_tde_is_encrypted(oid)
                FROM pg_class WHERE oid = family), family::text;
        IF family = 'public.upload_loss_counts'::regclass THEN
            -- V9.8 appends the report clock after the two smallints. The four
            -- alignment bytes move inside the tuple without increasing its aligned size.
            ASSERT (SELECT array_agg(attlen ORDER BY attnum) = ARRAY[8,8,4,4,2,2,8]::smallint[]
                    AND bool_and(attnotnull)
                    AND bool_and(attname = 'last_report_at' AND atttypid = 'timestamptz'::regtype)
                        FILTER (WHERE attnum = 7)
                FROM pg_attribute WHERE attrelid = family AND attnum > 0 AND NOT attisdropped), family::text;
            ASSERT (SELECT pg_column_size(c) = 64 FROM public.upload_loss_counts c), family::text;
        ELSE
            ASSERT NOT EXISTS (
                SELECT FROM (
                    SELECT attlen, lag(attlen) OVER (ORDER BY attnum) AS previous_length
                    FROM pg_attribute WHERE attrelid = family AND attnum > 0 AND NOT attisdropped
                ) AS columns
                WHERE least(previous_length, 8) < least(attlen, 8)
            ), family::text;
        END IF;
        ASSERT NOT has_table_privilege(family, 'DELETE,TRUNCATE'), family::text;
        IF family = 'public.ios_screen_time_captures'::regclass THEN
            ASSERT NOT has_table_privilege(family, 'UPDATE'), family::text;
            ASSERT (SELECT array_agg(attname::text ORDER BY attname COLLATE "C") = ARRAY[
                'device_model', 'first_pickup_at', 'first_pickup_ns', 'first_pickup_offset_seconds',
                'longest_activity_end_at', 'longest_activity_end_ns', 'longest_activity_end_offset_seconds',
                'longest_activity_start_at', 'longest_activity_start_ns', 'longest_activity_start_offset_seconds',
                'pickups_without_app_count', 'screen_time_updated_at', 'screen_time_updated_ns',
                'screen_time_updated_offset_seconds'
            ] FROM pg_attribute WHERE attrelid = family AND attnum > 0 AND NOT attisdropped
                AND has_column_privilege(family, attnum, 'UPDATE')), family::text;
        ELSIF family = 'public.upload_diagnostics'::regclass THEN
            ASSERT NOT has_table_privilege(family, 'UPDATE'), family::text;
            ASSERT (SELECT array_agg(attname::text ORDER BY attname COLLATE "C") =
                    ARRAY['error_type', 'http_status', 'occurrence_count']
                FROM pg_attribute WHERE attrelid = family AND attnum > 0 AND NOT attisdropped
                AND has_column_privilege(family, attnum, 'UPDATE')), family::text;
        ELSIF family <> 'public.upload_loss_counts'::regclass THEN
            ASSERT NOT has_any_column_privilege(family, 'UPDATE'), family::text;
        END IF;
        EXECUTE format('SELECT EXISTS (SELECT FROM %s)', family) INTO visible;
        ASSERT visible, family::text;
        IF family NOT IN ('public.screen_time_items'::regclass, 'public.upload_loss_counts'::regclass) THEN
            ASSERT (SELECT pg_get_constraintdef(oid) = 'PRIMARY KEY (stream_id, record_id)'
                    FROM pg_constraint WHERE conrelid = family AND contype = 'p'), family::text;
            ASSERT (SELECT count(*) = CASE WHEN family = 'public.ios_screen_time_captures'::regclass
                                           THEN 3 ELSE 1 END
                    FROM pg_index WHERE indrelid = family), family::text;
            FOREACH wrong_id IN ARRAY ARRAY[gen_random_uuid(), '00000000-0002-7000-8000-000000000000'::uuid]
            LOOP
                BEGIN
                    EXECUTE format('INSERT INTO %1$s OVERRIDING USER VALUE
                        SELECT (jsonb_populate_record(r, jsonb_build_object(''record_id'', $1))).*
                        FROM %1$s r LIMIT 1', family) USING wrong_id;
                    RAISE EXCEPTION 'Bad record ID accepted by %', family;
                EXCEPTION WHEN check_violation THEN NULL; END;
            END LOOP;
        END IF;
        SET LOCAL app.authorized_studies = '00000000-0000-0000-0000-000000000002';
        EXECUTE format('SELECT EXISTS (SELECT FROM %s)', family) INTO visible;
        ASSERT NOT visible, family::text;
        SET LOCAL app.authorized_studies = '00000000-0000-0000-0000-000000000001';
    END LOOP;
END
$$;
RESET ROLE;
-- Model a restored row, a late arrival, a boundary race, and an unverified future mark.
DO $$
DECLARE
    span public.release_spans;
    operation uuid := gen_random_uuid();
    old_system bigint;
BEGIN
    SELECT * INTO STRICT span FROM public.release_spans;
    old_system := span.accept_system_identifier - 1;
    UPDATE public.release_spans SET accept_system_identifier = old_system, accept_timeline = 1, accept_mark = '0/1';
    PERFORM public.chronicle_record_release_restore(operation, old_system, 1, old_system, 1, '0/2');
    PERFORM public.chronicle_record_release_restore(operation, old_system, 1, old_system, 1, '0/2');
    ASSERT (SELECT verdict = 1 AND verdict_restore_op = operation FROM public.release_spans);
    BEGIN
        PERFORM public.chronicle_record_release_restore(operation, old_system, 1, old_system, 1, '0/3');
        RAISE EXCEPTION 'Changed restore boundary accepted';
    EXCEPTION WHEN check_violation THEN NULL; END;
    span.record_id := '00000000-0001-7000-8000-000000000011';
    span.accept_mark := 'FFFFFFFF/FFFFFFFF';
    BEGIN
        INSERT INTO public.release_spans SELECT span.*;
        RAISE EXCEPTION 'Future mark accepted';
    EXCEPTION WHEN check_violation THEN NULL; END;
    span.accept_system_identifier := old_system;
    span.accept_timeline := 1;
    span.accept_mark := '0/1';
    INSERT INTO public.release_spans SELECT span.*;
    ASSERT (SELECT verdict = 1 AND verdict_restore_op = operation FROM public.release_spans WHERE record_id = span.record_id);
    span.record_id := '00000000-0001-7000-8000-000000000012';
    span.accept_mark := '0/2';
    INSERT INTO public.release_spans SELECT span.*;
    span.record_id := '00000000-0001-7000-8000-000000000013';
    span.accept_mark := '0/3';
    INSERT INTO public.release_spans SELECT span.*;
    ASSERT (SELECT count(*) = 2 FROM public.release_spans WHERE verdict IS NULL AND verdict_restore_op IS NULL);
END
$$;
-- Simulate importing a pre-sequence capture and resuming writes at the same timestamp.
DO $$
DECLARE
    legacy public.ios_screen_time_captures;
    next_order bigint;
BEGIN
    SELECT * INTO STRICT legacy FROM public.ios_screen_time_captures WHERE capture_sequence IS NULL;
    legacy.record_id := '00000000-0001-7000-8000-000000000004';
    BEGIN
        INSERT INTO public.ios_screen_time_captures OVERRIDING USER VALUE SELECT legacy.*;
        RAISE EXCEPTION 'Duplicate pre-sequence retry';
    EXCEPTION WHEN unique_violation THEN NULL; END;
    legacy.capture_order := 10000;
    legacy.duration_seconds := legacy.duration_seconds + 1;
    legacy.record_id := '00000000-0001-7000-8000-000000000003';
    INSERT INTO public.ios_screen_time_captures OVERRIDING SYSTEM VALUE SELECT legacy.*;
    PERFORM setval(pg_get_serial_sequence('public.ios_screen_time_captures', 'capture_order'),
                   max(capture_order)) FROM public.ios_screen_time_captures;
    legacy.record_id := '00000000-0001-7000-8000-000000000002';
    legacy.duration_seconds := legacy.duration_seconds + 1;
    INSERT INTO public.ios_screen_time_captures OVERRIDING USER VALUE SELECT legacy.*
        RETURNING capture_order INTO next_order;
    ASSERT next_order > 10000;
    ASSERT (SELECT record_id = legacy.record_id FROM public.ios_screen_time_captures
            ORDER BY recorded_at DESC, capture_order DESC LIMIT 1);
END
$$;
SELECT 'Record families passed' AS result;
