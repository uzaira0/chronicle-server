-- Negative sequences are reserved for conversion. Positions refer to the original untrimmed capture.
CREATE TABLE public.historical_sensor_samples (
    stream_id bigint NOT NULL,
    capture_seq bigint NOT NULL CHECK (capture_seq < 0),
    original_position integer NOT NULL CHECK (original_position BETWEEN 0 AND 31999),
    sample_id uuid NOT NULL UNIQUE,
    study_key integer NOT NULL,
    burst_start timestamptz NOT NULL,
    received_at timestamptz NOT NULL,
    source_row_id bigint NOT NULL UNIQUE CHECK (source_row_id > 0),
    PRIMARY KEY (stream_id, capture_seq, original_position),
    FOREIGN KEY (stream_id, burst_start, capture_seq, received_at, study_key)
        REFERENCES public.android_sensor_bursts ON DELETE CASCADE
) USING tde_heap;
ALTER TABLE public.historical_sensor_samples ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.historical_sensor_samples FORCE ROW LEVEL SECURITY;
CREATE POLICY visible_historical_samples ON public.historical_sensor_samples FOR SELECT TO chronicle_app USING (
    (stream_id, study_key) IN (SELECT stream_id, study_key FROM public.streams)
);
GRANT SELECT ON public.historical_sensor_samples TO chronicle_app;
-- DETACH checks referencing keys across studies, even for an empty leaf.
CREATE POLICY partition_references ON public.historical_sensor_samples FOR SELECT TO chronicle_maintenance USING (true);
GRANT SELECT (stream_id, burst_start, capture_seq, received_at, study_key)
    ON public.historical_sensor_samples TO chronicle_maintenance;
