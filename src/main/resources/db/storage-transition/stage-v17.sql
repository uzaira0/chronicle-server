-- Isolated V17 restore only. The caller owns the transaction and keeps writers offline.
-- The archive remains authoritative until every row has a verified, replayable mapping.
DO $stage$
DECLARE
    source record;
    sources text[] := '{}';
    name text;
BEGIN
    IF (current_database() <> 'chronicle_migration_test' AND
        current_setting('chronicle.restore_target', true) IS DISTINCT FROM
            (SELECT system_identifier::text FROM pg_control_system())) OR current_setting('server_version_num')::int / 10000 <> 19
       OR NOT (SELECT rolsuper FROM pg_roles WHERE rolname = current_user)
       OR to_regnamespace('chronicle_v17') IS NOT NULL THEN
        RAISE EXCEPTION 'Expected an isolated V17 restore on PostgreSQL 19 under a separate superuser';
    END IF;
    IF (SELECT count(*) FROM pg_roles WHERE rolname IN ('chronicle', 'chronicle_app', 'chronicle_admin')
        AND NOT rolsuper AND (rolname = 'chronicle_admin' OR NOT rolbypassrls)) <> 3
       OR (SELECT version FROM public.flyway_schema_history WHERE version IS NOT NULL
           ORDER BY installed_rank DESC LIMIT 1) IS DISTINCT FROM '17'
       OR EXISTS (SELECT FROM public.flyway_schema_history WHERE NOT success)
       OR NOT EXISTS (SELECT FROM pg_class WHERE oid = 'public.screen_time_usage_deltas'::regclass
                      AND relkind = 'v' AND 'security_invoker=true' = ANY(reloptions)) THEN
        RAISE EXCEPTION 'Expected V17 roles, migration history and Screen Time projection';
    END IF;

    -- Lock and validate the entire input before the first move. Column counts exclude dropped attributes.
    FOR source IN SELECT * FROM (VALUES
        ('android_sensor_data', 'sample_id', 14),
        ('battery_telemetry', 'sample_id', 16),
        ('ios_screen_time_usage', 'record_id', 27),
        ('interaction_events', 'event_id', 35),
        ('app_audio_activity', 'event_id', 18),
        ('app_audio_content', 'event_id', 12),
        ('notification_activity', 'event_id', 11),
        ('sleep_events', 'event_id', 13),
        ('activity_recognition_events', 'event_id', 9),
        ('health_metrics', 'event_id', 12),
        ('connectivity_state_events', 'event_id', 11),
        ('app_network_usage', 'event_id', 12),
        ('device_settings', 'event_id', 27),
        ('chronicle_usage_events', 'client_event_id', 15),
        ('upload_diagnostics', 'event_id', 14),
        ('ios_screen_state_events', 'record_id', 11),
        ('ios_motion_activity', 'record_id', 16),
        ('ios_pedometer', 'record_id', 15),
        ('ios_battery', 'record_id', 12),
        ('ios_network_path_events', 'record_id', 12),
        ('ios_sound_classification', 'record_id', 11),
        ('ios_user_identification', 'record_id', 13)
    ) AS expected(relation, original_id, columns) LOOP
        EXECUTE format('LOCK TABLE public.%I IN ACCESS EXCLUSIVE MODE', source.relation);
        IF NOT EXISTS (
            SELECT FROM pg_class c
            JOIN pg_attribute a ON a.attrelid = c.oid AND a.attnum > 0 AND NOT a.attisdropped
            WHERE c.relnamespace = 'public'::regnamespace AND c.relname = source.relation
              AND c.relkind = 'r' AND c.relpersistence = 'p' AND NOT c.relispartition
              AND c.relrowsecurity AND c.relforcerowsecurity AND public.pg_tde_is_encrypted(c.oid)
              AND NOT EXISTS (SELECT FROM pg_inherits WHERE inhparent = c.oid OR inhrelid = c.oid)
            GROUP BY c.oid
            HAVING count(*) = source.columns AND bool_or(a.attname = source.original_id)
               AND bool_and(a.attname <> 'legacy_row_id')
        ) THEN
            RAISE EXCEPTION 'Unexpected V17 source: %', source.relation;
        END IF;
        sources := array_append(sources, source.relation);
    END LOOP;

    CREATE SCHEMA chronicle_v17;
    REVOKE ALL ON SCHEMA chronicle_v17 FROM PUBLIC, chronicle, chronicle_app, chronicle_admin;
    FOREACH name IN ARRAY sources LOOP
        EXECUTE format('ALTER TABLE public.%I SET SCHEMA chronicle_v17', name);
        EXECUTE format('ALTER TABLE chronicle_v17.%I OWNER TO CURRENT_USER', name);
        -- A physical row gets its own key even for duplicate or NULL client identifiers.
        EXECUTE format('ALTER TABLE chronicle_v17.%I ADD COLUMN legacy_row_id bigint
                        GENERATED ALWAYS AS IDENTITY UNIQUE CHECK (legacy_row_id > 0)', name);
    END LOOP;
    ALTER VIEW public.screen_time_usage_deltas SET SCHEMA chronicle_v17;
    ALTER VIEW chronicle_v17.screen_time_usage_deltas OWNER TO CURRENT_USER;
    REVOKE ALL ON ALL TABLES IN SCHEMA chronicle_v17 FROM PUBLIC, chronicle, chronicle_app, chronicle_admin;
    REVOKE ALL ON ALL SEQUENCES IN SCHEMA chronicle_v17 FROM PUBLIC, chronicle, chronicle_app, chronicle_admin;

    IF EXISTS (
        SELECT FROM pg_roles r WHERE r.rolname IN ('chronicle', 'chronicle_app', 'chronicle_admin')
          AND (has_schema_privilege(r.oid, 'chronicle_v17', 'USAGE,CREATE')
               OR EXISTS (SELECT FROM pg_class c WHERE c.relnamespace = 'chronicle_v17'::regnamespace
                          AND c.relkind IN ('r', 'v') AND has_any_column_privilege(r.oid, c.oid, 'SELECT')))
    ) THEN
        RAISE EXCEPTION 'Archive privileges still reach an application role';
    END IF;
    IF EXISTS (
        SELECT FROM pg_class c WHERE c.relnamespace = 'chronicle_v17'::regnamespace
          AND c.relkind IN ('r', 'i') AND public.pg_tde_is_encrypted(c.oid) IS DISTINCT FROM true
    ) THEN
        RAISE EXCEPTION 'Unencrypted relation in V17 archive';
    END IF;
END
$stage$;
