-- Run under psql -1 after the restored seed, storage migrations and dictionaries.
SAVEPOINT restored_controls;
SET LOCAL plpgsql.check_asserts = on;
SET LOCAL app.is_admin = 'false';
SET LOCAL app.authorized_studies = '00000000-0000-4000-8000-000000000001';
SET LOCAL timezone = 'America/Chicago';
DO $$
DECLARE
    restored_key integer;
    branch regclass;
BEGIN
    IF current_database() <> 'chronicle_migration_test' OR to_regnamespace('chronicle_v17') IS NULL THEN
        RAISE EXCEPTION 'Expected the disposable V17 restore';
    END IF;
    UPDATE public.studies
        SET settings = jsonb_set(COALESCE(settings, '{}'::jsonb), '{DataCollection}', '{"settingsVersion":1223}')
        WHERE study_id = current_setting('app.authorized_studies')::uuid;
    ASSERT (SELECT count(*) = 1 FROM public.data_collection_settings_revisions
            WHERE study_id = current_setting('app.authorized_studies')::uuid
              AND settings_version = 1223 AND receipt_provenance = 1 AND signing_key_id IS NULL);
    CREATE SCHEMA chronicle_restore_continuity;
    CREATE TABLE chronicle_restore_continuity.restricted_participants USING tde_heap AS
        SELECT study_id, participant_id, hard_stop_generation + 1 AS hard_stop_generation,
               now() - interval '2 days' AS hard_stopped_at, now() - interval '2 days' AS capture_cutoff
        FROM public.study_participants
        WHERE study_id = current_setting('app.authorized_studies')::uuid AND participant_id = 'fixture';
    UPDATE public.study_participants SET participation_status = 'NOT_ENROLLED'
        WHERE study_id = current_setting('app.authorized_studies')::uuid AND participant_id = 'fixture';
    ASSERT (SELECT capture_cutoff_at = now() - interval '2 days' AND hard_stopped_at = capture_cutoff_at
            FROM public.study_participants WHERE study_id = current_setting('app.authorized_studies')::uuid
              AND participant_id = 'fixture');
    DROP TABLE chronicle_restore_continuity.restricted_participants;
    DROP SCHEMA chronicle_restore_continuity;
    UPDATE public.study_participants SET participation_status = 'ENROLLED'
        WHERE study_id = current_setting('app.authorized_studies')::uuid AND participant_id = 'fixture';
    ASSERT (SELECT closed_capture_windows @> (now() - interval '1 day')
            FROM public.study_participants WHERE study_id = current_setting('app.authorized_studies')::uuid
              AND participant_id = 'fixture');
    UPDATE public.study_participants SET participation_status = 'PAUSED'
        WHERE study_id = current_setting('app.authorized_studies')::uuid AND participant_id = 'fixture';
    ASSERT (SELECT capture_cutoff_at IS NOT NULL AND
                   length(public.chronicle_participant_block_token(study_id, participant_id)) = 64
            FROM public.study_participants
            WHERE study_id = current_setting('app.authorized_studies')::uuid AND participant_id = 'fixture');

    SELECT study_key INTO STRICT restored_key FROM public.studies
        WHERE study_id = current_setting('app.authorized_studies')::uuid;
    ASSERT NOT EXISTS (SELECT FROM pg_roles WHERE rolname IN ('chronicle_app', 'chronicle_admin', 'chronicle')
        AND has_function_privilege(oid, 'public.chronicle_sensor_partitions_prepare(integer,timestamptz)', 'EXECUTE'));
    -- Both local Saturdays are in one UTC week spanning the ISO year boundary.
    PERFORM public.chronicle_sensor_partitions_prepare(restored_key, '2025-12-27 18:00:00-06');
    PERFORM public.chronicle_sensor_partitions_prepare(restored_key, '2026-01-03 17:59:59.999999-06');
    branch := ('public.android_sensor_bursts_s' || restored_key)::regclass;
    ASSERT (SELECT count(*) = 1 FROM pg_inherits WHERE inhparent = branch);
    ASSERT (SELECT c.relname = 'android_sensor_bursts_s' || restored_key || '_2026w01'
                   AND c.relowner = 'chronicle_maintenance'::regrole
                   AND public.pg_tde_is_encrypted(c.oid)
            FROM pg_class c JOIN pg_inherits i ON i.inhrelid = c.oid WHERE i.inhparent = branch);
