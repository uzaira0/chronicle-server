-- A converted installation fills in these aliases from its restricted identity tables.
-- Neither fresh nor converted readers require access to archived observations.
CREATE VIEW public.export_historical_ids WITH (security_invoker = true) AS
SELECT NULL::bigint AS stream_id, NULL::uuid AS record_id, NULL::text AS client_id,
       NULL::text AS producer_version, false AS had_first_pickup,
       false AS had_longest_activity, false AS had_screen_time_update WHERE false;
GRANT SELECT ON public.export_historical_ids TO chronicle_app;

-- Unknown codes must abort a download rather than silently becoming a missing value.
CREATE FUNCTION public.export_label(list_name text, value smallint) RETURNS text
LANGUAGE plpgsql STABLE STRICT SECURITY INVOKER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
    label text;
BEGIN
    SELECT name INTO STRICT label FROM public.code_values WHERE code_list = list_name AND code = value;
    RETURN label;
END $$;
REVOKE ALL ON FUNCTION public.export_label(text, smallint) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.export_label(text, smallint) TO chronicle_app;

CREATE VIEW public.export_chronicle_usage_events WITH (security_invoker = true) AS
SELECT s.study_id::varchar(36) AS study_id, s.participant_id, t.app_package_name, t.service_class,
       t.standby_bucket, t.interaction_type, t.event_type, t.occurred_at AS event_timestamp, t.timezone,
       t.application_label, u.received_at AS uploaded_at, d.random_device_id,
       CASE WHEN h.record_id IS NOT NULL THEN h.client_id ELSE coalesce(c.client_id, t.record_id::text) END AS client_event_id,
       t.is_uncertain_reread AS uncertain_reread,
       public.export_label('UsageZoneProvenance', t.zone_provenance) AS timezone_provenance
FROM public.android_usage_events t
JOIN public.streams s USING (stream_id)
JOIN public.devices d USING (study_id, participant_id, device_id)
JOIN public.uploads u USING (device_id, upload_id)
LEFT JOIN public.export_historical_ids h USING (stream_id, record_id)
LEFT JOIN public.client_record_ids c USING (stream_id, record_id);
GRANT SELECT ON public.export_chronicle_usage_events TO chronicle_app;

CREATE VIEW public.export_upload_diagnostics WITH (security_invoker = true) AS
SELECT s.study_id, s.participant_id, d.random_device_id, coalesce(h.client_id, c.client_id, t.record_id::text) AS event_id,
       t.diagnostic_day, public.export_label('V17DiagnosticModule', t.module_family) AS module_family,
       public.export_label('V17DiagnosticIssue', t.issue_code) AS issue_code, t.occurrence_count,
       t.first_occurred_at, t.last_occurred_at, t.http_status::integer AS http_status, t.error_type,
       u.received_at AS uploaded_at, public.export_label('V17DiagnosticHold', t.capture_hold_reason) AS capture_hold_reason,
       t.exit_reason, t.version_before AS app_version_before, t.version_after AS app_version_after,
       t.read_window_start_at AS read_window_start, t.read_window_end_at AS read_window_end, t.rows_returned,
       t.standby_bucket, t.is_background_restricted AS background_restricted, t.prompt_id,
       public.export_label('upload_diagnostics.prompt_outcome', t.prompt_outcome) AS prompt_outcome
FROM public.upload_diagnostics t
JOIN public.streams s USING (stream_id)
JOIN public.sources src USING (source_id)
JOIN public.devices d USING (study_id, participant_id, device_id)
JOIN public.uploads u USING (device_id, upload_id)
LEFT JOIN public.export_historical_ids h USING (stream_id, record_id)
LEFT JOIN public.client_record_ids c USING (stream_id, record_id)
WHERE src.name = 'android_upload_diagnostics';
GRANT SELECT ON public.export_upload_diagnostics TO chronicle_app;

-- iPhone Chronicle Diagnostics share the table and have their own download.
CREATE VIEW public.export_ios_upload_diagnostics WITH (security_invoker = true) AS
SELECT s.study_id, s.participant_id, d.random_device_id, coalesce(c.client_id, t.record_id::text) AS event_id,
       t.diagnostic_day, public.export_label('V17DiagnosticModule', t.module_family) AS module_family,
       public.export_label('V17DiagnosticIssue', t.issue_code) AS issue_code, t.occurrence_count,
       t.first_occurred_at, t.last_occurred_at, t.http_status::integer AS http_status, t.exit_reason,
       public.export_label('upload_diagnostics.read_outcome', t.read_outcome) AS read_outcome,
       public.export_label('upload_diagnostics.read_trigger', t.read_trigger) AS read_trigger, t.hours_read,
       t.is_enabled AS enabled, t.version_before, t.version_after, t.clock_shift_seconds, t.time_zone_before,
       t.time_zone_after, u.received_at AS uploaded_at
