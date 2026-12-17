-- Isolated storage fixture or restored V17 controls. Requires existing study policies.
ALTER TABLE public.studies
    ADD COLUMN study_key integer GENERATED ALWAYS AS IDENTITY UNIQUE,
    ADD UNIQUE (study_id, study_key);
ALTER TABLE public.devices
    ADD COLUMN device_id integer GENERATED ALWAYS AS IDENTITY UNIQUE,
    ADD UNIQUE (study_id, participant_id, device_id);

GRANT SELECT (study_id, study_key) ON public.studies TO chronicle_app;
GRANT SELECT (study_id, participant_id, random_device_id, device_id) ON public.devices TO chronicle_app;
GRANT SELECT (study_id, participant_id) ON public.study_participants TO chronicle_app;

CREATE TABLE public.sources (
    source_id smallint PRIMARY KEY CHECK (source_id > 0),
    name text COLLATE "C" UNIQUE NOT NULL,
    is_active boolean NOT NULL,
    is_sensor boolean NOT NULL
) USING tde_heap;
CREATE TABLE public.code_values (
    code_list text COLLATE "C" NOT NULL,
    code smallint CHECK (code > 0),
    name text COLLATE "C" NOT NULL,
    PRIMARY KEY (code_list, code),
    UNIQUE (code_list, name)
) USING tde_heap;
CREATE TABLE public.time_zones (
    zone_id integer GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    name text COLLATE "C" UNIQUE NOT NULL CHECK (name <> '')
) USING tde_heap;
CREATE TABLE public.builds (
    build_id integer GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    platform text NOT NULL CHECK (platform IN ('android', 'ios')),
    distribution text NOT NULL,
    version text NOT NULL,
    build_number text NOT NULL,
    UNIQUE (platform, distribution, version, build_number)
) USING tde_heap;
CREATE TABLE public.streams (
    stream_id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    study_id uuid NOT NULL,
    study_key integer NOT NULL,
    participant_id text NOT NULL,
    device_id integer NOT NULL,
    source_id smallint NOT NULL REFERENCES public.sources,
    UNIQUE (device_id, source_id),
    UNIQUE (stream_id, study_key),
    FOREIGN KEY (study_id, study_key) REFERENCES public.studies (study_id, study_key),
    FOREIGN KEY (study_id, participant_id) REFERENCES public.study_participants (study_id, participant_id),
    FOREIGN KEY (study_id, participant_id, device_id)
        REFERENCES public.devices (study_id, participant_id, device_id)
) USING tde_heap;
CREATE INDEX ON public.streams (study_id, participant_id);
ALTER TABLE public.streams ALTER COLUMN participant_id SET STATISTICS 0;
ALTER TABLE public.streams ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.streams FORCE ROW LEVEL SECURITY;
CREATE POLICY visible_streams ON public.streams USING (
    study_id IN (SELECT study_id FROM public.studies)
    AND device_id IN (SELECT device_id FROM public.devices)
    AND (study_id, participant_id) IN (SELECT study_id, participant_id FROM public.study_participants)
);
GRANT SELECT ON public.sources, public.code_values, public.time_zones, public.builds TO chronicle_app;
GRANT INSERT ON public.time_zones, public.builds TO chronicle_app;
GRANT SELECT, INSERT ON public.streams TO chronicle_app;

CREATE TABLE public.android_sensor_bursts (
    received_at timestamptz NOT NULL CHECK (isfinite(received_at)),
    burst_start timestamptz NOT NULL CHECK (isfinite(burst_start)),
    burst_end timestamptz NOT NULL,
    upload_id bigint NOT NULL,
    stream_id bigint NOT NULL,
    capture_seq bigint NOT NULL,
    zone_id integer NOT NULL REFERENCES public.time_zones,
    offset_seconds integer NOT NULL CHECK (offset_seconds BETWEEN -64800 AND 64800),
    build_id integer NOT NULL REFERENCES public.builds,
    study_key integer NOT NULL,
    reading_count smallint NOT NULL CHECK (reading_count BETWEEN 1 AND 32000),
    value_count smallint NOT NULL CHECK (value_count BETWEEN 1 AND 16),
    codec smallint NOT NULL CHECK (codec IN (1, 2)),
    quality_flags smallint NOT NULL DEFAULT 0 CHECK (quality_flags BETWEEN 0 AND 7),
    payload bytea NOT NULL CHECK (octet_length(payload) > 0),
    CHECK (burst_end BETWEEN burst_start AND burst_start + interval '30 seconds'),
    FOREIGN KEY (stream_id, study_key) REFERENCES public.streams (stream_id, study_key),
    PRIMARY KEY (stream_id, burst_start, capture_seq, received_at, study_key)
) PARTITION BY LIST (study_key);
-- A retry may arrive in a different week. The writer must serialize on the stream before probing.
CREATE INDEX ON public.android_sensor_bursts (stream_id, capture_seq);
ALTER TABLE public.android_sensor_bursts ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.android_sensor_bursts FORCE ROW LEVEL SECURITY;
CREATE POLICY visible_sensor_streams ON public.android_sensor_bursts USING (
    (stream_id, study_key) IN (
        SELECT stream_id, study_key FROM public.streams JOIN public.sources USING (source_id) WHERE is_sensor
    )
);
GRANT SELECT, INSERT ON public.android_sensor_bursts TO chronicle_app;
