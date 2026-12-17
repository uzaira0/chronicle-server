GRANT USAGE, CREATE ON SCHEMA public TO chronicle_maintenance;
GRANT SELECT (study_id, study_key, settings) ON public.studies TO chronicle_maintenance;
GRANT SELECT ON public.sources TO chronicle_maintenance;
GRANT REFERENCES ON public.streams, public.time_zones, public.builds TO chronicle_maintenance;
ALTER TABLE public.android_sensor_bursts OWNER TO chronicle_maintenance;

-- Only the offline restore can select a receipt week outside the rolling window.
CREATE FUNCTION public.chronicle_sensor_partitions_prepare(p_study_key integer, p_received_at timestamptz) RETURNS void
LANGUAGE plpgsql SECURITY INVOKER
SET search_path = pg_catalog, public, pg_temp
SET lock_timeout = '2s'
SET timezone = 'UTC'
AS $$
DECLARE
    branch text := 'android_sensor_bursts_s' || p_study_key;
    parent regclass := 'public.android_sensor_bursts'::regclass;
    child regclass;
    target text;
    bounds text;
    enabled boolean;
    week_count integer;
    week_limit constant integer := 520;
    weeks constant integer := CASE WHEN p_received_at IS NULL THEN 3 ELSE 1 END;
    sunday timestamptz := date_trunc('week', coalesce(p_received_at, now()) + interval '24 hours', 'UTC')
                          - interval '24 hours';
    tuning text[] := ARRAY['autovacuum_freeze_min_age=0', 'autovacuum_vacuum_insert_scale_factor=0.02'];
BEGIN
    IF NOT isfinite(p_received_at) THEN
        RAISE invalid_parameter_value USING MESSAGE = 'Expected a finite receipt timestamp';
    END IF;
    SELECT EXISTS (
        SELECT FROM public.sources s WHERE s.is_active AND s.is_sensor
        AND st.settings #> ARRAY['DataCollection','android','sources',s.name,'enabled'] = 'true'::jsonb
    ) INTO enabled FROM public.studies st WHERE st.study_key = p_study_key;
    IF NOT FOUND THEN
        RAISE insufficient_privilege USING MESSAGE = 'Study unavailable';
    END IF;
    PERFORM pg_advisory_xact_lock(83411, p_study_key);
    -- A study that has stopped collecting may still receive older captures.
    IF p_received_at IS NULL AND NOT enabled AND to_regclass('public.' || branch) IS NULL THEN RETURN; END IF;
    FOR n IN 0..weeks LOOP
        IF n = 0 THEN
            target := branch;
            bounds := format('FOR VALUES IN (%s)', p_study_key);
        ELSE
            target := branch || '_' || to_char(sunday + interval '24 hours', 'IYYY"w"IW');
            bounds := format('FOR VALUES FROM (%L) TO (%L)', sunday, sunday + interval '168 hours');
            sunday := sunday + interval '168 hours';
        END IF;
        child := to_regclass('public.' || target);
        IF child IS NULL THEN
            IF n > 0 THEN
                IF week_count >= week_limit THEN
                    RAISE EXCEPTION 'Study % reached the %-week partition limit', p_study_key, week_limit;
                END IF;
                week_count := week_count + 1;
            END IF;
            -- On pg_tde 2.3 the first ATTACH can build unencrypted indexes. Build them on the leaf first.
            EXECUTE format('CREATE TABLE public.%I (LIKE public.android_sensor_bursts
                INCLUDING DEFAULTS INCLUDING CONSTRAINTS %s) %s', target,
                CASE WHEN n > 0 THEN 'INCLUDING INDEXES' ELSE '' END,
                CASE WHEN n = 0 THEN 'PARTITION BY RANGE (received_at)'
                     ELSE 'USING tde_heap WITH (fillfactor=100, autovacuum_freeze_min_age=0,
                         toast.autovacuum_freeze_min_age=0, autovacuum_vacuum_insert_scale_factor=0.02,
                         toast.autovacuum_vacuum_insert_scale_factor=0.02)' END);
            EXECUTE format('ALTER TABLE public.%I ENABLE ROW LEVEL SECURITY', target);
            EXECUTE format('ALTER TABLE public.%I FORCE ROW LEVEL SECURITY', target);
            EXECUTE format('REVOKE ALL ON public.%I FROM PUBLIC, chronicle_app', target);
            -- A restored branch must still accept future weeks from the maintenance role.
            IF current_user <> 'chronicle_maintenance' THEN
                EXECUTE format('ALTER TABLE public.%I OWNER TO chronicle_maintenance', target);
            END IF;
            EXECUTE format('ALTER TABLE %s ATTACH PARTITION public.%I %s', parent, target, bounds);
            child := to_regclass('public.' || target);
        END IF;
        IF NOT EXISTS (
            SELECT FROM pg_inherits i JOIN pg_class c ON c.oid = i.inhrelid
            WHERE i.inhparent = parent AND c.oid = child AND NOT i.inhdetachpending
            AND pg_get_expr(c.relpartbound, c.oid) = bounds
            AND c.relrowsecurity AND c.relforcerowsecurity
        ) THEN
            RAISE EXCEPTION 'Unexpected partition or bounds for %', target;
        END IF;
        IF n = 0 THEN
            parent := child;
            SELECT count(*) INTO week_count FROM pg_inherits WHERE inhparent = parent;
            IF week_count > week_limit THEN
                RAISE EXCEPTION 'Study % exceeds the %-week partition limit', p_study_key, week_limit;
            END IF;
        ELSIF NOT EXISTS (
            SELECT FROM pg_class c JOIN pg_class t ON t.oid = c.reltoastrelid
            JOIN pg_index idx ON idx.indrelid = t.oid AND idx.indisvalid
            WHERE c.oid = child AND c.reloptions @> tuning AND t.reloptions @> tuning
            AND 'fillfactor=100' = ANY(c.reloptions)
            AND public.pg_tde_is_encrypted(c.oid) AND public.pg_tde_is_encrypted(t.oid)
            AND public.pg_tde_is_encrypted(idx.indexrelid)
            AND NOT EXISTS (
                SELECT FROM pg_index ix WHERE ix.indrelid = c.oid
                AND (NOT ix.indisvalid OR public.pg_tde_is_encrypted(ix.indexrelid) IS DISTINCT FROM true)
            )
        ) THEN
            RAISE EXCEPTION 'Unexpected encryption or storage settings for %', target;
        END IF;
    END LOOP;
    IF week_count >= week_limit * 4 / 5 THEN
        RAISE WARNING 'Study % has % of % weekly sensor partitions', p_study_key, week_count, week_limit;
    END IF;
END
$$;
ALTER FUNCTION public.chronicle_sensor_partitions_prepare(integer, timestamptz) OWNER TO chronicle_maintenance;
REVOKE ALL ON FUNCTION public.chronicle_sensor_partitions_prepare(integer, timestamptz) FROM PUBLIC, chronicle_app;

-- The application can only maintain its authorized studies and the current window.
CREATE FUNCTION public.chronicle_sensor_partitions_ensure(p_study_key integer) RETURNS void
LANGUAGE sql SECURITY DEFINER
SET search_path = pg_catalog, pg_temp
SET app.is_admin = 'false'
AS $$
    SELECT public.chronicle_sensor_partitions_prepare(p_study_key, NULL)
$$;
ALTER FUNCTION public.chronicle_sensor_partitions_ensure(integer) OWNER TO chronicle_maintenance;
REVOKE ALL ON FUNCTION public.chronicle_sensor_partitions_ensure(integer) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.chronicle_sensor_partitions_ensure(integer) TO chronicle_app;
