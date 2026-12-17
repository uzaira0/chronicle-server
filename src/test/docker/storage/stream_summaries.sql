SET plpgsql.check_asserts = on;
SET timezone = 'Pacific/Auckland';
SET ROLE chronicle_app;
SET app.authorized_studies = '00000000-0000-0000-0000-000000000001';
DO $$
DECLARE
    sid bigint;
    base timestamptz := '2000-01-01 23:30:00+00';
    sample public.android_sensor_bursts;
    status public.stream_status;
    day public.stream_days;
BEGIN
    ASSERT (SELECT records_total = 3000 FROM public.stream_status WHERE stream_id = 1);
    ASSERT NOT has_table_privilege('public.stream_status', 'INSERT,UPDATE,DELETE');
    ASSERT NOT has_table_privilege('public.stream_days', 'INSERT,UPDATE,DELETE');
    INSERT INTO public.streams (study_id, study_key, participant_id, device_id, source_id)
        SELECT study_id, study_key, participant_id, device_id, source_id
        FROM public.devices JOIN public.studies USING (study_id) CROSS JOIN public.sources
        WHERE name = 'android_sensor_gyroscope' RETURNING stream_id INTO sid;

    INSERT INTO public.android_sensor_bursts
        SELECT now(), base + delay, base + delay + interval '10 seconds',
               10, sid, seq, 1, 3600, 1, 1, 5, 1, 1, flags, 'x'::bytea
        FROM (VALUES (1, interval '0 seconds', 1), (2, interval '100 seconds', 2)) b(seq, delay, flags);
    SELECT * INTO STRICT day FROM public.stream_days WHERE stream_id = sid;
    ASSERT day.local_day = '2000-01-02' AND day.max_gap_seconds = 90;
    ASSERT day.record_count = 10 AND day.burst_count = 2;
    ASSERT day.non_finite_count = 1 AND day.constant_burst_count = 1;

    SELECT * INTO STRICT sample FROM public.android_sensor_bursts WHERE stream_id = sid AND capture_seq = 1;
    INSERT INTO public.android_sensor_bursts SELECT sample.* ON CONFLICT DO NOTHING;
    sample.received_at := now() + interval '1 hour';
    BEGIN
        INSERT INTO public.android_sensor_bursts SELECT sample.*;
        RAISE EXCEPTION 'Repeated sequence stored with another receipt time';
    EXCEPTION WHEN unique_violation THEN NULL; END;
    ASSERT (SELECT records_total = 10 AND last_stored_at = now() FROM public.stream_status WHERE stream_id = sid);

    sample.upload_id := 11;
    sample.capture_seq := 3;
    sample.burst_start := base + interval '50 seconds';
    sample.burst_end := base + interval '60 seconds';
    sample.quality_flags := 0;
    INSERT INTO public.android_sensor_bursts SELECT sample.*;
    ASSERT (SELECT max_gap_seconds = 40 FROM public.stream_days WHERE stream_id = sid);
    sample.upload_id := 12;
    sample.capture_seq := 4;
    sample.burst_start := base + interval '200 seconds';
    sample.burst_end := base + interval '210 seconds';
    sample.received_at := now();
    INSERT INTO public.android_sensor_bursts SELECT sample.*;
    SELECT * INTO STRICT status FROM public.stream_status WHERE stream_id = sid;
    ASSERT status.first_stored_at = now() AND status.last_stored_at = now() + interval '1 hour';
    ASSERT status.first_recorded_at = base AND status.last_recorded_at = sample.burst_end;
    ASSERT status.last_upload_id = 11 AND status.records_total = 20;
    ASSERT (SELECT max_gap_seconds = 90 FROM public.stream_days WHERE stream_id = sid);

    -- An interval nested inside the first burst must not lengthen the subsequent gap.
    sample.capture_seq := 6;
    sample.burst_start := base + interval '1 second';
    sample.burst_end := base + interval '2 seconds';
    INSERT INTO public.android_sensor_bursts SELECT sample.*;
    ASSERT (SELECT max_gap_seconds = 90 FROM public.stream_days WHERE stream_id = sid);

    sample.upload_id := 13;
    sample.capture_seq := 5;
    sample.burst_start := now() + interval '11 minutes';
    sample.burst_end := sample.burst_start;
    INSERT INTO public.android_sensor_bursts SELECT sample.*;
    ASSERT (SELECT sum(future_dated_count) = 1 FROM public.stream_days WHERE stream_id = sid);
    ASSERT (SELECT count(*) = 2 FROM public.stream_days WHERE stream_id = sid);
END
$$;
SET app.authorized_studies = '00000000-0000-0000-0000-000000000002';
DO $$
BEGIN
    ASSERT NOT EXISTS (SELECT FROM public.stream_status);
    ASSERT NOT EXISTS (SELECT FROM public.stream_days);
END
$$;
RESET ROLE;

DO $$
DECLARE
    sid bigint;
BEGIN
    SELECT stream_id INTO STRICT sid FROM public.streams JOIN public.sources USING (source_id)
        WHERE name = 'android_sensor_gyroscope';
    DELETE FROM public.android_sensor_bursts WHERE stream_id = sid AND capture_seq IN (1, 3, 5, 6);
    ASSERT (SELECT first_recorded_at = '2000-01-01 23:31:40+00' AND records_total = 10
            AND last_upload_id = 12 AND last_stored_at = now() FROM public.stream_status WHERE stream_id = sid);
    ASSERT (SELECT burst_count = 2 AND record_count = 10 AND non_finite_count = 0 AND max_gap_seconds = 90
            FROM public.stream_days WHERE stream_id = sid);
    UPDATE public.android_sensor_bursts SET reading_count = 3, quality_flags = 4
        WHERE stream_id = sid AND capture_seq = 2;
    ASSERT (SELECT record_count = 8 AND before_cutoff_count = 1 AND constant_burst_count = 0
            FROM public.stream_days WHERE stream_id = sid);
    DELETE FROM public.android_sensor_bursts WHERE stream_id = sid;
    ASSERT NOT EXISTS (SELECT FROM public.stream_status WHERE stream_id = sid);
    ASSERT NOT EXISTS (SELECT FROM public.stream_days WHERE stream_id = sid);
    ASSERT (SELECT records_total = 3000 FROM public.stream_status WHERE stream_id = 1);
END
$$;
SELECT 'Sensor summaries passed' AS result;
