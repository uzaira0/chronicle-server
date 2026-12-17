SET plpgsql.check_asserts = on;
SET timezone = 'America/Santiago';
INSERT INTO public.studies (study_id, settings) VALUES
('00000000-0000-0000-0000-000000000001', '{"DataCollection":{"android":{"sources":{"android_sensor_accelerometer":{"enabled":true}}}}}'),
('00000000-0000-0000-0000-000000000002', '{}');
INSERT INTO public.study_participants SELECT study_id, 'participant' FROM public.studies;
INSERT INTO public.devices (study_id, participant_id, random_device_id)
    SELECT study_id, participant_id, gen_random_uuid() FROM public.study_participants ORDER BY study_id;
SET ROLE chronicle_app;
SET app.authorized_studies = '00000000-0000-0000-0000-000000000001';
SELECT public.chronicle_sensor_partitions_ensure(1);
SELECT public.chronicle_sensor_partitions_ensure(1);
INSERT INTO public.streams (study_id, study_key, participant_id, device_id, source_id)
SELECT study_id, study_key, participant_id, device_id, source_id
FROM public.devices JOIN public.studies USING (study_id) CROSS JOIN public.sources
WHERE name IN ('android_sensor_accelerometer', 'android_usage_events') ORDER BY source_id DESC;
INSERT INTO public.time_zones (name) VALUES ('America/Santiago');
INSERT INTO public.builds (platform, distribution, version, build_number) VALUES ('android','direct','test','102');
INSERT INTO public.uploads (received_at, device_id, settings_revision, decision_seq, records_sent, records_stored,
                           records_duplicate, records_rejected, body_bytes, wire_bytes, family, outcome)
VALUES (now(),1,1,1,2,2,0,0,4096,2048,1,1), (now(),1,1,1,2,2,0,0,300,200,23,1);
DO $$
DECLARE
    boundary timestamptz := date_trunc('week', now() + interval '24 hours','UTC') + interval '144 hours';
    burst public.android_sensor_bursts;
    usage public.android_usage_events;
BEGIN
    ASSERT (SELECT count(*) = 45 AND count(*) FILTER (WHERE is_sensor) = 12 FROM public.sources);
    ASSERT (SELECT count(*) = 3 FROM pg_partition_tree('public.android_sensor_bursts') WHERE isleaf);
    ASSERT (SELECT count(*) = 2 FROM public.streams);
    burst := ROW(boundary - interval '1 microsecond', now(), now() + interval '30 seconds',
                 1, 1, 1, 1, -10800, 1, 1, 1500, 5, 1, 0, decode(repeat('ab', 4096), 'hex'));
    INSERT INTO public.android_sensor_bursts SELECT burst.*;
    BEGIN
        INSERT INTO public.android_sensor_bursts SELECT burst.*;
        RAISE EXCEPTION 'Identical burst accepted twice';
    EXCEPTION WHEN unique_violation THEN NULL; END;
    burst.received_at := boundary;
    burst.capture_seq := 2;
    burst.codec := 2;
    INSERT INTO public.android_sensor_bursts SELECT burst.*;
    ASSERT (SELECT count(DISTINCT tableoid) = 2 FROM public.android_sensor_bursts);
    BEGIN
        burst.burst_end := burst.burst_end + interval '1 microsecond';
        INSERT INTO public.android_sensor_bursts SELECT burst.*;
        RAISE EXCEPTION 'Oversized burst accepted';
    EXCEPTION WHEN check_violation THEN NULL; END;
    BEGIN
        burst.stream_id := 2;
        burst.burst_end := now();
        INSERT INTO public.android_sensor_bursts SELECT burst.*;
        RAISE EXCEPTION 'Burst accepted on usage stream';
    EXCEPTION WHEN insufficient_privilege THEN NULL; END;
    usage := ROW(timestamptz '1970-01-01 00:00:00.001999+00',2,'00000000-0001-7000-8000-000000000000',
                 2,now(),-14400,-10800,2147483646,1,999,23,2,2,false,'org.example',NULL,'Example','device','America/Santiago','Unrecognized');
    BEGIN
        usage.upload_id := -1;
        INSERT INTO public.android_usage_events SELECT usage.*;
        RAISE EXCEPTION 'Missing usage upload accepted';
    EXCEPTION WHEN foreign_key_violation THEN NULL; END;
    BEGIN
        usage.upload_id := 1;
        INSERT INTO public.android_usage_events SELECT usage.*;
        RAISE EXCEPTION 'Sensor upload accepted for usage';
    EXCEPTION WHEN foreign_key_violation THEN NULL; END;
    usage.upload_id := 2;
    INSERT INTO public.android_usage_events SELECT usage.*;
    BEGIN
        usage.upload_id := 1;
        INSERT INTO public.android_usage_events SELECT usage.*;
        RAISE EXCEPTION 'Duplicate event accepted with a different upload';
    EXCEPTION WHEN unique_violation THEN NULL; END;
    INSERT INTO public.android_usage_events SELECT usage.* ON CONFLICT DO NOTHING;
    ASSERT (SELECT upload_id = 2 FROM public.android_usage_events WHERE record_id = usage.record_id);
    usage.upload_id := 2;
    BEGIN
        usage.record_id := gen_random_uuid();
        INSERT INTO public.android_usage_events SELECT usage.*;
        RAISE EXCEPTION 'UUIDv4 accepted';
    EXCEPTION WHEN check_violation THEN NULL; END;
    BEGIN
        usage.record_id := '00000000-0000-7000-8000-000000000000';
        INSERT INTO public.android_usage_events SELECT usage.*;
        RAISE EXCEPTION 'Wrong millisecond accepted';
    EXCEPTION WHEN check_violation THEN NULL; END;
    usage.occurred_at := timestamptz '1969-12-31 23:59:59.999999+00';
    usage.usage_identity_version := NULL;
    usage.is_uncertain_reread := NULL;
    BEGIN
        INSERT INTO public.android_usage_events SELECT usage.*;
        RAISE EXCEPTION 'Legacy event invented time zone provenance';
    EXCEPTION WHEN check_violation THEN NULL; END;
    usage.zone_provenance := 3;
    INSERT INTO public.android_usage_events SELECT usage.*;
    ASSERT EXISTS (SELECT FROM public.code_values WHERE code_list = 'UsageZoneProvenance' AND code = 3 AND name = 'unknown');
    ASSERT (SELECT array_agg(name::text ORDER BY code) = ARRAY['legacy_unsigned', 'locally_signed', 'restored_verified']
            FROM public.code_values WHERE code_list = 'ReceiptProvenance');
    ASSERT (SELECT count(*) = 2 FROM public.android_usage_events WHERE event_type = 2147483646);
    BEGIN
        PERFORM public.chronicle_sensor_partitions_ensure(2);
        RAISE EXCEPTION 'Unauthorized study accepted';
    EXCEPTION WHEN insufficient_privilege THEN NULL; END;
    BEGIN
        UPDATE public.sources SET name = 'changed' WHERE source_id = 9;
        RAISE EXCEPTION 'Source code could be reassigned';
    EXCEPTION WHEN insufficient_privilege THEN NULL; END;
