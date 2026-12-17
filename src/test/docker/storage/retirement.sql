-- Run as the disposable V17 bootstrap superuser, with /preflight mounted read-only.
\set ON_ERROR_STOP on
BEGIN;
DO $$
BEGIN
    IF current_database() <> 'chronicle_migration_test' THEN
        RAISE EXCEPTION 'Only the disposable Flyway corpus database is supported';
    END IF;
END $$;
\set preflight_sql `cat /preflight/retirement.sql`
CREATE TEMP VIEW retirement_counts WITH (security_invoker = true) AS :preflight_sql;

CREATE FUNCTION pg_temp.expect_retirement(condition boolean, scenario text) RETURNS void
LANGUAGE plpgsql AS $$
BEGIN
    IF condition IS NOT TRUE THEN
        RAISE EXCEPTION 'Retirement preflight failed for %', scenario;
    END IF;
END $$;

SELECT pg_temp.expect_retirement((SELECT data_ready FROM retirement_counts), 'initial V17 data');
-- Compare the entire retirement inventory with the bootstrapped relations.
CREATE TEMP TABLE proposal (
    current_table text, current_column text, current_type text, proposed_table text,
    proposed_column text, proposed_type text, action text, expected_finding text
);
\copy proposal FROM '/preflight/proposed-columns.tsv' WITH (FORMAT csv, HEADER MATCH, DELIMITER E'\t')
WITH expected AS (
    SELECT current_table, current_column FROM proposal WHERE expected_finding = 'retirement gate'
), actual AS (
    SELECT table_name AS current_table, column_name AS current_column FROM information_schema.columns
    WHERE table_schema = 'public' AND (table_name IN ('audit_buffer', 'upload_buffer', 'base_long_ids',
        'chronicle_usage_stats', 'id_gen') OR (table_name, column_name) = ('webhook_deliveries', 'response_body'))
)
SELECT pg_temp.expect_retirement(count(*) = 38 AND count(expected.current_column) = 38
                                AND count(actual.current_column) = 38, 'all 38 retirement columns')
FROM expected FULL JOIN actual USING (current_table, current_column);

-- The test view itself reads response_body and contributes one dependency.
SELECT pg_temp.expect_retirement((SELECT NOT retirement_ready AND NOT writers_fenced
    AND cardinality(service_consumers) = 5 AND response_dependencies = 1 FROM retirement_counts),
    'clean V17 still has active service consumers');
SAVEPOINT isolated;
LOCK TABLE public.audit_buffer, public.upload_buffer, public.base_long_ids, public.chronicle_usage_stats,
           public.webhook_deliveries IN SHARE MODE;
SELECT pg_temp.expect_retirement((SELECT NOT writers_fenced FROM retirement_counts), 'missing generator lock');
LOCK TABLE public.id_gen IN SHARE MODE;
SELECT pg_temp.expect_retirement((SELECT writers_fenced AND NOT retirement_ready FROM retirement_counts),
                                 'fencing alone does not retire consumers');
CREATE TEMP VIEW response_consumer AS SELECT response_body FROM public.webhook_deliveries;
SELECT pg_temp.expect_retirement((SELECT response_dependencies = 2 FROM retirement_counts),
                                 'dependent reader of response_body');
CREATE FUNCTION pg_temp.delivery_body() RETURNS text LANGUAGE plpgsql AS $$
BEGIN
    RETURN (SELECT response_body FROM public.webhook_deliveries LIMIT 1);
END $$;
SELECT pg_temp.expect_retirement((SELECT response_dependencies = 3 FROM retirement_counts),
                                 'reader in a PL/pgSQL body');
ROLLBACK TO isolated;

-- The application success path forwards all 15 fields atomically, including on identical replay.
SAVEPOINT forwarded;
SELECT gen_random_uuid() AS event, gen_random_uuid() AS principal, gen_random_uuid() AS study,
       gen_random_uuid() AS organization \gset
SET LOCAL ROLE chronicle_app;
INSERT INTO public.audit_buffer (acl_key, id, principal_type, principal_id, audit_event_type, study_id,
    organization_id, description, data, event_timestamp, event_id, client_ip_ref, user_agent, request_path, request_method)
SELECT '00', :'principal', 'test', 'fixture', 'event', :'study', :'organization', 'description',
       '{"key":"value"}', now(), :'event', 'client', 'agent', '/fixture', 'POST' FROM generate_series(1,2);
RESET ROLE;
SELECT pg_temp.expect_retirement(count(*) = 1 AND bool_and(
    (acl_key, id, principal_type, principal_id, audit_event_type, study_id, organization_id, description,
     data, event_timestamp, client_ip_ref, user_agent, request_path, request_method) IS NOT DISTINCT FROM
    ('00', :'principal', 'test', 'fixture', 'event', :'study', :'organization', 'description',
     '{"key":"value"}', now(), 'client', 'agent', '/fixture', 'POST'))
    AND NOT EXISTS (SELECT FROM public.audit_buffer), 'audit redirect and replay')
