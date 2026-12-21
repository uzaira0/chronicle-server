-- Storage-side additions of the separated data types (19 Dec 2026); their tables and columns are in V3 and V4. The
-- control-plane tables they come with (participant limit, participant history, study-team notes, server
-- availability, the reported phone model) are created for a fresh install in storage-bootstrap/fresh.sql, after
-- the control tables.

-- iPhone Screen Time selection rows (row kind 5; the selected_* and selection_changed_* columns of
-- ios_screen_time_captures, V4): the download names the kind and appends the four selection columns.
CREATE OR REPLACE VIEW public.export_ios_screen_time_usage WITH (security_invoker = true) AS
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
       CASE WHEN h.record_id IS NULL THEN 'reported_at_read' ELSE 'unknown' END AS timezone_provenance,
       t.selected_app_count, t.selected_category_count, t.selected_web_domain_count,
       t.selection_changed_at
FROM public.ios_screen_time_captures t
JOIN public.streams s USING (stream_id)
JOIN public.devices d USING (study_id, participant_id, device_id)
JOIN public.uploads u USING (device_id, upload_id)
LEFT JOIN public.export_historical_ids h USING (stream_id, record_id)
LEFT JOIN public.client_record_ids c USING (stream_id, record_id)
JOIN public.time_zones z USING (zone_id)
JOIN public.screen_time_items i USING (stream_id, screen_time_item_id)
JOIN (VALUES (1, 'application'), (2, 'webDomain'), (3, 'deviceHour'), (4, 'categoryHour'), (5, 'selection')) k(code, name)
  ON k.code = i.row_kind;
GRANT SELECT ON public.export_ios_screen_time_usage TO chronicle_app;
