-- Disposable V17 database, superuser, psql -X -v ON_ERROR_STOP=1 -f -.
-- Mount identity.sql and proposed-columns.tsv read-only under /preflight.
BEGIN;
SET LOCAL row_security = off;
CREATE TEMP TABLE proposal (
    current_table text, current_column text, current_type text, proposed_table text,
    proposed_column text, proposed_type text, action text, expected_finding text
);
\copy proposal FROM '/preflight/proposed-columns.tsv' WITH (FORMAT csv, HEADER MATCH, DELIMITER E'\t')

-- Exercise the exact SELECT on synthetic rows without committing the fixture.
\set profile `sed -n '/^WITH sources/,/^ORDER BY s.source;/p' /preflight/identity.sql`
CREATE TEMP VIEW identity_profile AS :profile;
CREATE TEMP TABLE baseline AS TABLE identity_profile;

SELECT gen_random_uuid() AS study, gen_random_uuid() AS candidate, gen_random_uuid() AS phone \gset
INSERT INTO public.studies (study_id, title) VALUES (:'study', 'Identity profile');
INSERT INTO public.candidates (candidate_id) VALUES (:'candidate');
INSERT INTO public.study_participants (study_id, participant_id, candidate_id, participation_status)
VALUES (:'study', 'fixture', :'candidate', 'ENROLLED');
INSERT INTO public.devices (study_id, random_device_id, participant_id, device_type, source_device)
VALUES (:'study', :'phone', 'fixture', 'Android', '{}');

INSERT INTO public.chronicle_usage_events (study_id, participant_id, app_package_name, interaction_type,
    event_type, event_timestamp, timezone, username, application_label, uploaded_at, client_event_id)
VALUES (:'study', 'fixture', 'example', 'Activity Resumed', 1, now(), 'UTC', '', 'Example', now(), NULL);

INSERT INTO public.battery_telemetry (study_id, participant_id, sample_id, sample_timestamp, timezone,
    level_percent, charging_state, random_device_id, device_type, producer_version)
SELECT :'study', 'fixture', id, '1970-01-01 00:00:00.001999+00', 'UTC', 42, 'CHARGING', device, platform, producer
FROM (VALUES
    ('legacy value', NULL::uuid, NULL, NULL),
    ('AAAAAAAA-0000-4000-8000-000000000000', gen_random_uuid(), 'unknown', NULL),
    ('00000000-0002-7000-8000-000000000000', :'phone'::uuid, 'Ios', 'build'),
    ('00000000-0001-7000-8000-000000000000', :'phone'::uuid, 'Android', 'build')
) AS samples(id, device, platform, producer);

INSERT INTO public.health_metrics (study_id, participant_id, event_id, sample_timestamp, timezone,
    metric_type, metric_value, unit, start_millis, end_millis)
VALUES (:'study', 'fixture', '00000000-0000-7000-8000-000000000000', now(), 'UTC', 'steps', 2, 'count', 0, 60000);

INSERT INTO public.android_sensor_data (study_id, participant_id, sample_id, sensor_type,
    sample_timestamp, timezone, random_device_id)
VALUES (:'study', 'fixture', '00000000-0000-7000-8000-000000000001', 'accelerometer', now(), 'UTC', :'phone');

CREATE TEMP TABLE results AS TABLE identity_profile;
DO $$
BEGIN
    IF (SELECT count(*) FROM results) <> 22 OR
       (SELECT sum(cardinality(preserved_columns)) FROM results) <> 34 OR EXISTS (
        SELECT current_table, current_column FROM proposal WHERE action = 'preserve-id'
        EXCEPT SELECT source, unnest(preserved_columns) FROM results
    ) THEN
        RAISE EXCEPTION 'Identity profile differs from the reviewed mappings';
    END IF;
    IF EXISTS (SELECT FROM results WHERE unresolved_rows <> unresolved_build
        OR unresolved_rows <> null_id + non_uuid_text + uuid_v4 + other_uuid + uuid_v7) THEN
        RAISE EXCEPTION 'Identity profile omitted rows';
    END IF;
    IF NOT EXISTS (
        SELECT FROM results r JOIN baseline b USING (source) WHERE source = 'battery_telemetry'
          AND r.unresolved_rows - b.unresolved_rows = 4 AND r.non_uuid_text - b.non_uuid_text = 1
          AND r.noncanonical_uuid_text - b.noncanonical_uuid_text = 1 AND r.uuid_v4 - b.uuid_v4 = 1
          AND r.uuid_v7 - b.uuid_v7 = 2 AND r.v7_wrong_time - b.v7_wrong_time = 1
          AND r.missing_device - b.missing_device = 1 AND r.unmatched_device - b.unmatched_device = 1
          AND r.missing_or_unknown_platform - b.missing_or_unknown_platform = 2
          AND r.ios_in_android_battery - b.ios_in_android_battery = 1
          AND r.device_type_conflict - b.device_type_conflict = 1
          AND r.missing_producer_version - b.missing_producer_version = 2
    ) OR NOT EXISTS (
        SELECT FROM results r JOIN baseline b USING (source) WHERE source = 'chronicle_usage_events'
          AND r.null_id - b.null_id = 1 AND r.missing_device - b.missing_device = 1
    ) OR NOT EXISTS (
        SELECT FROM results r JOIN baseline b USING (source) WHERE source = 'health_metrics'
          AND r.missing_device - b.missing_device = 1 AND r.uuid_v7 - b.uuid_v7 = 1
          AND r.v7_wrong_time = b.v7_wrong_time AND r.v7_unchecked = b.v7_unchecked
    ) OR NOT EXISTS (
        SELECT FROM results r JOIN baseline b USING (source) WHERE source = 'android_sensor_data'
          AND r.v7_unchecked - b.v7_unchecked = 1
    ) THEN
        RAISE EXCEPTION 'Unexpected identity or attribution counts';
    END IF;
END
$$;
ROLLBACK;