FROM public.audit WHERE event_id = :'event';
ROLLBACK TO forwarded;
SELECT pg_temp.expect_retirement(NOT EXISTS (SELECT FROM public.audit WHERE event_id = :'event'),
                                 'audit rollback with owning mutation');

DELETE FROM public.id_gen;
SELECT pg_temp.expect_retirement((SELECT data_ready AND id_gen_rows = 0 FROM retirement_counts), 'empty');

-- Reproduce a residual legacy audit row before forwarding, and a standalone delivery.
SET LOCAL session_replication_role = replica;
SAVEPOINT clean;
INSERT INTO public.audit_buffer (acl_key, id, principal_type, principal_id, audit_event_type,
                                 study_id, organization_id, description, data, event_timestamp, event_id)
VALUES ('00', gen_random_uuid(), 'test', 'test', 'test', gen_random_uuid(), gen_random_uuid(),
        'test', '{}', now(), gen_random_uuid());
SELECT pg_temp.expect_retirement((SELECT NOT data_ready AND audit_buffer_rows = 1
                                 FROM retirement_counts), 'audit residual');
GRANT SELECT ON retirement_counts, public.audit_buffer, public.upload_buffer, public.base_long_ids,
                public.chronicle_usage_stats, public.webhook_deliveries, public.id_gen TO chronicle_app;
SET LOCAL ROLE chronicle_app;
SELECT pg_temp.expect_retirement((SELECT NOT data_ready AND NOT privileged AND restricted_sources > 0
                                        AND audit_buffer_rows IS NULL FROM retirement_counts)
                                 AND (SELECT count(*) = 0 FROM public.audit_buffer), 'hidden audit row');
ROLLBACK TO clean;

INSERT INTO public.upload_buffer (study_id, participant_id, data, upload_type, random_device_id, enqueue_order)
OVERRIDING SYSTEM VALUE VALUES (gen_random_uuid(), 'test', '{}', 'AndroidSensorRejected', gen_random_uuid(), 1);
SELECT pg_temp.expect_retirement((SELECT NOT data_ready AND upload_buffer_rows = 1
                                        AND quarantined_upload_rows = 1 FROM retirement_counts), 'quarantine only');
UPDATE public.upload_buffer SET upload_type = 'AndroidSensor';
SELECT pg_temp.expect_retirement((SELECT NOT data_ready AND upload_buffer_rows = 1
                                        AND quarantined_upload_rows = 0 FROM retirement_counts), 'accepted upload');
ROLLBACK TO clean;

INSERT INTO public.base_long_ids (scope, base) VALUES ('test', 0);
SELECT pg_temp.expect_retirement((SELECT NOT data_ready AND base_long_ids_rows = 1
                                 FROM retirement_counts), 'allocated base');
ROLLBACK TO clean;
INSERT INTO public.chronicle_usage_stats (study_id, participant_id, app_package_name, interaction_type,
                                          start_time, end_time, duration, event_timestamp, timezone, application_label)
VALUES (gen_random_uuid(), 'test', 'test', 'test', now(), now(), 0, now(), 'UTC', 'test');
SELECT pg_temp.expect_retirement((SELECT NOT data_ready AND usage_stats_rows = 1
                                 FROM retirement_counts), 'usage stats');
ROLLBACK TO clean;

INSERT INTO public.webhook_deliveries (webhook_id, study_id, event_type, delivery_state)
VALUES (gen_random_uuid(), gen_random_uuid(), 'DATA_SUBMITTED', 'PENDING');
SELECT pg_temp.expect_retirement((SELECT data_ready FROM retirement_counts), 'NULL response');
UPDATE public.webhook_deliveries SET response_body = '' WHERE event_type = 'DATA_SUBMITTED';
SELECT pg_temp.expect_retirement((SELECT NOT data_ready AND nonnull_response_bodies = 1
                                 FROM retirement_counts), 'empty string response');
ROLLBACK TO clean;

INSERT INTO public.id_gen (partition_index, msb, lsb)
SELECT i, 0, '-9223372036854775808'::bigint FROM generate_series(0, 65535) AS i;
SELECT pg_temp.expect_retirement((SELECT data_ready AND original_seed_partitions = 65536
                                 FROM retirement_counts), 'all original seeds');
UPDATE public.id_gen SET lsb = lsb + 1 WHERE partition_index = 0;
SELECT pg_temp.expect_retirement((SELECT NOT data_ready FROM retirement_counts), 'advanced lsb');
UPDATE public.id_gen SET msb = 1, lsb = lsb - 1 WHERE partition_index = 0;
SELECT pg_temp.expect_retirement((SELECT NOT data_ready FROM retirement_counts), 'advanced msb');
UPDATE public.id_gen SET msb = 0, partition_index = 65536 WHERE partition_index = 0;
SELECT pg_temp.expect_retirement((SELECT NOT data_ready FROM retirement_counts), 'shifted partition range');
DELETE FROM public.id_gen WHERE partition_index = 65536;
SELECT pg_temp.expect_retirement((SELECT NOT data_ready FROM retirement_counts), 'missing partition');
ROLLBACK;