FROM public.upload_diagnostics t
JOIN public.streams s USING (stream_id)
JOIN public.sources src USING (source_id)
JOIN public.devices d USING (study_id, participant_id, device_id)
JOIN public.uploads u USING (device_id, upload_id)
LEFT JOIN public.client_record_ids c USING (stream_id, record_id)
WHERE src.name = 'ios_chronicle_diagnostics';
GRANT SELECT ON public.export_ios_upload_diagnostics TO chronicle_app;

CREATE VIEW public.export_ios_screen_time_usage WITH (security_invoker = true) AS
SELECT s.study_id, s.participant_id, d.random_device_id, coalesce(h.client_id, c.client_id, t.record_id::text)::uuid AS record_id,
       k.name AS row_kind,
       -- Restore JDBC rounding for V17 columns only. Native storage always keeps the floor and residual.
       t.recorded_at + CASE WHEN h.record_id IS NOT NULL AND t.recorded_ns >= 500
           THEN interval '1 microsecond' ELSE interval '0' END AS captured_at,
       t.observation_start_at + CASE WHEN h.record_id IS NOT NULL AND t.observation_start_ns >= 500
           THEN interval '1 microsecond' ELSE interval '0' END AS observation_start,
       t.observation_end_at + CASE WHEN h.record_id IS NOT NULL AND t.observation_end_ns >= 500
           THEN interval '1 microsecond' ELSE interval '0' END AS observation_end, z.name AS timezone,
       i.app_name, i.bundle_identifier, i.web_domain, i.category_name, t.duration_seconds,
       t.notification_count, t.pickup_count,
       t.first_pickup_at + CASE WHEN h.had_first_pickup AND t.first_pickup_ns >= 500
           THEN interval '1 microsecond' ELSE interval '0' END AS first_pickup_at,
       t.longest_activity_start_at + CASE WHEN h.had_longest_activity AND t.longest_activity_start_ns >= 500
           THEN interval '1 microsecond' ELSE interval '0' END AS longest_activity_start,
       t.longest_activity_end_at + CASE WHEN h.had_longest_activity AND t.longest_activity_end_ns >= 500
           THEN interval '1 microsecond' ELSE interval '0' END AS longest_activity_end,
       t.pickups_without_app_count,
       t.screen_time_updated_at + CASE WHEN h.had_screen_time_update AND t.screen_time_updated_ns >= 500
           THEN interval '1 microsecond' ELSE interval '0' END AS screen_time_updated_at,
       t.device_model, u.received_at AS uploaded_at,
       t.capture_order, t.capture_sequence_generation, t.capture_sequence,
       -- Window membership and revision order use these exact clocks for both origins.
       t.recorded_at, t.recorded_ns, t.observation_start_at, t.observation_start_ns,
       t.observation_end_at, t.observation_end_ns,
       -- DeviceActivity reports the zone at readout, even for a window that spans a zone change.
       CASE WHEN h.record_id IS NULL THEN 'reported_at_read' ELSE 'unknown' END AS timezone_provenance
FROM public.ios_screen_time_captures t
JOIN public.streams s USING (stream_id)
JOIN public.devices d USING (study_id, participant_id, device_id)
JOIN public.uploads u USING (device_id, upload_id)
LEFT JOIN public.export_historical_ids h USING (stream_id, record_id)
LEFT JOIN public.client_record_ids c USING (stream_id, record_id)
JOIN public.time_zones z USING (zone_id)
JOIN public.screen_time_items i USING (stream_id, screen_time_item_id)
JOIN (VALUES (1, 'application'), (2, 'webDomain'), (3, 'deviceHour'), (4, 'categoryHour')) k(code, name)
  ON k.code = i.row_kind;
GRANT SELECT ON public.export_ios_screen_time_usage TO chronicle_app;

CREATE VIEW public.export_battery_telemetry WITH (security_invoker = true) AS
SELECT s.study_id, s.participant_id,
       CASE WHEN h.record_id IS NOT NULL THEN h.client_id ELSE coalesce(c.client_id, t.record_id::text) END AS sample_id,
       t.recorded_at AS sample_timestamp, z.name AS timezone,
       public.export_label('battery_telemetry.trigger', t.trigger) AS trigger,
       (100::bigint * t.battery_level / t.battery_scale)::integer AS level_percent,
       public.export_label('battery_telemetry.charging_state', t.charging_state) AS charging_state,
       public.export_label('battery_telemetry.plug_type', t.plug_type) AS plug_type,
       public.export_label('battery_telemetry.health', t.health) AS health, t.temperature_deci_c,
       t.voltage_millivolts, u.received_at AS uploaded_at, t.is_low_power_mode AS low_power_mode,
       d.random_device_id, d.device_type,
       CASE WHEN h.record_id IS NOT NULL THEN h.producer_version ELSE nullif(b.version, '') END AS producer_version
