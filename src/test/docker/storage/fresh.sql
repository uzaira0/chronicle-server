SET LOCAL plpgsql.check_asserts = on;
DELETE FROM proposal WHERE expected_finding NOT IN ('control fixture','outside fixture');
-- A fresh install replaces the single participant_notes field with dated study_team_notes (19 Dec 2026); the V17
-- transition still carries the field.
DELETE FROM proposal WHERE (proposed_table, proposed_column) = ('study_participants', 'participant_notes');
DO $$
BEGIN
    ASSERT (SELECT count(*) = 446 AND count(DISTINCT proposed_table) = 49 FROM proposal);
    ASSERT NOT EXISTS (
        SELECT FROM proposal p WHERE NOT EXISTS (
            SELECT FROM pg_attribute a WHERE a.attrelid = to_regclass('public.' || p.proposed_table)
              AND a.attnum > 0 AND NOT a.attisdropped AND a.attname = p.proposed_column
              AND a.atttypid = p.proposed_type::regtype
        )
    ), 'Control catalog differs from inventory';
    -- Additional private proof fields belong only to the empty-server baseline.
    ASSERT (SELECT count(*) = 2 AND bool_and(attname <> 'receipt_signature' OR attstattarget = 0) FROM pg_attribute
            WHERE attrelid = 'public.participant_collection_acknowledgment'::regclass AND NOT attisdropped
              AND (attname, atttypid) IN (('signing_generation', 'bigint'::regtype),
                                          ('receipt_signature', 'bytea'::regtype)));
    ASSERT to_regnamespace('chronicle_v17') IS NULL AND to_regclass('public.flyway_schema_history') IS NULL;
    ASSERT (SELECT count(*) = 65536 AND min(partition_index) = 0 AND max(partition_index) = 65535
            AND bool_and(msb = 0 AND lsb = -9223372036854775808) FROM public.id_gen);
    ASSERT NOT EXISTS (SELECT FROM public.studies);
    ASSERT NOT EXISTS (SELECT FROM public.devices);
    ASSERT NOT EXISTS (SELECT FROM public.data_deletion_operations);
    ASSERT NOT EXISTS (
        SELECT FROM pg_class c WHERE c.relnamespace = 'public'::regnamespace AND c.relkind IN ('r','i')
            AND public.pg_tde_is_encrypted(c.oid) IS DISTINCT FROM true
    );
    INSERT INTO public.studies (study_id, title)
    VALUES ('00000000-0000-4000-8000-000000000001', 'Visible'), ('00000000-0000-4000-8000-000000000002', 'Hidden');
    UPDATE public.studies SET settings = '{"DataCollection":{"settingsVersion":1}}'::jsonb
    WHERE study_id = '00000000-0000-4000-8000-000000000001';
    ASSERT (SELECT receipt_provenance = 1 AND signing_key_id IS NULL
            FROM public.data_collection_settings_revisions
            WHERE study_id = '00000000-0000-4000-8000-000000000001' AND settings_version = 1);
END $$;
SET LOCAL app.is_admin = 'false';
SET LOCAL app.authorized_studies = '00000000-0000-4000-8000-000000000001';
SET LOCAL ROLE chronicle_app;
DO $$
BEGIN
    ASSERT (SELECT baseline FROM public.chronicle_storage_history) = 'pg19-1';
    ASSERT NOT has_table_privilege(current_user, 'public.chronicle_storage_history', 'INSERT,UPDATE,DELETE,TRUNCATE');
    ASSERT NOT has_any_column_privilege(current_user, 'public.participant_token_keys', 'SELECT');
    ASSERT (SELECT count(*) = 1 AND min(title) = 'Visible' FROM public.studies);
END $$;
