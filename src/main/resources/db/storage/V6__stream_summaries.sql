CREATE TABLE public.stream_status (
    stream_id bigint PRIMARY KEY REFERENCES public.streams,
    first_stored_at timestamptz NOT NULL CHECK (isfinite(first_stored_at)),
    last_stored_at timestamptz NOT NULL CHECK (isfinite(last_stored_at)),
    first_recorded_at timestamptz NOT NULL CHECK (isfinite(first_recorded_at)),
    last_recorded_at timestamptz NOT NULL CHECK (isfinite(last_recorded_at)),
    records_total bigint NOT NULL CHECK (records_total > 0),
    last_upload_id bigint NOT NULL,
    CHECK (first_stored_at <= last_stored_at),
    CHECK (first_recorded_at <= last_recorded_at)
) USING tde_heap WITH (fillfactor=100);
CREATE TABLE public.stream_days (
    stream_id bigint REFERENCES public.streams,
    first_recorded_at timestamptz NOT NULL CHECK (isfinite(first_recorded_at)),
    last_recorded_at timestamptz NOT NULL CHECK (isfinite(last_recorded_at)),
    record_count bigint NOT NULL CHECK (record_count > 0),
    burst_count bigint NOT NULL CHECK (burst_count BETWEEN 0 AND record_count),
    non_finite_count bigint NOT NULL CHECK (non_finite_count BETWEEN 0 AND record_count),
    constant_burst_count bigint NOT NULL CHECK (constant_burst_count BETWEEN 0 AND burst_count),
    future_dated_count bigint NOT NULL CHECK (future_dated_count BETWEEN 0 AND record_count),
    before_cutoff_count bigint NOT NULL CHECK (before_cutoff_count >= 0),
    local_day date CHECK (isfinite(local_day)),
    max_gap_seconds integer NOT NULL CHECK (max_gap_seconds >= 0),
    max_clock_skew_seconds double precision NOT NULL CHECK (max_clock_skew_seconds >= 0),
    last_report_at timestamptz NOT NULL CHECK (isfinite(last_report_at)),
    PRIMARY KEY (stream_id, local_day),
    CHECK (first_recorded_at <= last_recorded_at)
) USING tde_heap WITH (fillfactor=100);

ALTER TABLE public.stream_status ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.stream_status FORCE ROW LEVEL SECURITY;
CREATE POLICY visible_status ON public.stream_status USING (stream_id IN (SELECT stream_id FROM public.streams));
ALTER TABLE public.stream_days ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.stream_days FORCE ROW LEVEL SECURITY;
CREATE POLICY visible_days ON public.stream_days USING (stream_id IN (SELECT stream_id FROM public.streams));
GRANT SELECT ON public.stream_status, public.stream_days TO chronicle_app;

-- A late burst can fill the day's largest gap. Bound the rescan by the full
-- range of device offsets and use the furthest end of all overlapping bursts.
CREATE FUNCTION public.chronicle_sensor_gap(p_stream bigint, p_day date)
RETURNS integer LANGUAGE sql STABLE SET search_path = pg_catalog, pg_temp AS $$
    SELECT greatest(0, floor(extract(epoch FROM max(burst_start - previous_end)))::integer)
    FROM (
        SELECT burst_start, max(burst_end) OVER (
            ORDER BY burst_start, capture_seq ROWS BETWEEN UNBOUNDED PRECEDING AND 1 PRECEDING
        ) AS previous_end
        FROM public.android_sensor_bursts
        WHERE stream_id = p_stream
          AND burst_start >= (p_day::timestamp AT TIME ZONE 'UTC') - interval '18 hours'
          AND burst_start < (p_day::timestamp AT TIME ZONE 'UTC') + interval '42 hours'
          AND ((burst_start AT TIME ZONE 'UTC') + make_interval(secs => offset_seconds))::date = p_day
    ) AS ordered
$$;
REVOKE ALL ON FUNCTION public.chronicle_sensor_gap(bigint, date) FROM PUBLIC;

-- The writer probes under these same locks and inserts only fresh captures.
-- An empty transition table (including ON CONFLICT DO NOTHING) changes nothing.
CREATE FUNCTION public.chronicle_sensor_summaries() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
    affected bigint[];
    rebuilding boolean := TG_OP <> 'INSERT';