FROM public.android_battery_readings t
JOIN public.streams s USING (stream_id)
JOIN public.devices d USING (study_id, participant_id, device_id)
JOIN public.uploads u USING (device_id, upload_id)
LEFT JOIN public.export_historical_ids h USING (stream_id, record_id)
LEFT JOIN public.client_record_ids c USING (stream_id, record_id)
JOIN public.time_zones z USING (zone_id)
JOIN public.builds b USING (build_id);
GRANT SELECT ON public.export_battery_telemetry TO chronicle_app;

CREATE VIEW public.export_interaction_events WITH (security_invoker = true) AS
SELECT s.study_id, s.participant_id,
       CASE WHEN h.record_id IS NOT NULL THEN h.client_id ELSE coalesce(c.client_id, t.record_id::text) END AS event_id,
       t.recorded_at AS sample_timestamp, z.name AS timezone,
       public.export_label('interaction_events.event_type', t.event_type) AS event_type, t.grid_rows,
       t.grid_cols, t.grid_row, t.grid_col, t.element_role, t.foreground_package,
       public.export_label('interaction_events.position_source', t.position_source) AS position_source,
       t.node_bounds_left_pixels AS node_bounds_left, t.node_bounds_top_pixels AS node_bounds_top,
       t.node_bounds_right_pixels AS node_bounds_right, t.node_bounds_bottom_pixels AS node_bounds_bottom,
       t.display_id, t.raw_x_pixels AS raw_x, t.raw_y_pixels AS raw_y,
       t.screen_width_pixels AS screen_width, t.screen_height_pixels AS screen_height, t.normalized_x,
       t.normalized_y, t.scroll_delta_x_pixels AS scroll_delta_x,
       t.scroll_delta_y_pixels AS scroll_delta_y, t.event_uptime_millis AS event_time_millis,
       t.episode_id, t.dwell_since_previous_millis AS dwell_millis_since_prev, t.orientation,
       t.screen_density_dpi, t.scroll_velocity_x_pixels_per_second AS scroll_velocity_x,
       t.scroll_velocity_y_pixels_per_second AS scroll_velocity_y,
       t.is_scroll_reversed AS scroll_reversed, u.received_at AS uploaded_at
FROM public.android_interaction_events t
JOIN public.streams s USING (stream_id)
JOIN public.devices d USING (study_id, participant_id, device_id)
JOIN public.uploads u USING (device_id, upload_id)
LEFT JOIN public.export_historical_ids h USING (stream_id, record_id)
LEFT JOIN public.client_record_ids c USING (stream_id, record_id)
JOIN public.time_zones z USING (zone_id);
GRANT SELECT ON public.export_interaction_events TO chronicle_app;

CREATE VIEW public.export_app_audio_activity WITH (security_invoker = true) AS
SELECT s.study_id, s.participant_id,
       CASE WHEN h.record_id IS NOT NULL THEN h.client_id ELSE coalesce(c.client_id, t.record_id::text) END AS event_id,
       t.recorded_at AS sample_timestamp, z.name AS timezone,
       public.export_label('app_audio_activity.event_type', t.event_type) AS event_type,
       t.is_audio_active AS audio_active, t.audio_package,
       public.export_label('app_audio_activity.content_type', t.content_type) AS content_type,
       public.export_label('app_audio_activity.playback_state', t.playback_state) AS playback_state,
       t.output_route, t.is_route_connected AS route_connected, t.media_volume,
       t.media_volume_max AS max_media_volume,
       public.export_label('app_audio_activity.ringer_mode', t.ringer_mode) AS ringer_mode,
       t.is_dnd_active AS dnd_active, t.is_call_active AS call_active, u.received_at AS uploaded_at
FROM public.android_audio_events t
JOIN public.streams s USING (stream_id)
JOIN public.devices d USING (study_id, participant_id, device_id)
JOIN public.uploads u USING (device_id, upload_id)
LEFT JOIN public.export_historical_ids h USING (stream_id, record_id)
LEFT JOIN public.client_record_ids c USING (stream_id, record_id)
JOIN public.time_zones z USING (zone_id);
GRANT SELECT ON public.export_app_audio_activity TO chronicle_app;

