-- Released clients keep their original retry keys. Native UUIDv7 records need no alias.
CREATE TABLE public.client_record_ids (
    stream_id bigint NOT NULL REFERENCES public.streams ON DELETE CASCADE,
    client_id text COLLATE "C" NOT NULL,
    record_id uuid NOT NULL,
    PRIMARY KEY (stream_id, client_id),
    UNIQUE (stream_id, record_id)
) USING tde_heap;
ALTER TABLE public.client_record_ids ALTER COLUMN client_id SET STATISTICS 0;
ALTER TABLE public.client_record_ids ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.client_record_ids FORCE ROW LEVEL SECURITY;
CREATE POLICY visible_client_ids ON public.client_record_ids USING (
    stream_id IN (SELECT stream_id FROM public.streams)
);
GRANT SELECT, INSERT ON public.client_record_ids TO chronicle_app;

-- Negative sequences reserve a disjoint range for JSON clients. Historical imports use -legacy_row_id.
CREATE TABLE public.client_sensor_ids (
    stream_id bigint NOT NULL REFERENCES public.streams ON DELETE CASCADE,
    capture_seq bigint NOT NULL CHECK (capture_seq < 0),
    sample_id uuid NOT NULL,
    original_position integer NOT NULL CHECK (original_position BETWEEN 0 AND 31999),
    PRIMARY KEY (stream_id, sample_id),
    UNIQUE (stream_id, capture_seq, original_position)
) USING tde_heap;
CREATE SEQUENCE public.client_sensor_seq AS bigint MINVALUE -9223372036854775808 MAXVALUE -4611686018427387905 START -9223372036854775808;
ALTER SEQUENCE public.client_sensor_seq OWNED BY public.client_sensor_ids.capture_seq;
GRANT USAGE ON SEQUENCE public.client_sensor_seq TO chronicle_app;
ALTER TABLE public.client_sensor_ids ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.client_sensor_ids FORCE ROW LEVEL SECURITY;
CREATE POLICY visible_client_sensor_ids ON public.client_sensor_ids USING (
    stream_id IN (SELECT stream_id FROM public.streams JOIN public.sources USING (source_id) WHERE is_sensor)
);
GRANT SELECT, INSERT ON public.client_sensor_ids TO chronicle_app;
-- A schema-2 retry completes a previously accepted schema-1 capture.
GRANT UPDATE (first_pickup_at, first_pickup_ns, first_pickup_offset_seconds,
    longest_activity_start_at, longest_activity_start_ns, longest_activity_start_offset_seconds,
    longest_activity_end_at, longest_activity_end_ns, longest_activity_end_offset_seconds,
    screen_time_updated_at, screen_time_updated_ns, screen_time_updated_offset_seconds,
    pickups_without_app_count, device_model) ON public.ios_screen_time_captures TO chronicle_app;

-- A higher cumulative count may refresh only the diagnostic details, never identity or receipt.
GRANT UPDATE (occurrence_count, http_status, error_type) ON public.upload_diagnostics TO chronicle_app;

-- V17 CHECK lists in their original order. Shared by conversion and released Android clients.
INSERT INTO public.code_values (code_list, code, name)
SELECT list, n, name FROM (VALUES
    ('V17DiagnosticModule', ARRAY['USAGE_LIFECYCLE','BATTERY','DEVICE_TELEMETRY','SENSOR','APP_RUNTIME',
        'INTERACTION','AUDIO_ACTIVITY','AUDIO_CONTENT','NOTIFICATION','SLEEP','ACTIVITY_RECOGNITION',
        'HEALTH','CONNECTIVITY','APP_NETWORK','DEVICE_SETTINGS','LOCAL_STORE','SHARED_DEVICE_USE']),
    ('V17DiagnosticIssue', ARRAY['DESTINATION_MISSING','DESTINATION_IDENTITY_MISMATCH',
        'DESTINATION_SOURCE_DEVICE_MISSING','DESTINATION_SETUP_INCOMPLETE','DESTINATION_DISABLED',
        'DESTINATION_NONCANONICAL','DESTINATION_CREDENTIAL_INCOMPLETE','HTTP_SERVER_ERROR','HTTP_CLIENT_ERROR',
        'TIMEOUT','DNS_FAILURE','TLS_FAILURE','CONNECTION_FAILURE','UPLOAD_FAILURE','APP_CRASH',
        'APP_CRASH_NATIVE','APP_ANR','SAMPLE_QUARANTINED','LOCAL_BUFFER_OVERFLOW','LOCAL_REQUEUE_OVERFLOW',
        'LOCAL_WRITE_FAILED','LOCAL_SHUTDOWN_DROPPED','COLLECTION_GATE_DROPPED','MODULE_POLICY_ERASED',
        'DIRECT_BOOT_CAPACITY_DROPPED','DIRECT_BOOT_CORRUPT_RECORD','COLLECTION_PAUSED_STORAGE',
        'COLLECTION_ACCESS_MISSING','UNRECOGNIZED_ISSUE','PROCESS_EXIT','CHRONICLE_UPDATED','USAGE_LOG_READ',
        'CHRONICLE_STANDBY_BUCKET','CHRONICLE_BACKGROUND_RESTRICTION','SHARED_DEVICE_PROMPT']),
    ('V17DiagnosticHold', ARRAY['ORIGINAL_AUTHORIZATION_MISSING','CAPTURE_CLOCK_DISPUTED','SERVER_REFUSED_CAPTURE'])
) AS lists(list, names) CROSS JOIN LATERAL unnest(names) WITH ORDINALITY AS codes(name, ordinal)
-- Issue code 30 is the coverage gap V9_6 assigns. Names after the original 29 issues skip it.
CROSS JOIN LATERAL (SELECT CASE WHEN list = 'V17DiagnosticIssue' AND ordinal >= 30 THEN ordinal + 1
                                ELSE ordinal END AS n) AS numbered;