END $$;

-- An ACL with a remaining reader must retain a permanent owner.
DO $$
DECLARE
    acl uuid[] := ARRAY[gen_random_uuid()];
    failed_constraint text;
BEGIN
    INSERT INTO public.securable_objects (acl_key, securable_object_type, id, name)
        VALUES (acl, 'STUDY', acl[1], 'restore-owner-' || acl[1]);
    INSERT INTO public.permissions (acl_key, principal_type, principal_id, permissions, expires_at)
        VALUES (acl, 'USER', 'fixture-owner', ARRAY['OWNER'], 'infinity'),
               (acl, 'USER', 'fixture-reader', ARRAY['READ'], 'infinity');
    SET CONSTRAINTS permissions_permanent_owner, securable_object_permanent_owner IMMEDIATE;
    SET CONSTRAINTS permissions_permanent_owner, securable_object_permanent_owner DEFERRED;
    BEGIN
        DELETE FROM public.permissions WHERE acl_key = acl AND principal_id = 'fixture-owner';
        ASSERT FOUND;
        SET CONSTRAINTS permissions_permanent_owner, securable_object_permanent_owner IMMEDIATE;
        RAISE EXCEPTION 'Removed the last permanent owner';
    EXCEPTION WHEN check_violation THEN
        GET STACKED DIAGNOSTICS failed_constraint = CONSTRAINT_NAME;
        ASSERT failed_constraint = 'permissions_permanent_owner';
    END;
    ASSERT (SELECT count(*) = 2 FROM public.permissions WHERE acl_key = acl);
END $$;

-- V17 grants table SELECT. Limit the caller to study keys for this probe.
REVOKE SELECT ON public.studies FROM chronicle_app;
GRANT SELECT (study_id, study_key) ON public.studies TO chronicle_app;
SET LOCAL ROLE chronicle_app;
DO $$
DECLARE
    authorized_key integer;
BEGIN
    ASSERT NOT has_column_privilege(current_user, 'public.studies', 'settings', 'SELECT');
    ASSERT has_column_privilege('chronicle_maintenance', 'public.studies', 'settings', 'SELECT');
    ASSERT NOT has_table_privilege(current_user, 'public.streams', 'UPDATE,DELETE,TRUNCATE');
    ASSERT NOT has_function_privilege(current_user, 'public.chronicle_erase_storage(uuid,uuid)', 'EXECUTE');
    ASSERT NOT has_any_column_privilege(current_user, 'public.participant_token_keys', 'SELECT');
    SELECT study_key INTO STRICT authorized_key FROM public.studies;
    ASSERT (SELECT count(device_id) = 2 FROM public.devices JOIN public.study_participants
            USING (study_id, participant_id) WHERE participant_id = 'fixture');
    BEGIN
        PERFORM public.chronicle_sensor_partitions_prepare(authorized_key, '2025-12-20 00:00:00+00');
        RAISE EXCEPTION 'Application prepared a historical receipt week';
    EXCEPTION WHEN insufficient_privilege THEN NULL; END;
    PERFORM public.chronicle_sensor_partitions_ensure(authorized_key);

    PERFORM set_config('app.authorized_studies', '00000000-0000-4000-8000-000000000099', true);
    ASSERT NOT EXISTS (SELECT study_id FROM public.studies WHERE study_key = authorized_key);
    ASSERT NOT EXISTS (SELECT device_id FROM public.devices WHERE participant_id = 'fixture');
    ASSERT NOT EXISTS (SELECT participant_id FROM public.study_participants WHERE participant_id = 'fixture');
    BEGIN
        PERFORM public.chronicle_sensor_partitions_ensure(authorized_key);
        RAISE EXCEPTION 'Unauthorized study reached partition maintenance';
    EXCEPTION WHEN insufficient_privilege THEN NULL; END;
END $$;
ROLLBACK TO restored_controls;
RELEASE SAVEPOINT restored_controls;
