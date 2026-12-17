-- Synthetic operator evidence for the seed only. No identity or version is inferred on live records.
INSERT INTO public.time_zones(name) VALUES ('Etc/UTC');
INSERT INTO public.builds VALUES (DEFAULT, 'android', 'direct', 'sensor-fixture', '102');
INSERT INTO public.streams (study_id, study_key, participant_id, device_id, source_id)
    SELECT study_id, study_key, participant_id, device_id, source_id
    FROM public.devices JOIN public.studies USING (study_id)
    CROSS JOIN (VALUES (9), (14)) AS sources(source_id)
    WHERE random_device_id = '00000000-0000-4000-8000-000000000002';
INSERT INTO public.uploads (received_at, device_id, records_sent, records_stored, records_duplicate,
                            records_rejected, body_bytes, wire_bytes, family, outcome)
    SELECT '2026-01-01 02:00:00+00', device_id, 3, 3, 0, 0, 300, 200, 1, 1
    FROM public.devices WHERE random_device_id = '00000000-0000-4000-8000-000000000002';
INSERT INTO public.v17_sensor_evidence
    SELECT v.legacy_row_id, sha256(record_send(v)), first_value(v.legacy_row_id) OVER capture,
           row_number() OVER capture - 1, count(*) OVER (PARTITION BY s.stream_id),
           s.stream_id, u.upload_id, sha256(record_send(u)), b.build_id, sha256(record_send(b))
    FROM chronicle_v17.android_sensor_data v JOIN public.devices d USING (study_id, participant_id, random_device_id)
    JOIN public.streams s USING (device_id) JOIN public.uploads u USING (device_id)
    CROSS JOIN public.builds b
    WHERE (s.source_id, v.sensor_type) IN ((9,'accelerometer'), (14,'rotationVector'))
    WINDOW capture AS (PARTITION BY s.stream_id ORDER BY v.sample_timestamp, v.sample_id);