BEGIN
    IF TG_OP = 'UPDATE' THEN
        affected := ARRAY(SELECT stream_id FROM changed UNION SELECT stream_id FROM previous);
    ELSE
        affected := ARRAY(SELECT DISTINCT stream_id FROM changed);
    END IF;
    IF cardinality(affected) = 0 THEN RETURN NULL; END IF;
    PERFORM pg_advisory_xact_lock(id) FROM unnest(affected) AS ids(id) ORDER BY id;

    IF rebuilding THEN
        DELETE FROM public.stream_days WHERE stream_id = ANY(affected);
        DELETE FROM public.stream_status WHERE stream_id = ANY(affected);
    ELSIF EXISTS (
        SELECT FROM changed c JOIN public.android_sensor_bursts b USING (study_key, stream_id, capture_seq)
        WHERE (b.burst_start, b.received_at) <> (c.burst_start, c.received_at)
    ) THEN
        RAISE unique_violation USING MESSAGE = 'Repeated sensor capture sequence';
    END IF;

    -- Removal or a cutoff trim may invalidate either watermark. Rebuild those
    -- streams from surviving keys. Ordinary appends read only this batch.
    WITH batch AS MATERIALIZED (
        SELECT stream_id, received_at, burst_start, burst_end, upload_id, reading_count,
               capture_seq, offset_seconds, quality_flags FROM changed WHERE NOT rebuilding
        UNION ALL
        SELECT stream_id, received_at, burst_start, burst_end, upload_id, reading_count,
               capture_seq, offset_seconds, quality_flags FROM public.android_sensor_bursts
        WHERE rebuilding AND stream_id = ANY(affected)
    ), status AS (
        INSERT INTO public.stream_status AS s
        SELECT stream_id, min(received_at), max(received_at), min(burst_start), max(burst_end),
               sum(reading_count), max(upload_id) FILTER (WHERE received_at = newest)
        FROM (
            SELECT *, max(received_at) OVER (PARTITION BY stream_id) AS newest FROM batch
        ) AS arrivals GROUP BY stream_id
        ON CONFLICT (stream_id) DO UPDATE SET
            first_stored_at = least(s.first_stored_at, excluded.first_stored_at),
            last_stored_at = greatest(s.last_stored_at, excluded.last_stored_at),
            first_recorded_at = least(s.first_recorded_at, excluded.first_recorded_at),
            last_recorded_at = greatest(s.last_recorded_at, excluded.last_recorded_at),
            records_total = s.records_total + excluded.records_total,
            last_upload_id = CASE WHEN (excluded.last_stored_at, excluded.last_upload_id)
                                     > (s.last_stored_at, s.last_upload_id)
                                  THEN excluded.last_upload_id ELSE s.last_upload_id END
    ), dated AS (
        SELECT *, ((burst_start AT TIME ZONE 'UTC') + make_interval(secs => offset_seconds))::date AS local_day
        FROM batch
    ), ordered AS (
        SELECT *, max(burst_end) OVER (
            PARTITION BY stream_id, local_day ORDER BY burst_start, capture_seq
            ROWS BETWEEN UNBOUNDED PRECEDING AND 1 PRECEDING
        ) AS previous_end FROM dated
    )
    -- Quality bits describe whole bursts. Assign a burst to its local start day.
    INSERT INTO public.stream_days AS d
    SELECT stream_id, min(burst_start), max(burst_end), sum(reading_count), count(*),
           count(*) FILTER (WHERE quality_flags & 1 <> 0),
           count(*) FILTER (WHERE quality_flags & 2 <> 0),
           count(*) FILTER (WHERE burst_start > received_at + interval '10 minutes'),
           count(*) FILTER (WHERE quality_flags & 4 <> 0), local_day,
           greatest(0, floor(extract(epoch FROM max(burst_start - previous_end)))::integer),
           greatest(0,extract(epoch FROM max(burst_start - received_at))), max(received_at)
    FROM ordered GROUP BY stream_id, local_day
    ON CONFLICT (stream_id, local_day) DO UPDATE SET
        first_recorded_at = least(d.first_recorded_at, excluded.first_recorded_at),
        last_recorded_at = greatest(d.last_recorded_at, excluded.last_recorded_at),
        record_count = d.record_count + excluded.record_count,
        burst_count = d.burst_count + excluded.burst_count,
        non_finite_count = d.non_finite_count + excluded.non_finite_count,
        constant_burst_count = d.constant_burst_count + excluded.constant_burst_count,
        future_dated_count = d.future_dated_count + excluded.future_dated_count,
        before_cutoff_count = d.before_cutoff_count + excluded.before_cutoff_count,
        last_report_at = greatest(d.last_report_at, excluded.last_report_at),
        max_clock_skew_seconds = greatest(d.max_clock_skew_seconds, excluded.max_clock_skew_seconds),
        max_gap_seconds = CASE WHEN excluded.first_recorded_at < d.last_recorded_at
            THEN public.chronicle_sensor_gap(d.stream_id, d.local_day)
            ELSE greatest(d.max_gap_seconds, excluded.max_gap_seconds,
                          floor(extract(epoch FROM excluded.first_recorded_at - d.last_recorded_at))::integer)
            END;
    RETURN NULL;
END
$$;
REVOKE ALL ON FUNCTION public.chronicle_sensor_summaries() FROM PUBLIC;

CREATE TRIGGER sensor_insert_summary AFTER INSERT ON public.android_sensor_bursts
    REFERENCING NEW TABLE AS changed FOR EACH STATEMENT EXECUTE FUNCTION public.chronicle_sensor_summaries();
CREATE TRIGGER sensor_delete_summary AFTER DELETE ON public.android_sensor_bursts
    REFERENCING OLD TABLE AS changed FOR EACH STATEMENT EXECUTE FUNCTION public.chronicle_sensor_summaries();
CREATE TRIGGER sensor_update_summary AFTER UPDATE ON public.android_sensor_bursts
    REFERENCING OLD TABLE AS previous NEW TABLE AS changed FOR EACH STATEMENT
    EXECUTE FUNCTION public.chronicle_sensor_summaries();