CREATE VIEW public.export_app_audio_content WITH (security_invoker = true) AS
SELECT s.study_id, s.participant_id,
       CASE WHEN h.record_id IS NOT NULL THEN h.client_id ELSE coalesce(c.client_id, t.record_id::text) END AS event_id,
       t.recorded_at AS sample_timestamp, z.name AS timezone, t.audio_package, t.title, t.artist, t.album,
       t.duration_millis, t.position_millis, u.received_at AS uploaded_at
FROM public.android_audio_content_events t
JOIN public.streams s USING (stream_id)
JOIN public.devices d USING (study_id, participant_id, device_id)
JOIN public.uploads u USING (device_id, upload_id)
LEFT JOIN public.export_historical_ids h USING (stream_id, record_id)
LEFT JOIN public.client_record_ids c USING (stream_id, record_id)
JOIN public.time_zones z USING (zone_id);
GRANT SELECT ON public.export_app_audio_content TO chronicle_app;

CREATE VIEW public.export_notification_activity WITH (security_invoker = true) AS
SELECT s.study_id, s.participant_id,
       CASE WHEN h.record_id IS NOT NULL THEN h.client_id ELSE coalesce(c.client_id, t.record_id::text) END AS event_id,
       t.recorded_at AS sample_timestamp, z.name AS timezone,
       public.export_label('notification_activity.event_type', t.event_type) AS event_type,
       t.package_name, t.category, t.is_ongoing AS ongoing, t.importance, u.received_at AS uploaded_at
FROM public.android_notification_events t
JOIN public.streams s USING (stream_id)
JOIN public.devices d USING (study_id, participant_id, device_id)
JOIN public.uploads u USING (device_id, upload_id)
LEFT JOIN public.export_historical_ids h USING (stream_id, record_id)
LEFT JOIN public.client_record_ids c USING (stream_id, record_id)
JOIN public.time_zones z USING (zone_id);
GRANT SELECT ON public.export_notification_activity TO chronicle_app;

CREATE VIEW public.export_sleep_events WITH (security_invoker = true) AS
SELECT s.study_id, s.participant_id,
       CASE WHEN h.record_id IS NOT NULL THEN h.client_id ELSE coalesce(c.client_id, t.record_id::text) END AS event_id,
       t.recorded_at AS sample_timestamp, z.name AS timezone,
       public.export_label('sleep_events.event_type', t.event_type) AS event_type,
       (extract(epoch FROM t.segment_start_at) * 1000)::bigint AS segment_start_millis,
       (extract(epoch FROM t.segment_end_at) * 1000)::bigint AS segment_end_millis,
       public.export_label('sleep_events.segment_status', t.segment_status) AS segment_status,
       t.confidence_percent AS confidence, t.light_level AS light, t.motion_level AS motion,
       u.received_at AS uploaded_at
FROM public.android_sleep_events t
JOIN public.streams s USING (stream_id)
JOIN public.devices d USING (study_id, participant_id, device_id)
JOIN public.uploads u USING (device_id, upload_id)
LEFT JOIN public.export_historical_ids h USING (stream_id, record_id)
LEFT JOIN public.client_record_ids c USING (stream_id, record_id)
JOIN public.time_zones z USING (zone_id);
GRANT SELECT ON public.export_sleep_events TO chronicle_app;

CREATE VIEW public.export_activity_recognition_events WITH (security_invoker = true) AS
SELECT s.study_id, s.participant_id,
       CASE WHEN h.record_id IS NOT NULL THEN h.client_id ELSE coalesce(c.client_id, t.record_id::text) END AS event_id,
       t.recorded_at AS sample_timestamp, z.name AS timezone,
       public.export_label('activity_recognition_events.activity_type', t.activity_type) AS activity_type,
       t.confidence_percent AS confidence,
       public.export_label('activity_recognition_events.transition_type', t.transition_type) AS transition_type,
       u.received_at AS uploaded_at
FROM public.android_activity_recognition_events t
JOIN public.streams s USING (stream_id)
JOIN public.devices d USING (study_id, participant_id, device_id)
JOIN public.uploads u USING (device_id, upload_id)
LEFT JOIN public.export_historical_ids h USING (stream_id, record_id)
LEFT JOIN public.client_record_ids c USING (stream_id, record_id)
JOIN public.time_zones z USING (zone_id);
GRANT SELECT ON public.export_activity_recognition_events TO chronicle_app;

CREATE VIEW public.export_health_metrics WITH (security_invoker = true) AS
SELECT s.study_id, s.participant_id,
       CASE WHEN h.record_id IS NOT NULL THEN h.client_id ELSE coalesce(c.client_id, t.record_id::text) END AS event_id,
       t.recorded_at AS sample_timestamp, z.name AS timezone,
       public.export_label('health_metrics.metric_type', t.metric_type) AS metric_type, t.metric_value,
       t.unit, (extract(epoch FROM t.period_start_at) * 1000)::bigint AS start_millis,
       (extract(epoch FROM t.period_end_at) * 1000)::bigint AS end_millis, t.source_package,
       u.received_at AS uploaded_at
