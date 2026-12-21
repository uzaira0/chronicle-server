CREATE TABLE public.uploads (
    received_at timestamptz NOT NULL CHECK (isfinite(received_at)),
    upload_id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    device_id integer NOT NULL REFERENCES public.devices (device_id),
    settings_revision integer,
    decision_seq bigint,
    records_sent integer NOT NULL CHECK (records_sent >= 0),
    records_stored integer NOT NULL CHECK (records_stored >= 0),
    records_duplicate integer NOT NULL CHECK (records_duplicate >= 0),
    records_rejected integer NOT NULL CHECK (records_rejected >= 0),
    body_bytes integer NOT NULL CHECK (body_bytes >= 0),
    wire_bytes integer NOT NULL CHECK (wire_bytes >= 0),
    family smallint NOT NULL,
    outcome smallint NOT NULL,
    CHECK ((settings_revision IS NULL) = (decision_seq IS NULL)),
    CHECK (records_sent = records_stored::bigint + records_duplicate + records_rejected)
) USING tde_heap;
CREATE INDEX ON public.uploads (device_id, received_at);
ALTER TABLE public.uploads ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.uploads FORCE ROW LEVEL SECURITY;
CREATE POLICY visible_uploads ON public.uploads USING (
    device_id IN (SELECT device_id FROM public.devices)
    AND family IN (SELECT code FROM public.code_values WHERE code_list = 'UploadFamily')
);
GRANT SELECT, INSERT ON public.uploads TO chronicle_app;

-- Keep the captured strings inline. A lookup by package alone would merge distinct observations.
CREATE TABLE public.android_usage_events (
    occurred_at timestamptz NOT NULL CHECK (isfinite(occurred_at)),
    upload_id bigint NOT NULL,
    record_id uuid NOT NULL,
    stream_id bigint NOT NULL REFERENCES public.streams,
    recorded_at timestamptz NOT NULL CHECK (isfinite(recorded_at)),
    offset_seconds integer NOT NULL CHECK (offset_seconds BETWEEN -64800 AND 64800),
    recorded_offset_seconds integer NOT NULL CHECK (recorded_offset_seconds BETWEEN -64800 AND 64800),
    event_type integer NOT NULL,
    build_id integer NOT NULL REFERENCES public.builds,
    occurred_ns smallint NOT NULL CHECK (occurred_ns BETWEEN 0 AND 999),
    recorded_ns smallint NOT NULL CHECK (recorded_ns BETWEEN 0 AND 999),
    zone_provenance smallint NOT NULL CHECK (zone_provenance IN (1, 2, 3)),
    usage_identity_version smallint DEFAULT 2,
    -- Standby Bucket Changed (type 11) keeps the bucket; every other type leaves it empty.
    standby_bucket integer CHECK (standby_bucket IS NULL OR event_type = 11),
    is_uncertain_reread boolean,
    CHECK ((usage_identity_version IS NULL AND is_uncertain_reread IS NULL AND zone_provenance = 3)
        OR (usage_identity_version IS NOT NULL AND usage_identity_version = 2 AND is_uncertain_reread IS NOT NULL)),
    app_package_name text NOT NULL,
    -- App Usage alone: the activity class is In-App Sections and the user label Shared Device Use, each in its
    -- own table. Foreground service rows (19, 20) keep their service class.
    service_class text CHECK (service_class IS NULL OR event_type IN (19, 20)),
    application_label text NOT NULL,
    timezone text NOT NULL,
    interaction_type text NOT NULL,
    PRIMARY KEY (stream_id, record_id),
    CHECK ((uuid_extract_version(record_id) = 7 AND
            uuid_extract_timestamp(record_id) = greatest(timestamptz '1970-01-01 00:00:00+00',
                                                         date_trunc('milliseconds', occurred_at))) IS TRUE)
) USING tde_heap WITH (fillfactor=100, autovacuum_vacuum_insert_scale_factor=0.02,
    toast.autovacuum_vacuum_insert_scale_factor=0.02, autovacuum_vacuum_scale_factor=0.05);
ALTER TABLE public.android_usage_events
    ALTER COLUMN app_package_name SET STATISTICS 0,
    ALTER COLUMN service_class SET STATISTICS 0,
    ALTER COLUMN application_label SET STATISTICS 0,
    ALTER COLUMN timezone SET STATISTICS 0;
ALTER TABLE public.android_usage_events ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.android_usage_events FORCE ROW LEVEL SECURITY;
CREATE POLICY visible_usage_streams ON public.android_usage_events USING (
    stream_id IN (
        SELECT stream_id FROM public.streams JOIN public.sources USING (source_id)
        WHERE name = 'android_usage_events'
    )
);
GRANT SELECT, INSERT ON public.android_usage_events TO chronicle_app;

-- Streams and uploads are append-only for the writer. Check each pair once under its RLS policies.
CREATE FUNCTION public.chronicle_check_usage_uploads() RETURNS trigger
LANGUAGE plpgsql SECURITY INVOKER SET search_path = pg_catalog, pg_temp AS $$
BEGIN
    IF EXISTS (
        SELECT FROM (SELECT DISTINCT stream_id, upload_id FROM inserted_usage) batch
        WHERE NOT EXISTS (
            SELECT FROM public.streams s JOIN public.uploads u USING (device_id)
            WHERE s.stream_id = batch.stream_id AND u.upload_id = batch.upload_id
              AND u.family = 23 -- UploadFamily.android-usage-events
        )
    ) THEN
        RAISE foreign_key_violation USING MESSAGE = 'Invalid Android usage upload for stream';
    END IF;
    RETURN NULL;
END
$$;
REVOKE ALL ON FUNCTION public.chronicle_check_usage_uploads() FROM PUBLIC;
CREATE TRIGGER check_usage_uploads AFTER INSERT ON public.android_usage_events
    REFERENCING NEW TABLE AS inserted_usage FOR EACH STATEMENT
    EXECUTE FUNCTION public.chronicle_check_usage_uploads();
