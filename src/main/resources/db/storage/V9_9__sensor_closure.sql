-- Receipt weeks close before the backup snapshot. A clock reversal must not reopen them.
CREATE TABLE public.sensor_week_closure (
    singleton boolean PRIMARY KEY CHECK (singleton),
    closed_before timestamptz NOT NULL
) USING tde_heap;
INSERT INTO public.sensor_week_closure VALUES (true, '-infinity');
REVOKE ALL ON public.sensor_week_closure FROM PUBLIC, chronicle_app;

CREATE FUNCTION public.chronicle_close_sensor_weeks() RETURNS timestamptz
LANGUAGE plpgsql SET search_path = pg_catalog, pg_temp SET timezone = 'UTC' SET lock_timeout = '5s' AS $$
DECLARE
    boundary timestamptz := date_trunc('week', now() + interval '24 hours') - interval '24 hours';
BEGIN
    UPDATE public.sensor_week_closure SET closed_before = boundary WHERE closed_before < boundary;
    IF NOT EXISTS (SELECT FROM public.sensor_week_closure) THEN
        RAISE EXCEPTION 'Missing sensor week closure';
    END IF;
    RETURN boundary;
END
$$;
REVOKE ALL ON FUNCTION public.chronicle_close_sensor_weeks() FROM PUBLIC, chronicle_app;

CREATE FUNCTION public.chronicle_check_sensor_week() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
    boundary timestamptz;
BEGIN
    -- Keep admission and commit on the same side of the backup boundary.
    SELECT closed_before INTO STRICT boundary FROM public.sensor_week_closure FOR SHARE;
    IF EXISTS (SELECT FROM inserted WHERE received_at < boundary) THEN
        RAISE EXCEPTION 'Sensor receipt week already closed' USING ERRCODE = 'CH019';
    END IF;
    RETURN NULL;
END
$$;
REVOKE ALL ON FUNCTION public.chronicle_check_sensor_week() FROM PUBLIC;
CREATE TRIGGER sensor_check_week AFTER INSERT ON public.android_sensor_bursts
    REFERENCING NEW TABLE AS inserted FOR EACH STATEMENT EXECUTE FUNCTION public.chronicle_check_sensor_week();

-- A rollback into an unprepared week must not consume any of the 520 partition slots.
GRANT SELECT ON public.sensor_week_closure TO chronicle_maintenance;
CREATE OR REPLACE FUNCTION public.chronicle_sensor_partitions_ensure(p_study_key integer) RETURNS void
LANGUAGE plpgsql SECURITY DEFINER
SET search_path = pg_catalog, pg_temp
SET app.is_admin = 'false'
AS $$
BEGIN
    IF NOT EXISTS (SELECT FROM public.sensor_week_closure WHERE now() >= closed_before) THEN
        RAISE EXCEPTION 'Sensor receipt week already closed' USING ERRCODE = 'CH019';
    END IF;
    PERFORM public.chronicle_sensor_partitions_prepare(p_study_key, NULL);
END
$$;