FROM public.android_health_metrics t
JOIN public.streams s USING (stream_id)
JOIN public.devices d USING (study_id, participant_id, device_id)
JOIN public.uploads u USING (device_id, upload_id)
LEFT JOIN public.export_historical_ids h USING (stream_id, record_id)
LEFT JOIN public.client_record_ids c USING (stream_id, record_id)
JOIN public.time_zones z USING (zone_id);
GRANT SELECT ON public.export_health_metrics TO chronicle_app;

CREATE VIEW public.export_connectivity_state_events WITH (security_invoker = true) AS
SELECT s.study_id, s.participant_id, d.random_device_id,
       CASE WHEN h.record_id IS NOT NULL THEN h.client_id ELSE coalesce(c.client_id, t.record_id::text) END AS event_id,
       t.recorded_at AS sample_timestamp, z.name AS timezone,
       public.export_label('connectivity_state_events.event_type', t.event_type) AS event_type,
       public.export_label('connectivity_state_events.transport', t.transport) AS transport,
       t.is_connected AS connected, t.is_metered AS metered, t.is_validated AS validated,
       t.is_airplane_mode AS airplane_mode, u.received_at AS uploaded_at
FROM public.android_connectivity_events t
JOIN public.streams s USING (stream_id)
JOIN public.devices d USING (study_id, participant_id, device_id)
JOIN public.uploads u USING (device_id, upload_id)
LEFT JOIN public.export_historical_ids h USING (stream_id, record_id)
LEFT JOIN public.client_record_ids c USING (stream_id, record_id)
JOIN public.time_zones z USING (zone_id);
GRANT SELECT ON public.export_connectivity_state_events TO chronicle_app;

CREATE VIEW public.export_app_network_usage WITH (security_invoker = true) AS
SELECT s.study_id, s.participant_id,
       CASE WHEN h.record_id IS NOT NULL THEN h.client_id ELSE coalesce(c.client_id, t.record_id::text) END AS event_id,
       t.recorded_at AS sample_timestamp, z.name AS timezone, t.package_name,
       public.export_label('app_network_usage.network_type', t.network_type) AS network_type, t.rx_bytes,
       t.tx_bytes, (extract(epoch FROM t.bucket_start_at) * 1000)::bigint AS bucket_start_millis,
       (extract(epoch FROM t.bucket_end_at) * 1000)::bigint AS bucket_end_millis,
       u.received_at AS uploaded_at
FROM public.android_network_usage_buckets t
JOIN public.streams s USING (stream_id)
JOIN public.devices d USING (study_id, participant_id, device_id)
JOIN public.uploads u USING (device_id, upload_id)
LEFT JOIN public.export_historical_ids h USING (stream_id, record_id)
LEFT JOIN public.client_record_ids c USING (stream_id, record_id)
JOIN public.time_zones z USING (zone_id);
GRANT SELECT ON public.export_app_network_usage TO chronicle_app;

CREATE VIEW public.export_device_settings WITH (security_invoker = true) AS
SELECT s.study_id, s.participant_id, d.random_device_id,
       CASE WHEN h.record_id IS NOT NULL THEN h.client_id ELSE coalesce(c.client_id, t.record_id::text) END AS event_id,
       t.recorded_at AS sample_timestamp, z.name AS timezone,
       public.export_label('device_settings.trigger', t.trigger) AS trigger, t.configuration_changes,
       t.is_dark_mode AS dark_mode, t.font_scale,
       t.is_accessibility_enabled AS accessibility_enabled, t.is_dnd_active AS dnd_active,
       t.is_battery_saver AS battery_saver,
       public.export_label('device_settings.thermal_status', t.thermal_status) AS thermal_status,
       t.is_auto_rotate AS auto_rotate, t.is_location_enabled AS location_services_enabled,
       t.storage_free_bytes, t.storage_total_bytes, t.screen_brightness,
       t.is_screen_brightness_auto AS screen_brightness_auto, t.media_volume, t.media_volume_max,
       t.ring_volume, t.ring_volume_max, t.notification_volume, t.notification_volume_max, t.alarm_volume,
       t.alarm_volume_max,
       public.export_label('device_settings.ringer_mode', t.ringer_mode) AS ringer_mode,
       t.screen_timeout_millis, t.is_stay_awake_while_charging AS stay_awake_while_charging,
       t.is_auto_time AS auto_time, t.is_auto_time_zone AS auto_time_zone, t.is_screen_lock_set AS screen_lock_set,
       t.is_chronicle_battery_optimized AS chronicle_battery_optimized,
       t.is_data_saver_enabled AS data_saver_enabled, t.home_screen_app, t.screen_width_pixels,
       t.screen_height_pixels, t.screen_density_dpi, t.screen_xdpi, t.screen_ydpi,
       t.display_rotation::integer AS display_rotation, u.received_at AS uploaded_at
