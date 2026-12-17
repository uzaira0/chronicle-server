-- Run after verify.sql in a single transaction. Keep the extra weeks local to this fixture.
SAVEPOINT sensor_weeks;
SET LOCAL plpgsql.check_asserts = on;
SET LOCAL timezone = 'UTC';
SET LOCAL app.authorized_studies = '00000000-0000-0000-0000-000000000001';
SET LOCAL ROLE chronicle_maintenance;
DO $$
DECLARE
    branch regclass := 'public.android_sensor_bursts_s1'::regclass;
    sunday timestamptz := date_trunc('week', now() + interval '24 hours') - interval '24 hours';
    last_week text := 'android_sensor_bursts_s1_' || to_char(sunday + interval '360 hours', 'IYYY"w"IW');
    leaf text;
BEGIN
    ASSERT (SELECT count(*) = 3 FROM pg_inherits WHERE inhparent = branch);
    FOR n IN 1..518 LOOP
        sunday := sunday - interval '168 hours';
        leaf := 'android_sensor_bursts_s1_' || to_char(sunday + interval '24 hours', 'IYYY"w"IW');
        EXECUTE format('CREATE TABLE public.%I (LIKE public.android_sensor_bursts
            INCLUDING DEFAULTS INCLUDING CONSTRAINTS INCLUDING INDEXES) USING tde_heap', leaf);
        EXECUTE format('ALTER TABLE public.%I ENABLE ROW LEVEL SECURITY', leaf);
        EXECUTE format('ALTER TABLE public.%I FORCE ROW LEVEL SECURITY', leaf);
        EXECUTE format('ALTER TABLE %s ATTACH PARTITION public.%I FOR VALUES FROM (%L) TO (%L)',
            branch, leaf, sunday, sunday + interval '168 hours');
        IF n IN (412, 413, 517) THEN
            -- No warning at 415, warning at 416, idempotent success at 520.
            PERFORM public.chronicle_sensor_partitions_ensure(1);
            ASSERT (SELECT count(*) = n + 3 FROM pg_inherits WHERE inhparent = branch);
        END IF;
    END LOOP;
    BEGIN
        PERFORM public.chronicle_sensor_partitions_ensure(1);
        RAISE EXCEPTION 'Accepted 521 attached weeks';
    EXCEPTION WHEN raise_exception THEN
        IF SQLERRM <> 'Study 1 exceeds the 520-week partition limit' THEN RAISE; END IF;
    END;
    -- Simulate the next rollover at capacity, with the third target week missing.
    EXECUTE format('ALTER TABLE %s DETACH PARTITION public.%I', branch, last_week);
    EXECUTE format('ALTER TABLE public.%I RENAME TO fixture_detached_week', last_week);
    BEGIN
        PERFORM public.chronicle_sensor_partitions_ensure(1);
        RAISE EXCEPTION 'Created a 521st week';
    EXCEPTION WHEN raise_exception THEN
        IF SQLERRM <> 'Study 1 reached the 520-week partition limit' THEN RAISE; END IF;
    END;
    ASSERT to_regclass('public.' || last_week) IS NULL;
    ASSERT (SELECT count(*) = 520 FROM pg_inherits WHERE inhparent = branch);
END
$$;
ROLLBACK TO sensor_weeks;
SELECT 'Sensor week limits passed' AS result;