END
$$;
SET app.authorized_studies = '00000000-0000-0000-0000-000000000002';
SELECT public.chronicle_sensor_partitions_ensure(2);
DO $$
BEGIN
    ASSERT to_regclass('public.android_sensor_bursts_s2') IS NULL;
    ASSERT NOT EXISTS (SELECT FROM public.streams);
    ASSERT NOT EXISTS (SELECT FROM public.uploads);
    ASSERT NOT EXISTS (SELECT FROM public.android_sensor_bursts);
    ASSERT NOT EXISTS (SELECT FROM public.android_usage_events);
    BEGIN
        PERFORM * FROM public.android_sensor_bursts_s1;
        RAISE EXCEPTION 'Direct partition access granted';
    EXCEPTION WHEN insufficient_privilege THEN NULL; END;
    BEGIN
        INSERT INTO public.streams (study_id, study_key, participant_id, device_id, source_id)
            SELECT study_id, study_key, 'participant', 1, 9 FROM public.studies;
        RAISE EXCEPTION 'Cross-study device accepted';
    EXCEPTION WHEN insufficient_privilege THEN NULL; END;
END
$$;
-- Check a hidden receipt, then a visible receipt for the wrong device in a mixed batch.
SAVEPOINT other_device;
DO $$
DECLARE
    other_upload bigint;
    good public.android_usage_events;
    bad public.android_usage_events;
BEGIN
    INSERT INTO public.uploads (received_at, device_id, records_sent, records_stored, records_duplicate,
                               records_rejected, body_bytes, wire_bytes, family, outcome)
        VALUES (now(),2,1,1,0,0,300,200,23,1) RETURNING upload_id INTO other_upload;
    SET LOCAL app.authorized_studies = '00000000-0000-0000-0000-000000000001';
    ASSERT NOT EXISTS (SELECT FROM public.uploads WHERE upload_id = other_upload);
    SELECT * INTO STRICT good FROM public.android_usage_events WHERE usage_identity_version = 2;
    good.record_id := '00000000-0001-7000-8000-000000000001';
    bad := good;
    bad.upload_id := other_upload;
    bad.record_id := '00000000-0001-7000-8000-000000000002';
    BEGIN
        INSERT INTO public.android_usage_events SELECT bad.*;
        RAISE EXCEPTION 'Hidden usage upload accepted';
    EXCEPTION WHEN foreign_key_violation THEN NULL; END;
    SET LOCAL app.authorized_studies = '00000000-0000-0000-0000-000000000001,00000000-0000-0000-0000-000000000002';
    ASSERT EXISTS (SELECT FROM public.uploads WHERE upload_id = other_upload);
    BEGIN
        INSERT INTO public.android_usage_events SELECT good.* UNION ALL SELECT bad.*;
        RAISE EXCEPTION 'Usage batch accepted an upload from another device';
    EXCEPTION WHEN foreign_key_violation THEN NULL; END;
    ASSERT (SELECT count(*) = 2 FROM public.android_usage_events);
END
$$;
ROLLBACK TO other_device;
RESET ROLE;
UPDATE public.studies SET settings = '{}' WHERE study_key = 1;
SET ROLE chronicle_app;
SET app.authorized_studies = '00000000-0000-0000-0000-000000000001';
SELECT public.chronicle_sensor_partitions_ensure(1);
RESET ROLE;
DO $$
BEGIN
    ASSERT NOT EXISTS (
        SELECT FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
        WHERE n.nspname = 'public' AND c.relkind IN ('r','i')
        AND public.pg_tde_is_encrypted(c.oid) IS DISTINCT FROM true
    );
END
$$;
-- A stale relation with a predictable name must never be adopted.
CREATE TABLE public.android_sensor_bursts_s2 (wrong_table integer) USING tde_heap;
SET ROLE chronicle_app;
SET app.authorized_studies = '00000000-0000-0000-0000-000000000002';
DO $$
BEGIN
    BEGIN
        PERFORM public.chronicle_sensor_partitions_ensure(2);
        RAISE EXCEPTION 'Stale relation accepted';
    EXCEPTION WHEN raise_exception THEN
        IF SQLERRM NOT LIKE 'Unexpected partition or bounds%' THEN RAISE; END IF;
    END;
END
$$;
RESET ROLE;
SELECT 'Storage fixture passed' AS result;
