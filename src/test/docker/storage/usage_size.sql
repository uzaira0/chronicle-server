-- Reproduce PostgresEventTables.CHRONICLE_USAGE_EVENTS and the six indexes surviving V13.
-- Only physical layout is compared. The isolated fixture has no server, audit log or backups.
CREATE TABLE usage_v17 (
    study_id varchar(36) NOT NULL, participant_id text NOT NULL,
    app_package_name text NOT NULL, activity_class text, interaction_type text NOT NULL, event_type integer NOT NULL,
    event_timestamp timestamptz NOT NULL, timezone text NOT NULL, username text NOT NULL, application_label text NOT NULL,
    uploaded_at timestamptz NOT NULL, client_event_id text, random_device_id uuid,
    usage_identity_version smallint, uncertain_reread boolean
) USING tde_heap;
CREATE INDEX ON usage_v17 (study_id, participant_id, activity_class);
CREATE INDEX ON usage_v17 (study_id, participant_id, event_timestamp);
CREATE INDEX ON usage_v17 (study_id, uploaded_at);
CREATE UNIQUE INDEX ON usage_v17 (study_id, participant_id, random_device_id, (client_event_id::uuid))
    WHERE usage_identity_version = 2;
CREATE UNIQUE INDEX ON usage_v17 (study_id, participant_id, random_device_id, client_event_id) NULLS NOT DISTINCT
    WHERE usage_identity_version IS NULL AND client_event_id IS NOT NULL;
CREATE UNIQUE INDEX ON usage_v17 (study_id, participant_id, random_device_id, app_package_name, activity_class,
    interaction_type, event_type, event_timestamp, timezone, username, application_label, uploaded_at) NULLS NOT DISTINCT
    WHERE usage_identity_version IS NULL;

SET plpgsql.check_asserts = on;
SET ROLE chronicle_app;
SET app.authorized_studies = '00000000-0000-0000-0000-000000000001';
-- Repeat the boundary receipt timestamp deliberately to preserve the index deduplication benchmark.
INSERT INTO public.uploads (received_at, device_id, settings_revision, decision_seq, records_sent, records_stored,
                           records_duplicate, records_rejected, body_bytes, wire_bytes, family, outcome)
SELECT received_at, device_id, settings_revision, decision_seq, 100000, 100000, 0, 0, 15000000, 10000000, family, outcome
FROM public.uploads WHERE upload_id = 2 AND family = 23
RETURNING upload_id AS usage_upload_id \gset

-- 100,000 ordered events, 100 packages, one stream. UUIDv7 prefix is the event's time in milliseconds.
INSERT INTO public.android_usage_events
SELECT to_timestamp(i), :usage_upload_id, (lpad(to_hex(i::bigint * 1000), 12, '0') || '70008000000000000000')::uuid,
       2, to_timestamp(i + 30), -10800, -10800, 1, 1, 0, 0, 1, 2, NULL, false,
       'org.example.package' || (i % 100), NULL, 'Example ' || (i % 100),
       'America/Santiago', CASE WHEN i % 2 = 0 THEN 'Activity Resumed' ELSE 'Move to Foreground' END
FROM generate_series(1,100000) i;
RESET ROLE;

INSERT INTO usage_v17
-- V17 kept the activity class and user label in the usage row; PG19 App Usage has neither.
SELECT s.study_id::text, s.participant_id, e.app_package_name, 'org.example.MainActivity', e.interaction_type,
       e.event_type, e.occurred_at, e.timezone, 'device', e.application_label, u.received_at, e.record_id::text,
       d.random_device_id, e.usage_identity_version, e.is_uncertain_reread
FROM public.android_usage_events e JOIN public.streams s USING (stream_id)
JOIN public.devices d USING (device_id) JOIN public.uploads u USING (upload_id, device_id)
WHERE u.family = 23
ORDER BY e.occurred_at;

DO $$
BEGIN
    ASSERT (SELECT count(*) FROM usage_v17) = 100002;
    ASSERT (SELECT count(*) FROM public.android_usage_events) = 100002;
    ASSERT (SELECT count(*) = 2 AND count(DISTINCT received_at) = 1
            FROM public.uploads WHERE family = 23 AND device_id = 1);
    ASSERT NOT EXISTS (
        SELECT FROM public.uploads u LEFT JOIN public.android_usage_events e USING (upload_id)
        WHERE u.family = 23 AND u.device_id = 1
        GROUP BY u.upload_id HAVING count(e.record_id) <> u.records_stored
    ), 'Usage receipt counts must match stored rows';
    ASSERT (SELECT count(DISTINCT interaction_type) FROM usage_v17 WHERE event_type = 1) = 2;
    ASSERT NOT EXISTS (
        SELECT FROM usage_v17 old
        WHERE old.study_id::uuid::text <> old.study_id OR NOT EXISTS (
            SELECT FROM public.streams s JOIN public.devices d USING (device_id)
            JOIN public.android_usage_events e USING (stream_id)
            JOIN public.uploads u USING (upload_id, device_id)
            WHERE s.study_id = old.study_id::uuid AND s.participant_id = old.participant_id
              AND d.random_device_id = old.random_device_id
              AND u.family = 23 AND u.received_at = old.uploaded_at
              AND e.record_id = old.client_event_id::uuid
              AND e.interaction_type = old.interaction_type AND e.event_type = old.event_type
              AND e.usage_identity_version IS NOT DISTINCT FROM old.usage_identity_version
              AND e.is_uncertain_reread IS NOT DISTINCT FROM old.uncertain_reread
        )
    ), 'V17 usage identity must survive the stream and device joins';
    ASSERT pg_tde_is_encrypted('usage_v17'::regclass);
    ASSERT pg_tde_is_encrypted('public.android_usage_events'::regclass);
END
$$;
SELECT tab, pg_table_size(tab) AS table_bytes, pg_indexes_size(tab) AS index_bytes,
       pg_total_relation_size(tab) AS total_bytes, round(pg_total_relation_size(tab)/100002.0, 2) AS bytes_per_event
FROM (VALUES ('usage_v17'::regclass), ('public.android_usage_events'::regclass)) AS sizes(tab);
