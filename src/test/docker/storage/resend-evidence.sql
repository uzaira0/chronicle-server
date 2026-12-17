-- Operator-side evidence for resend-v17.sql. No identities or converted records are seeded.
INSERT INTO public.time_zones(name) VALUES ('Asia/Kathmandu');
INSERT INTO public.builds (platform, distribution, version, build_number)
VALUES ('android', 'direct', '2026.01.01', '17'), ('ios', 'store', '2026.01.01', '17');
INSERT INTO public.streams (study_id, study_key, participant_id, device_id, source_id)
    SELECT study_id, study_key, participant_id, device_id, source_id
    FROM public.devices JOIN public.studies USING (study_id) CROSS JOIN public.sources
    WHERE (random_device_id = '00000000-0000-4000-8000-000000000002'
           AND name IN ('android_usage_events', 'android_battery', 'android_upload_diagnostics'))
       OR (random_device_id = '00000000-0000-4000-8000-000000000003' AND name IN ('ios_screen_time', 'ios_battery'));
INSERT INTO public.uploads (received_at, device_id, records_sent, records_stored, records_duplicate,
                            records_rejected, body_bytes, wire_bytes, family, outcome)
    SELECT '2026-01-01 02:00:00+00', device_id, sent, sent, 0, 0, 300, 200, family, 1
    FROM public.streams JOIN (VALUES (1,23,1), (8,5,1), (5,24,1), (101,3,2), (105,19,1))
        AS families(source_id,family,sent) USING (source_id);

INSERT INTO public.v17_record_evidence (source, legacy_row_id, source_sha256, stream_id, upload_id,
    receipt_sha256, build_id, build_sha256, random_device_id, producer_version, clocks)
    SELECT 'battery_telemetry', v.legacy_row_id, sha256(record_send(v)), s.stream_id, u.upload_id,
           sha256(record_send(u)), b.build_id, sha256(record_send(b)), v.random_device_id, v.producer_version,
           '{"sample_timestamp":[20700,321]}'
    FROM chronicle_v17.battery_telemetry v CROSS JOIN public.streams s
    JOIN public.uploads u USING (device_id) CROSS JOIN public.builds b
    WHERE s.source_id = 8 AND u.family = 5 AND b.platform = 'android' AND b.build_number = '17';
INSERT INTO public.v17_record_evidence (source, legacy_row_id, source_sha256, stream_id, upload_id,
    receipt_sha256, build_id, build_sha256, random_device_id, producer_version, clocks)
    SELECT 'ios_battery', v.legacy_row_id, sha256(record_send(v)), s.stream_id, u.upload_id,
           sha256(record_send(u)), b.build_id, sha256(record_send(b)), v.random_device_id, v.producer_version,
           '{"recorded_at":[20700,500]}'
    FROM chronicle_v17.ios_battery v CROSS JOIN public.streams s
    JOIN public.uploads u USING (device_id) CROSS JOIN public.builds b
    WHERE s.source_id = 105 AND u.family = 19 AND b.platform = 'ios' AND b.build_number = '17';
INSERT INTO public.v17_usage_evidence
    SELECT v.legacy_row_id, sha256(record_send(v)), s.stream_id, u.upload_id, sha256(record_send(u)),
           'android', 'direct', '2026.01.01', '17', v.event_timestamp + interval '1 second', 0, 0, 0, 0, 3, NULL
    FROM chronicle_v17.chronicle_usage_events v CROSS JOIN public.streams s
    JOIN public.uploads u USING (device_id) WHERE s.source_id = 1 AND u.family = 23;
INSERT INTO public.v17_diagnostic_evidence
    SELECT v.legacy_row_id, sha256(record_send(v)), s.stream_id, u.upload_id, sha256(record_send(u)),
           b.build_id, sha256(record_send(b)), v.first_occurred_at + interval '2 seconds', NULL
    FROM chronicle_v17.upload_diagnostics v CROSS JOIN public.streams s
    JOIN public.uploads u USING (device_id) CROSS JOIN public.builds b
    WHERE s.source_id = 5 AND u.family = 24 AND b.platform = 'android' AND b.build_number = '17';
INSERT INTO public.v17_screen_time_evidence
    SELECT v.legacy_row_id, sha256(record_send(v)), s.stream_id, u.upload_id, sha256(record_send(u)),
           b.build_id, sha256(record_send(b)), 0, 0, 0, NULL, NULL, NULL, NULL, 0, 0, 0, NULL, NULL, NULL, NULL, NULL
    FROM chronicle_v17.ios_screen_time_usage v CROSS JOIN public.streams s
    JOIN public.uploads u USING (device_id) CROSS JOIN public.builds b
    WHERE s.source_id = 101 AND u.family = 3 AND b.platform = 'ios' AND b.build_number = '17';
