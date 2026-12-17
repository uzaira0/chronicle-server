-- Disposable V17 corpus only. Run once with psql -X -1 -v ON_ERROR_STOP=1.
DO $$
DECLARE
    study constant uuid := '00000000-0000-4000-8000-000000000001';
    android constant uuid := '00000000-0000-4000-8000-000000000002';
    ios constant uuid := '00000000-0000-4000-8000-000000000003';
    candidate constant uuid := '00000000-0000-4000-8000-000000000004';
    person constant text := 'fixture';
    zone_name constant text := 'Etc/UTC';
    observed constant timestamptz := '2026-01-01 01:00:00+00';
    received constant timestamptz := '2026-01-01 02:00:00+00';
    millis constant bigint := extract(epoch FROM observed) * 1000;
    producer constant text := '2026.01.01 (17)';
BEGIN
    IF current_database() <> 'chronicle_migration_test' THEN
        RAISE EXCEPTION 'Only the disposable Flyway corpus database is supported';
    END IF;
    INSERT INTO public.studies (study_id, title) VALUES (study, 'Storage conversion fixture');
    INSERT INTO public.candidates (candidate_id) VALUES (candidate);
    INSERT INTO public.study_participants (study_id, participant_id, candidate_id, participation_status)
    VALUES (study, person, candidate, 'ENROLLED');
    INSERT INTO public.devices (study_id, participant_id, random_device_id, device_type, source_device)
    VALUES (study, person, android, 'Android', '{}'), (study, person, ios, 'Ios', '{}');

    INSERT INTO public.android_sensor_data (study_id, participant_id, random_device_id, sample_id, sensor_type,
        sample_timestamp, timezone, uploaded_at, accuracy, x, y, z, w, "values")
    VALUES
        (study, person, android, '00000000-0000-4000-8000-000000000011', 'accelerometer',
         observed, zone_name, received, -1, 1.25, -2.5, 3.75, NULL, '[1.25,-2.5,3.75]'),
        (study, person, android, '00000000-0000-4000-8000-000000000012', 'accelerometer',
         observed + interval '10 ms', zone_name, received, 3, 1.5, -2.25, 3.5, NULL, '[1.5,-2.25,3.5]'),
        (study, person, android, '00000000-0000-4000-8000-000000000013', 'rotationVector',
         observed + interval '20 ms', zone_name, received, 2, 0.125, -0.25, 0.375, 0.5, '[0.125,-0.25,0.375,0.5,0.625]');
    IF current_setting('chronicle.sensor_fixture_only', true) = 'on' THEN RETURN; END IF;
    INSERT INTO public.battery_telemetry (study_id, participant_id, sample_id, sample_timestamp, timezone,
        uploaded_at, level_percent, charging_state, random_device_id, device_type, producer_version)
    VALUES
        (study, person, 'old battery / 1', observed, zone_name, received, 42, 'CHARGING', NULL, NULL, NULL),
        (study, person, 'AAAAAAAA-0000-4000-8000-000000000014', observed, zone_name, received,
         64, 'UNPLUGGED', ios, 'Ios', producer),
        (study, person, 'android battery / 3', observed, 'Asia/Kathmandu', received, 73, 'CHARGING',
         android, 'Android', producer);

    INSERT INTO public.android_device_sensor_availability (study_id, participant_id, random_device_id,
        available_sensors, screen_width_pixels, screen_height_pixels, screen_density_dpi, reported_at)
    VALUES (study, person, android, ARRAY['accelerometer', 'rotationVector'], 1080, 1920, 420, received);
    INSERT INTO public.app_usage_survey (study_id, participant_id, submission_date, application_label,
        app_package_name, event_timestamp, timezone, users, survey_date)
    SELECT study, person, received + interval '1 day', 'Example', 'org.example', stamp, zone_name,
           ARRAY['fixture'], DATE '2026-01-01'
    FROM (VALUES (observed), (observed + interval '5 minutes')) AS answers(stamp);
    INSERT INTO public.questionnaires (study_id, questionnaire_id, title, questions, active, created_at)
    VALUES (study, '00000000-0000-4000-8000-000000000041', 'Fixture', '[]', true, observed);
    INSERT INTO public.questionnaire_submissions (study_id, participant_id, submission_id,
        questionnaire_id, completed_at, question_title, response)
    VALUES (study, person, '00000000-0000-4000-8000-000000000042',
            '00000000-0000-4000-8000-000000000041', received, 'Activity, location', ARRAY['Reading','Home']);

    -- V13 includes receipt time in the legacy key. Both NULL-ID receipts must survive conversion.
    INSERT INTO public.chronicle_usage_events (study_id, participant_id, random_device_id, event_timestamp,
        timezone, username, app_package_name, application_label, interaction_type, event_type,
        uploaded_at, client_event_id, usage_identity_version, uncertain_reread)
    VALUES
        (study, person, android, observed, zone_name, '', 'org.example', 'Example', 'Activity Resumed',
         1, received, NULL, NULL, NULL),
        (study, person, android, observed, zone_name, '', 'org.example', 'Example', 'Activity Resumed',
         1, received + interval '1 second', NULL, NULL, NULL),
        (study, person, android, observed, zone_name, 'guest', 'org.example', '  Exact.Ö  ', 'Legacy label',
         987, received + interval '2 seconds', 'legacy usage / 3', NULL, NULL),
        (study, person, android, observed, zone_name, 'guest', 'org.example', 'Example', 'Activity Paused',
         2, received + interval '3 seconds', '00000000-0000-4000-8000-000000000015', 2, true);

    -- Keep this screen and app session in its own download window, apart from the tied legacy events.
    -- Distinct receipt times let the evidence fixture identify each upload unambiguously.
    INSERT INTO public.chronicle_usage_events (study_id, participant_id, random_device_id, event_timestamp,
        timezone, username, app_package_name, application_label, activity_class, interaction_type, event_type,
        uploaded_at, client_event_id, usage_identity_version, uncertain_reread)
    VALUES
        (study, person, android, observed + interval '299 seconds', zone_name, 'guest', 'android', 'Android System',
         NULL, 'Screen Interactive', 15, received + interval '4 seconds', '00000000-0000-4000-8000-000000000051', 2, false),
        (study, person, android, observed + interval '5 minutes', zone_name, 'guest', 'org.example', 'Example',
         'org.example.MainActivity', 'Activity Resumed', 1, received + interval '5 seconds', '019b7716-2a60-7000-8000-000000000001', 2, false),
        (study, person, android, observed + interval '6 minutes', zone_name, 'guest', 'org.example', 'Example',
         'org.example.MainActivity', 'Activity Stopped', 23, received + interval '6 seconds', '019b7717-14c0-7000-8000-000000000002', 2, false),
        (study, person, android, observed + interval '361 seconds', zone_name, 'guest', 'android', 'Android System',
         NULL, 'Screen Non-Interactive', 16, received + interval '7 seconds', '00000000-0000-4000-8000-000000000054', 2, false);

    INSERT INTO public.upload_diagnostics (study_id, participant_id, random_device_id, event_id, diagnostic_day,
        module_family, issue_code, occurrence_count, first_occurred_at, last_occurred_at, error_type, uploaded_at)
    VALUES (study, person, android, 'legacy diagnostic / 1', '2026-01-01', 'SENSOR', 'UPLOAD_FAILURE',
            3, observed, observed + interval '7 minutes', 'Example.LegacyError', received);

    -- The ten Android sources below have no device column. Repeated IDs across sources are intentional.
    INSERT INTO public.interaction_events (study_id, participant_id, event_id, sample_timestamp, timezone,
        uploaded_at, event_type, foreground_package, element_role, grid_col, grid_row, grid_cols, grid_rows)
    VALUES (study, person, 'legacy 1', observed, zone_name, received, 'CLICK', 'org.example', 'button', 2, 3, 8, 12);
    INSERT INTO public.app_audio_activity (study_id, participant_id, event_id, sample_timestamp, timezone,
        uploaded_at, event_type, audio_active, audio_package)
    VALUES (study, person, 'legacy 1', observed, zone_name, received, 'PLAYBACK', true, 'org.example');
    INSERT INTO public.app_audio_content (study_id, participant_id, event_id, sample_timestamp, timezone,
        uploaded_at, audio_package, title, artist, album, duration_millis, position_millis)
    VALUES (study, person, 'legacy 1', observed, zone_name, received, 'org.example', 'Song', 'A', 'B', 180000, 3100);
    INSERT INTO public.notification_activity (study_id, participant_id, event_id, sample_timestamp, timezone,
        uploaded_at, event_type, package_name, category, importance, ongoing)
    VALUES (study, person, 'legacy 1', observed, zone_name, received, 'POSTED', 'org.example', 'custom/Ö', 3, false);
    INSERT INTO public.sleep_events (study_id, participant_id, event_id, sample_timestamp, timezone,
        uploaded_at, event_type, confidence, light, motion)
    VALUES (study, person, 'legacy 1', observed, zone_name, received, 'CLASSIFY', 89, 2, 1);
    INSERT INTO public.activity_recognition_events (study_id, participant_id, event_id, sample_timestamp,
        timezone, uploaded_at, activity_type, confidence)
    VALUES (study, person, 'legacy 1', observed, zone_name, received, 'WALKING', 92);
    INSERT INTO public.health_metrics (study_id, participant_id, event_id, sample_timestamp, timezone,
        uploaded_at, metric_type, metric_value, unit, start_millis, end_millis)
    VALUES (study, person, 'legacy 1', observed, zone_name, received, 'steps', 23, 'count', millis - 60000, millis);
    INSERT INTO public.connectivity_state_events (study_id, participant_id, event_id, sample_timestamp,
        timezone, uploaded_at, event_type, connected, transport, metered, validated)
    VALUES (study, person, 'legacy 1', observed, zone_name, received, 'AVAILABLE', true, 'WIFI', false, true);
    INSERT INTO public.app_network_usage (study_id, participant_id, event_id, sample_timestamp, timezone,
        uploaded_at, package_name, network_type, rx_bytes, tx_bytes, bucket_start_millis, bucket_end_millis)
    VALUES (study, person, 'legacy 1', observed, zone_name, received, 'org.example', 'WIFI', 4123, 509, millis - 60000, millis);
    INSERT INTO public.device_settings (study_id, participant_id, event_id, sample_timestamp, timezone,
        uploaded_at, dark_mode, font_scale, storage_free_bytes)
    VALUES (study, person, 'legacy 1', observed, zone_name, received, true, 1.125, 4294967296);

    INSERT INTO public.ios_screen_time_usage (study_id, participant_id, random_device_id, record_id, row_kind,
        captured_at, observation_start, observation_end, timezone, uploaded_at, app_name, bundle_identifier,
        category_name, device_model, duration_seconds, pickup_count, notification_count)
    VALUES (study, person, ios, '00000000-0000-4000-8000-000000000021', 'application', received, observed,
            received, zone_name, received, '  Exact.Ö  ', 'org.example.ios', NULL, 'FixturePhone', 137, 4, 2);
    INSERT INTO public.ios_screen_state_events (study_id, participant_id, random_device_id, record_id,
        recorded_at, timezone, uploaded_at, producer_version, kind, state, observed_by)
    VALUES (study, person, ios, '00000000-0000-4000-8000-000000000022', observed, zone_name, received,
            producer, 'display', 'on', 'notification');
    INSERT INTO public.ios_motion_activity (study_id, participant_id, random_device_id, record_id, recorded_at,
        timezone, uploaded_at, producer_version, start_date, confidence, stationary, walking, running, automotive,
        cycling, unknown)
    VALUES (study, person, ios, '00000000-0000-4000-8000-000000000023', observed + interval '5 minutes',
            zone_name, received, producer, observed, 'high', false, true, false, false, false, false);
    INSERT INTO public.ios_pedometer (study_id, participant_id, random_device_id, record_id, recorded_at,
        timezone, uploaded_at, producer_version, bin_start, bin_end, steps, distance_meters, floors_ascended,
        floors_descended, average_active_pace)
    VALUES (study, person, ios, '00000000-0000-4000-8000-000000000024', observed + interval '15 minutes',
            zone_name, received, producer, observed, observed + interval '15 minutes', 812, 601.5, 1, 0, 0.8);
    INSERT INTO public.ios_battery (study_id, participant_id, random_device_id, record_id, recorded_at,
        timezone, uploaded_at, producer_version, level, state, low_power_mode, observed_by)
    VALUES (study, person, ios, '00000000-0000-4000-8000-000000000025', observed, zone_name, received,
            producer, 0.64, 'unplugged', false, 'launch_snapshot');
    INSERT INTO public.ios_network_path_events (study_id, participant_id, random_device_id, record_id,
        recorded_at, timezone, uploaded_at, producer_version, status, interfaces, is_expensive, is_constrained)
    VALUES (study, person, ios, '00000000-0000-4000-8000-000000000026', observed, zone_name, received,
            producer, 'satisfied', '{wifi,cellular}', true, false);
    INSERT INTO public.ios_sound_classification (study_id, participant_id, random_device_id, record_id,
        recorded_at, timezone, uploaded_at, producer_version, window_start, window_seconds, labels)
    VALUES (study, person, ios, '00000000-0000-4000-8000-000000000027', observed + interval '3 seconds',
            zone_name, received, producer, observed, 3, '[{"identifier":"speech","confidence":0.91}]');
    INSERT INTO public.ios_user_identification (study_id, participant_id, random_device_id, record_id,
        recorded_at, timezone, uploaded_at, producer_version, prompted_at, answered_at, answer, prompt_trigger,
        threshold_minutes)
    VALUES (study, person, ios, '00000000-0000-4000-8000-000000000028', observed + interval '20 seconds',
            zone_name, received, producer, observed, observed + interval '20 seconds', 'participant',
            'device_activity_threshold', 30);

    -- A later duplicate-only ping and a restored summary cannot be inferred from unique observations.
    INSERT INTO public.participant_stats (study_id, participant_id, android_first_date, android_last_date,
        android_unique_dates, android_last_ping, ios_first_date, ios_last_date, ios_unique_dates, ios_last_ping)
    VALUES (study, person, observed, observed, '{2026-01-01}', received + interval '2 hours',
            observed, received, '{2026-01-01}', received + interval '1 hour');
    INSERT INTO public.time_use_diary_submissions (study_id, participant_id, submission_id, submission_date, submission)
    VALUES (study, person, '00000000-0000-4000-8000-000000000031', received,
            '[{"code":"activityDate","question":"day","response":["2025-12-31"]},
              {"code":"dayStartTime","question":"start","response":["08:00"]},
              {"code":"dayEndTime","question":"end","response":["22:00"]},
              {"code":"wakeUpTimeAfterActivityDay","question":"wake","response":["07:00"]},
              {"code":"primaryActivity","question":"activity","response":["Home"],
               "startDateTime":"2025-12-31T14:00:00Z","endDateTime":"2025-12-31T15:00:00Z"}]');
    INSERT INTO public.time_use_diary_summarized (study_id, participant_id, submission_id, submission_date, summary_data)
    VALUES (study, person, '00000000-0000-4000-8000-000000000031', received,
            '[{"variable":"primary_media_mins","value":45},{"variable":"familyId","value":"007"}]');

    IF (SELECT count(*) FROM public.chronicle_usage_events WHERE study_id = study::text
        AND participant_id = person AND client_event_id IS NULL) <> 2 THEN
        RAISE EXCEPTION 'Expected two independent NULL-ID receipts';
    END IF;
END $$;
