-- Restricted counts of current relational bindings. Only codec replay can check the burst payload.
-- Neither matching counts nor the supplied evidence prove provenance or authorize cutover.
CREATE VIEW chronicle_v17.unresolved WITH (security_invoker = true) AS
WITH complete_captures AS (
    SELECT count(*) AS samples
    FROM chronicle_v17.android_sensor_data v
    JOIN public.v17_sensor_evidence p ON p.source_row_id = v.legacy_row_id
    JOIN public.historical_sensor_samples h USING (source_row_id, stream_id, original_position, sample_id)
    JOIN public.android_sensor_bursts t USING (stream_id, capture_seq, study_key, burst_start, received_at,
                                               upload_id, build_id)
    JOIN public.streams s ON s.stream_id = h.stream_id AND s.study_key = h.study_key
    JOIN public.sources src ON src.source_id = s.source_id AND src.is_sensor
    JOIN public.devices d ON d.device_id = s.device_id
    JOIN public.uploads u ON u.upload_id = p.upload_id AND u.device_id = d.device_id
    JOIN public.builds b ON b.build_id = p.build_id
    JOIN public.time_zones z ON z.zone_id = t.zone_id
    WHERE (s.study_id, s.participant_id, d.random_device_id) = (v.study_id, v.participant_id, v.random_device_id)
      AND d.device_type = 'Android' AND b.platform = 'android' AND z.name = v.timezone
      AND src.name = 'android_sensor_' || lower(regexp_replace(v.sensor_type COLLATE "C", '([A-Z])', '_\1', 'g'))
      AND u.family = 1 AND u.records_stored > 0 AND u.received_at = v.uploaded_at AND t.received_at = u.received_at
      AND NOT EXISTS (SELECT FROM public.participant_purge_cutoffs c WHERE c.study_id = s.study_id
          AND c.participant_block_token = public.chronicle_participant_block_token(s.study_id, s.participant_id)
          AND v.sample_timestamp < c.cutoff_at)
      AND sha256(record_send(v)) = p.source_sha256 AND sha256(record_send(u)) = p.receipt_sha256
      AND sha256(record_send(b)) = p.build_sha256
      AND t.capture_seq = -p.first_row_id AND t.quality_flags IN (0, 2) AND t.reading_count = p.sample_count
      AND (t.reading_count > 1 OR t.quality_flags = 2)
      AND t.value_count = CASE WHEN jsonb_typeof(v."values") = 'array' THEN jsonb_array_length(v."values") END
    GROUP BY t.stream_id, t.capture_seq, t.study_key, t.burst_start, t.received_at, t.burst_end, t.reading_count
    -- One missing position invalidates the original capture as a whole.
    HAVING count(*) = t.reading_count AND min(v.sample_timestamp) = t.burst_start
       AND max(v.sample_timestamp) = t.burst_end
), usage_bindings AS (
    SELECT count(*) AS events
    FROM chronicle_v17.chronicle_usage_events v
    JOIN public.v17_usage_evidence p USING (legacy_row_id)
    JOIN public.v17_usage_identity m USING (legacy_row_id, stream_id, record_id)
    JOIN public.v17_usage_export x USING (legacy_row_id)
    JOIN public.android_usage_events t ON t.stream_id = p.stream_id AND t.record_id = p.record_id
    JOIN public.streams s ON s.stream_id = t.stream_id
    JOIN public.sources src ON src.source_id = s.source_id AND src.name = 'android_usage_events'
    JOIN public.devices d ON d.device_id = s.device_id AND d.random_device_id = v.random_device_id
    JOIN public.uploads u ON u.upload_id = p.upload_id AND u.device_id = d.device_id
    JOIN public.builds b ON b.build_id = t.build_id
    WHERE to_jsonb(v) = to_jsonb(x) AND d.device_type = 'Android' AND b.platform = 'android'
      AND (b.platform, b.distribution, b.version, b.build_number) =
          (p.platform, p.distribution, p.version, p.build_number)
      AND t.upload_id = u.upload_id AND u.records_stored > 0
      AND NOT EXISTS (SELECT FROM public.participant_purge_cutoffs c WHERE c.study_id = s.study_id
          AND c.participant_block_token = public.chronicle_participant_block_token(s.study_id, s.participant_id)
          AND v.event_timestamp < c.cutoff_at)
      AND sha256(record_send(v)) = p.source_sha256 AND sha256(record_send(u)) = p.receipt_sha256
      AND sha256(record_send(p)) = m.evidence_sha256
      AND (t.recorded_at, t.offset_seconds, t.recorded_offset_seconds, t.occurred_ns, t.recorded_ns, t.zone_provenance)
        = (p.recorded_at, p.offset_seconds, p.recorded_offset_seconds, p.occurred_ns, p.recorded_ns, p.zone_provenance)
), record_bindings AS (
    SELECT source, count(DISTINCT legacy_row_id) AS mapped_rows
    FROM chronicle_v17.mapped_records GROUP BY source
), totals(source, total_rows) AS (
    SELECT 'android_sensor_data', count(*) FROM chronicle_v17.android_sensor_data
    UNION ALL
    SELECT 'battery_telemetry', count(*) FROM chronicle_v17.battery_telemetry
    UNION ALL
    SELECT 'ios_screen_time_usage', count(*) FROM chronicle_v17.ios_screen_time_usage
    UNION ALL
    SELECT 'interaction_events', count(*) FROM chronicle_v17.interaction_events
    UNION ALL
    SELECT 'app_audio_activity', count(*) FROM chronicle_v17.app_audio_activity
    UNION ALL
    SELECT 'app_audio_content', count(*) FROM chronicle_v17.app_audio_content
    UNION ALL
    SELECT 'notification_activity', count(*) FROM chronicle_v17.notification_activity
    UNION ALL
    SELECT 'sleep_events', count(*) FROM chronicle_v17.sleep_events
    UNION ALL
    SELECT 'activity_recognition_events', count(*) FROM chronicle_v17.activity_recognition_events
    UNION ALL
    SELECT 'health_metrics', count(*) FROM chronicle_v17.health_metrics
    UNION ALL
    SELECT 'connectivity_state_events', count(*) FROM chronicle_v17.connectivity_state_events
    UNION ALL
    SELECT 'app_network_usage', count(*) FROM chronicle_v17.app_network_usage
    UNION ALL
    SELECT 'device_settings', count(*) FROM chronicle_v17.device_settings
    UNION ALL
    SELECT 'chronicle_usage_events', count(*) FROM chronicle_v17.chronicle_usage_events
    UNION ALL
    SELECT 'upload_diagnostics', count(*) FROM chronicle_v17.upload_diagnostics
    UNION ALL
    SELECT 'ios_screen_state_events', count(*) FROM chronicle_v17.ios_screen_state_events
    UNION ALL
    SELECT 'ios_motion_activity', count(*) FROM chronicle_v17.ios_motion_activity
    UNION ALL
    SELECT 'ios_pedometer', count(*) FROM chronicle_v17.ios_pedometer
    UNION ALL
    SELECT 'ios_battery', count(*) FROM chronicle_v17.ios_battery
    UNION ALL
    SELECT 'ios_network_path_events', count(*) FROM chronicle_v17.ios_network_path_events
    UNION ALL
    SELECT 'ios_sound_classification', count(*) FROM chronicle_v17.ios_sound_classification
    UNION ALL
    SELECT 'ios_user_identification', count(*) FROM chronicle_v17.ios_user_identification
)
SELECT source, total_rows, total_rows - CASE source
    WHEN 'android_sensor_data' THEN (SELECT coalesce(sum(samples), 0)::bigint FROM complete_captures)
    WHEN 'chronicle_usage_events' THEN (SELECT events FROM usage_bindings)
    WHEN 'ios_screen_time_usage' THEN (SELECT count(DISTINCT legacy_row_id) FROM chronicle_v17.mapped_screen_time)
    WHEN 'upload_diagnostics' THEN (SELECT count(DISTINCT legacy_row_id) FROM chronicle_v17.mapped_diagnostics)
    ELSE coalesce(mapped_rows, 0) END AS unmapped_rows
FROM totals LEFT JOIN record_bindings USING (source);
REVOKE ALL ON chronicle_v17.unresolved FROM PUBLIC, chronicle, chronicle_admin, chronicle_app, chronicle_maintenance;
