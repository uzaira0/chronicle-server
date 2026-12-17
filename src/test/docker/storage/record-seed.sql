-- Synthetic operator evidence for seed-v17.sql only. Run after sensor-evidence.sql.
DO $$
DECLARE
    study constant uuid := '00000000-0000-4000-8000-000000000001';
    android constant uuid := '00000000-0000-4000-8000-000000000002';
    ios constant uuid := '00000000-0000-4000-8000-000000000003';
    battery_id bigint;
    clocks jsonb;
    f record;
    archived record;
    phone uuid;
    stream public.streams%ROWTYPE;
    receipt public.uploads%ROWTYPE;
    build public.builds%ROWTYPE;
BEGIN
    IF current_database() <> 'chronicle_migration_test'
       OR NOT EXISTS (SELECT FROM pg_class WHERE oid = 'public.v17_record_evidence'::regclass
                      AND relowner = current_user::regrole)
       OR NOT EXISTS (SELECT FROM public.time_zones WHERE name = 'Etc/UTC') THEN
        RAISE EXCEPTION 'Expected the disposable restore owner and sensor fixture';
    END IF;

    INSERT INTO public.time_zones(name) VALUES ('Asia/Kathmandu');
    -- Only one of the three restored battery samples has verified Android provenance.
    SELECT legacy_row_id INTO STRICT battery_id FROM chronicle_v17.battery_telemetry
    WHERE study_id = study AND participant_id = 'fixture' AND sample_id = 'android battery / 3'
      AND random_device_id = android AND device_type = 'Android';

    INSERT INTO public.builds (platform, distribution, version, build_number)
    VALUES ('android', 'direct', '2026.01.01', '17'), ('ios', 'store', '2026.01.01', '17')
    ON CONFLICT (platform, distribution, version, build_number) DO NOTHING;

    FOR f IN TABLE chronicle_v17.record_families LOOP
        phone := CASE f.platform WHEN 'android' THEN android WHEN 'ios' THEN ios END;
        SELECT * INTO STRICT build FROM public.builds
        WHERE platform = f.platform AND version = '2026.01.01' AND build_number = '17'
          AND distribution = CASE f.platform WHEN 'android' THEN 'direct' ELSE 'store' END;

        -- The ten device-less Android rows get their fixture device from this test.
        EXECUTE format($sql$
            SELECT v.legacy_row_id, v.uploaded_at, sha256(record_send(v)) AS source_sha256,
                   to_jsonb(v)->>'producer_version' AS producer_version, to_jsonb(v) AS fields
            FROM chronicle_v17.%I v
            WHERE v.study_id = $1 AND v.participant_id = 'fixture'
              AND v.timezone = CASE $2 WHEN 'battery_telemetry' THEN 'Asia/Kathmandu' ELSE 'Etc/UTC' END
              AND ($2 <> 'battery_telemetry' OR v.legacy_row_id = $3)
              AND (NOT (to_jsonb(v) ? 'random_device_id') OR (to_jsonb(v)->>'random_device_id')::uuid = $4)
        $sql$, f.source) INTO STRICT archived USING study, f.source, battery_id, phone;

        INSERT INTO public.streams (study_id, study_key, participant_id, device_id, source_id)
        SELECT d.study_id, s.study_key, d.participant_id, d.device_id, src.source_id
        FROM public.devices d JOIN public.studies s USING (study_id)
        JOIN public.sources src ON src.name = f.source_name
        WHERE d.study_id = study AND d.participant_id = 'fixture' AND d.random_device_id = phone
          AND lower(d.device_type) = f.platform
        RETURNING * INTO STRICT stream;
        INSERT INTO public.uploads (received_at, device_id, records_sent, records_stored, records_duplicate,
                                    records_rejected, body_bytes, wire_bytes, family, outcome)
        VALUES (archived.uploaded_at, stream.device_id, 1, 1, 0, 0, 300, 200, f.family, 1)
        RETURNING * INTO STRICT receipt;
        -- The synthetic UTC clocks have no residue. The extra battery sample
        -- was captured at +05:45 with 321 ns beyond the legacy microsecond.
        SELECT jsonb_object_agg(attname, CASE f.source WHEN 'battery_telemetry' THEN '[20700,321]'::jsonb
                                                   ELSE '[0,0]'::jsonb END) INTO clocks
        FROM pg_attribute WHERE attrelid = format('chronicle_v17.%I', f.source)::regclass
          AND attnum > 0 AND NOT attisdropped AND archived.fields ->> attname::text IS NOT NULL
          AND ((atttypid = 'timestamptz'::regtype AND attname <> 'uploaded_at')
               OR f.renames ->> attname::text LIKE '%\_at');
        INSERT INTO public.v17_record_evidence (source, legacy_row_id, source_sha256, stream_id,
            upload_id, receipt_sha256, build_id, build_sha256, random_device_id, producer_version, clocks)
        VALUES (f.source, archived.legacy_row_id, archived.source_sha256, stream.stream_id,
                receipt.upload_id, sha256(record_send(receipt)), build.build_id, sha256(record_send(build)),
                phone, archived.producer_version, clocks);
    END LOOP;
    IF (SELECT count(DISTINCT source) FROM public.v17_record_evidence) <> 18
       OR (SELECT count(*) FROM public.v17_record_evidence) <> 18
       OR (SELECT count(*) FROM chronicle_v17.battery_telemetry) <> 3 THEN
        RAISE EXCEPTION 'Expected one verified observation per family and two unresolved batteries';
    END IF;
END $$;
