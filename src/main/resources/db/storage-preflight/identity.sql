-- Run with psql -X -v ON_ERROR_STOP=1 -f identity.sql on PostgreSQL 18+.
-- Aggregate evidence only. Every row still needs a durable original mapping and replay proof.
BEGIN READ ONLY;
SET LOCAL search_path = pg_catalog;
SET LOCAL row_security = off;
DO $$
BEGIN
    IF NOT current_setting('transaction_read_only')::boolean OR NOT EXISTS (
        SELECT FROM pg_roles WHERE rolname = current_user AND (rolsuper OR rolbypassrls)
    ) THEN
        RAISE EXCEPTION 'Identity profile requires a read-only transaction with full visibility';
    END IF;
END
$$;

WITH sources(source, preserved_columns) AS (
    VALUES
        ('android_sensor_data', ARRAY['sample_id']),
        ('battery_telemetry', ARRAY['sample_id', 'random_device_id', 'device_type', 'producer_version']),
        ('ios_screen_time_usage', ARRAY['random_device_id', 'record_id']),
        ('interaction_events', ARRAY['event_id']),
        ('app_audio_activity', ARRAY['event_id']),
        ('app_audio_content', ARRAY['event_id']),
        ('notification_activity', ARRAY['event_id']),
        ('sleep_events', ARRAY['event_id']),
        ('activity_recognition_events', ARRAY['event_id']),
        ('health_metrics', ARRAY['event_id']),
        ('connectivity_state_events', ARRAY['event_id']),
        ('app_network_usage', ARRAY['event_id']),
        ('device_settings', ARRAY['event_id']),
        ('chronicle_usage_events', ARRAY['client_event_id', 'random_device_id']),
        ('upload_diagnostics', ARRAY['event_id']),
        ('ios_screen_state_events', ARRAY['record_id', 'producer_version']),
        ('ios_motion_activity', ARRAY['record_id', 'producer_version']),
        ('ios_pedometer', ARRAY['record_id', 'producer_version']),
        ('ios_battery', ARRAY['record_id', 'producer_version']),
        ('ios_network_path_events', ARRAY['record_id', 'producer_version']),
        ('ios_sound_classification', ARRAY['record_id', 'producer_version']),
        ('ios_user_identification', ARRAY['record_id', 'producer_version'])
), observations(source, study, participant, device, platform, producer, original_id, basis_ms) AS (
    -- Sensor bursts have no record UUID. V11 left device-less histories of mixed origin.
    -- A device match checks scope only. Never fill absent capture metadata from enrollment.
    SELECT 'android_sensor_data', study_id::text, participant_id, random_device_id, 'Android', NULL,
           sample_id::text, NULL::numeric
    FROM public.android_sensor_data
    UNION ALL
    SELECT 'battery_telemetry', study_id::text, participant_id, random_device_id, device_type, producer_version,
           sample_id::text, floor(extract(epoch FROM sample_timestamp) * 1000)
    FROM public.battery_telemetry
    UNION ALL
    SELECT 'ios_screen_time_usage', study_id::text, participant_id, random_device_id, 'Ios', NULL,
           record_id::text, floor(extract(epoch FROM captured_at) * 1000)
    FROM public.ios_screen_time_usage
    UNION ALL
    SELECT 'interaction_events', study_id::text, participant_id, NULL, NULL, NULL,
           event_id::text, floor(extract(epoch FROM sample_timestamp) * 1000)
    FROM public.interaction_events
    UNION ALL
    SELECT 'app_audio_activity', study_id::text, participant_id, NULL, NULL, NULL,
           event_id::text, floor(extract(epoch FROM sample_timestamp) * 1000)
    FROM public.app_audio_activity
    UNION ALL
    SELECT 'app_audio_content', study_id::text, participant_id, NULL, NULL, NULL,
           event_id::text, floor(extract(epoch FROM sample_timestamp) * 1000)
    FROM public.app_audio_content
    UNION ALL
    SELECT 'notification_activity', study_id::text, participant_id, NULL, NULL, NULL,
           event_id::text, floor(extract(epoch FROM sample_timestamp) * 1000)
    FROM public.notification_activity
    UNION ALL
    SELECT 'sleep_events', study_id::text, participant_id, NULL, NULL, NULL,
           event_id::text, floor(extract(epoch FROM sample_timestamp) * 1000)
    FROM public.sleep_events
    UNION ALL
    SELECT 'activity_recognition_events', study_id::text, participant_id, NULL, NULL, NULL,
           event_id::text, floor(extract(epoch FROM sample_timestamp) * 1000)
    FROM public.activity_recognition_events
    UNION ALL
    SELECT 'health_metrics', study_id::text, participant_id, NULL, NULL, NULL,
           event_id::text, start_millis
    FROM public.health_metrics
    UNION ALL
    SELECT 'connectivity_state_events', study_id::text, participant_id, NULL, NULL, NULL,
           event_id::text, floor(extract(epoch FROM sample_timestamp) * 1000)
    FROM public.connectivity_state_events
    UNION ALL
    SELECT 'app_network_usage', study_id::text, participant_id, NULL, NULL, NULL,
           event_id::text, bucket_start_millis
    FROM public.app_network_usage
    UNION ALL
    SELECT 'device_settings', study_id::text, participant_id, NULL, NULL, NULL,
           event_id::text, floor(extract(epoch FROM sample_timestamp) * 1000)
    FROM public.device_settings
    UNION ALL
    SELECT 'chronicle_usage_events', study_id::text, participant_id, random_device_id, NULL, NULL,
           client_event_id::text, floor(extract(epoch FROM event_timestamp) * 1000)
    FROM public.chronicle_usage_events
    UNION ALL
    SELECT 'upload_diagnostics', study_id::text, participant_id, random_device_id, NULL, NULL,
           event_id::text, floor(extract(epoch FROM first_occurred_at) * 1000)
    FROM public.upload_diagnostics
    UNION ALL
    SELECT 'ios_screen_state_events', study_id::text, participant_id, random_device_id, 'Ios', producer_version,
           record_id::text, floor(extract(epoch FROM recorded_at) * 1000)
    FROM public.ios_screen_state_events
    UNION ALL
    SELECT 'ios_motion_activity', study_id::text, participant_id, random_device_id, 'Ios', producer_version,
           record_id::text, floor(extract(epoch FROM recorded_at) * 1000)
    FROM public.ios_motion_activity
    UNION ALL
    SELECT 'ios_pedometer', study_id::text, participant_id, random_device_id, 'Ios', producer_version,
           record_id::text, floor(extract(epoch FROM recorded_at) * 1000)
    FROM public.ios_pedometer
    UNION ALL
    SELECT 'ios_battery', study_id::text, participant_id, random_device_id, 'Ios', producer_version,
           record_id::text, floor(extract(epoch FROM recorded_at) * 1000)
    FROM public.ios_battery
    UNION ALL
    SELECT 'ios_network_path_events', study_id::text, participant_id, random_device_id, 'Ios', producer_version,
           record_id::text, floor(extract(epoch FROM recorded_at) * 1000)
    FROM public.ios_network_path_events
    UNION ALL
    SELECT 'ios_sound_classification', study_id::text, participant_id, random_device_id, 'Ios', producer_version,
           record_id::text, floor(extract(epoch FROM recorded_at) * 1000)
    FROM public.ios_sound_classification
    UNION ALL
    SELECT 'ios_user_identification', study_id::text, participant_id, random_device_id, 'Ios', producer_version,
           record_id::text, floor(extract(epoch FROM recorded_at) * 1000)
    FROM public.ios_user_identification
), parsed AS (
    SELECT o.*, d.random_device_id AS matched_device, d.device_type AS registered_type,
           CASE WHEN pg_input_is_valid(original_id, 'uuid') THEN original_id::uuid END AS parsed_id
    FROM observations o
    LEFT JOIN public.devices d ON d.study_id::text = o.study AND d.participant_id = o.participant
                               AND d.random_device_id = o.device
), classified AS (
    SELECT *, uuid_extract_version(parsed_id) AS version
    FROM parsed
)
SELECT s.source, s.preserved_columns,
       count(o.source) AS unresolved_rows,
       count(o.source) FILTER (WHERE original_id IS NULL) AS null_id,
       count(o.source) FILTER (WHERE original_id IS NOT NULL AND parsed_id IS NULL) AS non_uuid_text,
       count(o.source) FILTER (WHERE original_id <> parsed_id::text) AS noncanonical_uuid_text,
       count(o.source) FILTER (WHERE version = 4) AS uuid_v4,
       count(o.source) FILTER (WHERE parsed_id IS NOT NULL AND (version IS NULL OR version NOT IN (4, 7))) AS other_uuid,
       count(o.source) FILTER (WHERE version = 7) AS uuid_v7,
       count(o.source) FILTER (WHERE version = 7 AND basis_ms IS NULL) AS v7_unchecked,
       count(o.source) FILTER (WHERE version = 7 AND basis_ms IS NOT NULL AND
           extract(epoch FROM uuid_extract_timestamp(parsed_id)) * 1000 <> greatest(0, basis_ms)) AS v7_wrong_time,
       count(o.source) FILTER (WHERE device IS NULL) AS missing_device,
       count(o.source) FILTER (WHERE device IS NOT NULL AND matched_device IS NULL) AS unmatched_device,
       count(o.source) FILTER (WHERE platform IS NULL OR platform NOT IN ('Android', 'Ios')) AS missing_or_unknown_platform,
       count(o.source) FILTER (WHERE o.source = 'battery_telemetry' AND platform = 'Ios') AS ios_in_android_battery,
       count(o.source) FILTER (WHERE matched_device IS NOT NULL AND platform IN ('Android', 'Ios')
                        AND registered_type IS DISTINCT FROM platform) AS device_type_conflict,
       count(o.source) FILTER (WHERE producer IS NULL OR producer !~ '[^[:space:]]') AS missing_producer_version,
       -- A producer string alone supplies no verified distribution/version/build number tuple.
       count(o.source) AS unresolved_build
FROM sources s LEFT JOIN classified o USING (source)
GROUP BY s.source, s.preserved_columns
ORDER BY s.source;
ROLLBACK;