FROM public.android_settings_snapshots t
JOIN public.streams s USING (stream_id)
JOIN public.devices d USING (study_id, participant_id, device_id)
JOIN public.uploads u USING (device_id, upload_id)
LEFT JOIN public.export_historical_ids h USING (stream_id, record_id)
LEFT JOIN public.client_record_ids c USING (stream_id, record_id)
JOIN public.time_zones z USING (zone_id);
GRANT SELECT ON public.export_device_settings TO chronicle_app;

CREATE VIEW public.export_ios_screen_state_events WITH (security_invoker = true) AS
SELECT s.study_id, s.participant_id, d.random_device_id,
       (CASE WHEN h.record_id IS NOT NULL THEN h.client_id ELSE coalesce(c.client_id, t.record_id::text) END)::uuid AS record_id,
       t.recorded_at, z.name AS timezone,
       public.export_label('ios_screen_state_events.kind', t.kind) AS kind,
       public.export_label('ios_screen_state_events.state', t.state) AS state, t.observed_by,
       CASE WHEN h.record_id IS NOT NULL THEN h.producer_version ELSE nullif(b.version, '') END AS producer_version,
       u.received_at AS uploaded_at
FROM public.ios_screen_state_events t
JOIN public.streams s USING (stream_id)
JOIN public.devices d USING (study_id, participant_id, device_id)
JOIN public.uploads u USING (device_id, upload_id)
LEFT JOIN public.export_historical_ids h USING (stream_id, record_id)
LEFT JOIN public.client_record_ids c USING (stream_id, record_id)
JOIN public.time_zones z USING (zone_id)
JOIN public.builds b USING (build_id);
GRANT SELECT ON public.export_ios_screen_state_events TO chronicle_app;

CREATE VIEW public.export_ios_motion_activity WITH (security_invoker = true) AS
SELECT s.study_id, s.participant_id, d.random_device_id,
       (CASE WHEN h.record_id IS NOT NULL THEN h.client_id ELSE coalesce(c.client_id, t.record_id::text) END)::uuid AS record_id,
       t.recorded_at, z.name AS timezone, t.activity_start_at AS start_date,
       public.export_label('ios_motion_activity.confidence', t.confidence) AS confidence,
       t.is_stationary AS stationary, t.is_walking AS walking, t.is_running AS running,
       t.is_automotive AS automotive, t.is_cycling AS cycling, t.is_unknown AS unknown,
       CASE WHEN h.record_id IS NOT NULL THEN h.producer_version ELSE nullif(b.version, '') END AS producer_version,
       u.received_at AS uploaded_at
FROM public.ios_motion_activities t
JOIN public.streams s USING (stream_id)
JOIN public.devices d USING (study_id, participant_id, device_id)
JOIN public.uploads u USING (device_id, upload_id)
LEFT JOIN public.export_historical_ids h USING (stream_id, record_id)
LEFT JOIN public.client_record_ids c USING (stream_id, record_id)
JOIN public.time_zones z USING (zone_id)
JOIN public.builds b USING (build_id);
GRANT SELECT ON public.export_ios_motion_activity TO chronicle_app;

CREATE VIEW public.export_ios_pedometer WITH (security_invoker = true) AS
SELECT s.study_id, s.participant_id, d.random_device_id,
       (CASE WHEN h.record_id IS NOT NULL THEN h.client_id ELSE coalesce(c.client_id, t.record_id::text) END)::uuid AS record_id,
       t.recorded_at, z.name AS timezone, t.bin_start_at AS bin_start, t.bin_end_at AS bin_end, t.steps,
       t.distance_meters, t.floors_ascended, t.floors_descended,
       t.average_active_pace_seconds_per_meter AS average_active_pace,
       CASE WHEN h.record_id IS NOT NULL THEN h.producer_version ELSE nullif(b.version, '') END AS producer_version,
       u.received_at AS uploaded_at
