-- Original client rows for the offline migration rehearsal, before the V17 dump.
DO $$
DECLARE
    study constant uuid := '00000000-0000-4000-8000-000000000001';
    android constant uuid := '00000000-0000-4000-8000-000000000002';
    ios constant uuid := '00000000-0000-4000-8000-000000000003';
    observed constant timestamptz := '2026-01-01 01:00:00+00';
    received constant timestamptz := '2026-01-01 02:00:00+00';
BEGIN
    IF current_database() <> 'chronicle_migration_test' THEN
        RAISE EXCEPTION 'Expected disposable V17 fixture';
    END IF;
    -- Keep the original JSON spelling, including two spaces after the colon, across conversion.
    INSERT INTO public.audit (event_id, acl_key, id, principal_type, principal_id, audit_event_type,
        study_id, organization_id, description, data, event_timestamp)
    VALUES ('00000000-0000-4000-8000-000000000029', 'ab', '00000000-0000-4000-8000-000000000027',
            'USER', 'fixture', 'VIEW', study::text, '00000000-0000-4000-8000-000000000028',
            'Audit replay', '{"revision":  1}', observed);
    INSERT INTO public.battery_telemetry (study_id, participant_id, sample_id, sample_timestamp, timezone,
        uploaded_at, level_percent, charging_state, plug_type, health, temperature_deci_c, voltage_millivolts,
        random_device_id, device_type, producer_version)
    VALUES (study, 'fixture', '00000000-0000-4000-8000-000000000014', observed, 'Asia/Kathmandu',
            received, 73, 'CHARGING', 'AC', 'GOOD', 251, 4123, android, 'Android', '2026.01.01 (17)');
    INSERT INTO public.chronicle_usage_events (study_id, participant_id, random_device_id, event_timestamp,
        timezone, username, app_package_name, application_label, interaction_type, event_type,
        uploaded_at, client_event_id, usage_identity_version, uncertain_reread)
    VALUES (study, 'fixture', android, observed, 'Etc/UTC', 'guest', 'org.example', 'Example', 'Activity Paused',
            2, received, '00000000-0000-4000-8000-000000000015', 2, true);
    INSERT INTO public.upload_diagnostics (study_id, participant_id, random_device_id, event_id, diagnostic_day,
        module_family, issue_code, occurrence_count, first_occurred_at, last_occurred_at, http_status, uploaded_at)
    VALUES (study, 'fixture', android, '00000000-0000-4000-8000-000000000016', '2026-01-01',
            'SENSOR', 'HTTP_SERVER_ERROR', 3, observed, observed, 503, received);
    INSERT INTO public.ios_screen_time_usage (study_id, participant_id, random_device_id, record_id, row_kind,
        captured_at, observation_start, observation_end, timezone, uploaded_at, app_name, bundle_identifier,
        category_name, device_model, duration_seconds, pickup_count, notification_count)
    VALUES (study, 'fixture', ios, '00000000-0000-4000-8000-000000000021', 'application', received, observed,
            received, 'Etc/UTC', received, '  Exact.Ö  ', 'org.example.ios', NULL, 'FixturePhone', 137, 4, 2),
           (study, 'fixture', ios, '00000000-0000-4000-8000-000000000030', 'deviceHour', received, observed,
            received, 'Etc/UTC', received, NULL, NULL, NULL, 'FixturePhone', 137, 4, 2);
    -- The JDBC timestamp rounded the client's .123456500 up to .123457.
    INSERT INTO public.ios_battery (study_id, participant_id, random_device_id, record_id, recorded_at,
        timezone, uploaded_at, producer_version, level, state, low_power_mode, observed_by)
    VALUES (study, 'fixture', ios, '00000000-0000-4000-8000-000000000025', observed + interval '123457 microseconds',
            'Asia/Kathmandu', received, '2026.01.01 (17)', 0.64, 'unplugged', false, 'launch_snapshot');
END $$;