FROM public.ios_pedometer_bins t
JOIN public.streams s USING (stream_id)
JOIN public.devices d USING (study_id, participant_id, device_id)
JOIN public.uploads u USING (device_id, upload_id)
LEFT JOIN public.export_historical_ids h USING (stream_id, record_id)
LEFT JOIN public.client_record_ids c USING (stream_id, record_id)
JOIN public.time_zones z USING (zone_id)
JOIN public.builds b USING (build_id);
GRANT SELECT ON public.export_ios_pedometer TO chronicle_app;

CREATE VIEW public.export_ios_battery WITH (security_invoker = true) AS
SELECT s.study_id, s.participant_id, d.random_device_id,
       (CASE WHEN h.record_id IS NOT NULL THEN h.client_id ELSE coalesce(c.client_id, t.record_id::text) END)::uuid AS record_id,
       t.recorded_at, z.name AS timezone, t.level,
       public.export_label('ios_battery.state', t.state) AS state, t.is_low_power_mode AS low_power_mode,
       t.observed_by,
       CASE WHEN h.record_id IS NOT NULL THEN h.producer_version ELSE nullif(b.version, '') END AS producer_version,
       u.received_at AS uploaded_at
FROM public.ios_battery_readings t
JOIN public.streams s USING (stream_id)
JOIN public.devices d USING (study_id, participant_id, device_id)
JOIN public.uploads u USING (device_id, upload_id)
LEFT JOIN public.export_historical_ids h USING (stream_id, record_id)
LEFT JOIN public.client_record_ids c USING (stream_id, record_id)
JOIN public.time_zones z USING (zone_id)
JOIN public.builds b USING (build_id);
GRANT SELECT ON public.export_ios_battery TO chronicle_app;

CREATE VIEW public.export_ios_network_path_events WITH (security_invoker = true) AS
SELECT s.study_id, s.participant_id, d.random_device_id,
       (CASE WHEN h.record_id IS NOT NULL THEN h.client_id ELSE coalesce(c.client_id, t.record_id::text) END)::uuid AS record_id,
       t.recorded_at, z.name AS timezone,
       public.export_label('ios_network_path_events.status', t.status) AS status,
       ARRAY(SELECT public.export_label('ios_network_path_events.interfaces', x) FROM unnest(t.interfaces) WITH ORDINALITY e(x,n) ORDER BY n) AS interfaces,
       t.is_expensive, t.is_constrained,
       CASE WHEN h.record_id IS NOT NULL THEN h.producer_version ELSE nullif(b.version, '') END AS producer_version,
       u.received_at AS uploaded_at
FROM public.ios_network_path_events t
JOIN public.streams s USING (stream_id)
JOIN public.devices d USING (study_id, participant_id, device_id)
JOIN public.uploads u USING (device_id, upload_id)
LEFT JOIN public.export_historical_ids h USING (stream_id, record_id)
LEFT JOIN public.client_record_ids c USING (stream_id, record_id)
JOIN public.time_zones z USING (zone_id)
JOIN public.builds b USING (build_id);
GRANT SELECT ON public.export_ios_network_path_events TO chronicle_app;

CREATE VIEW public.export_ios_sound_classification WITH (security_invoker = true) AS
SELECT s.study_id, s.participant_id, d.random_device_id,
       (CASE WHEN h.record_id IS NOT NULL THEN h.client_id ELSE coalesce(c.client_id, t.record_id::text) END)::uuid AS record_id,
       t.recorded_at, z.name AS timezone, t.window_start_at AS window_start, t.window_seconds, t.labels,
       CASE WHEN h.record_id IS NOT NULL THEN h.producer_version ELSE nullif(b.version, '') END AS producer_version,
       u.received_at AS uploaded_at
FROM public.ios_sound_classifications t
JOIN public.streams s USING (stream_id)
JOIN public.devices d USING (study_id, participant_id, device_id)
JOIN public.uploads u USING (device_id, upload_id)
LEFT JOIN public.export_historical_ids h USING (stream_id, record_id)
LEFT JOIN public.client_record_ids c USING (stream_id, record_id)
JOIN public.time_zones z USING (zone_id)
JOIN public.builds b USING (build_id);
GRANT SELECT ON public.export_ios_sound_classification TO chronicle_app;

CREATE VIEW public.export_ios_user_identification WITH (security_invoker = true) AS
SELECT s.study_id, s.participant_id, d.random_device_id,
       (CASE WHEN h.record_id IS NOT NULL THEN h.client_id ELSE coalesce(c.client_id, t.record_id::text) END)::uuid AS record_id,
       t.recorded_at, z.name AS timezone, t.prompted_at, t.answered_at,
       t.answer,
       public.export_label('ios_user_identification.prompt_trigger', t.prompt_trigger) AS prompt_trigger,
       t.threshold_minutes,
       CASE WHEN h.record_id IS NOT NULL THEN h.producer_version ELSE nullif(b.version, '') END AS producer_version,
       u.received_at AS uploaded_at
FROM public.ios_user_identifications t
JOIN public.streams s USING (stream_id)
JOIN public.devices d USING (study_id, participant_id, device_id)
JOIN public.uploads u USING (device_id, upload_id)
LEFT JOIN public.export_historical_ids h USING (stream_id, record_id)
LEFT JOIN public.client_record_ids c USING (stream_id, record_id)
JOIN public.time_zones z USING (zone_id)
JOIN public.builds b USING (build_id);
GRANT SELECT ON public.export_ios_user_identification TO chronicle_app;

-- Separated data types.
CREATE VIEW public.export_android_system_events WITH (security_invoker = true) AS
SELECT s.study_id, s.participant_id, d.random_device_id,
       CASE WHEN h.record_id IS NOT NULL THEN h.client_id ELSE coalesce(c.client_id, t.record_id::text) END AS event_id,
       t.event_type, t.interaction_type, t.app_package_name, t.recorded_at AS event_timestamp, z.name AS timezone,
       t.is_uncertain_reread AS uncertain_reread, t.android_version, t.android_sdk, t.android_build,
       t.security_patch, t.previous_android_version, t.clock_shift_millis, t.memory_trim_level,
       u.received_at AS uploaded_at,
       CASE WHEN t.zone_provenance IS NULL THEN NULL
            ELSE public.export_label('UsageZoneProvenance', t.zone_provenance) END AS timezone_provenance
FROM public.android_system_events t
JOIN public.streams s USING (stream_id)
JOIN public.devices d USING (study_id, participant_id, device_id)
JOIN public.uploads u USING (device_id, upload_id)
LEFT JOIN public.export_historical_ids h USING (stream_id, record_id)
LEFT JOIN public.client_record_ids c USING (stream_id, record_id)
JOIN public.time_zones z USING (zone_id);
GRANT SELECT ON public.export_android_system_events TO chronicle_app;

CREATE VIEW public.export_android_in_app_sections WITH (security_invoker = true) AS
SELECT s.study_id, s.participant_id, d.random_device_id,
       coalesce(c.client_id, t.record_id::text) AS client_event_id, t.app_package_name,
       t.event_type::integer AS event_type, t.recorded_at AS event_timestamp, z.name AS timezone, t.activity_class,
       u.received_at AS uploaded_at
FROM public.android_in_app_sections t
JOIN public.streams s USING (stream_id)
JOIN public.devices d USING (study_id, participant_id, device_id)
JOIN public.uploads u USING (device_id, upload_id)
LEFT JOIN public.client_record_ids c USING (stream_id, record_id)
JOIN public.time_zones z USING (zone_id);
GRANT SELECT ON public.export_android_in_app_sections TO chronicle_app;

CREATE VIEW public.export_android_shared_device_use WITH (security_invoker = true) AS
SELECT s.study_id, s.participant_id, d.random_device_id,
       coalesce(c.client_id, t.record_id::text) AS answer_id, t.prompted_at, t.recorded_at AS answered_at, t.answer,
       t.applies_from_at AS applies_from, t.applies_until_at AS applies_until, z.name AS timezone,
       u.received_at AS uploaded_at
FROM public.android_shared_device_use t
JOIN public.streams s USING (stream_id)
JOIN public.devices d USING (study_id, participant_id, device_id)
JOIN public.uploads u USING (device_id, upload_id)
LEFT JOIN public.client_record_ids c USING (stream_id, record_id)
JOIN public.time_zones z USING (zone_id);
GRANT SELECT ON public.export_android_shared_device_use TO chronicle_app;

CREATE VIEW public.export_android_notifications WITH (security_invoker = true) AS
SELECT s.study_id, s.participant_id, d.random_device_id,
       coalesce(c.client_id, t.record_id::text) AS client_event_id, t.app_package_name, t.application_label,
       t.interaction_type, t.event_type::integer AS event_type, t.recorded_at AS event_timestamp,
       z.name AS timezone, t.is_uncertain_reread AS uncertain_reread, u.received_at AS uploaded_at,
       CASE WHEN t.zone_provenance IS NULL THEN NULL
            ELSE public.export_label('UsageZoneProvenance', t.zone_provenance) END AS timezone_provenance
FROM public.android_notifications t
JOIN public.streams s USING (stream_id)
JOIN public.devices d USING (study_id, participant_id, device_id)
JOIN public.uploads u USING (device_id, upload_id)
LEFT JOIN public.client_record_ids c USING (stream_id, record_id)
JOIN public.time_zones z USING (zone_id);
GRANT SELECT ON public.export_android_notifications TO chronicle_app;
