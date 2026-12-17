-- Run in a single transaction. StorageColumnContract rolls back the V17 rehearsal.
-- The separate PG19 rehearsal moves the original observations before running this file.
DO $$
BEGIN
    IF (current_database() <> 'chronicle_migration_test' AND (to_regnamespace('chronicle_v17') IS NULL OR
        current_setting('chronicle.restore_target', true) IS DISTINCT FROM
            (SELECT system_identifier::text FROM pg_control_system()))) THEN
        RAISE EXCEPTION 'Expected the Flyway test database or isolated restore';
    END IF;
END $$;
SET LOCAL lock_timeout = '5s';
DO $$
BEGIN
    IF to_regnamespace('chronicle_v17') IS NOT NULL THEN
        IF EXISTS (SELECT FROM unnest(ARRAY['ios_screen_state_events', 'ios_network_path_events',
                                           'upload_diagnostics']) AS moved(name)
                   WHERE to_regclass('chronicle_v17.' || name) IS NULL
                      OR to_regclass('public.' || name) IS NOT NULL) THEN
            RAISE EXCEPTION 'Move V17 observations before installing storage';
        END IF;
        -- The restored service defaults would grant writes to every new record family
        -- and direct execution of privileged functions. V1 onwards grant explicitly.
        ALTER DEFAULT PRIVILEGES IN SCHEMA public REVOKE ALL ON TABLES FROM chronicle_app, chronicle_admin, chronicle;
        ALTER DEFAULT PRIVILEGES IN SCHEMA public REVOKE ALL ON SEQUENCES FROM chronicle_app, chronicle_admin, chronicle;
        ALTER DEFAULT PRIVILEGES IN SCHEMA public REVOKE ALL ON FUNCTIONS FROM chronicle_app, chronicle_admin, chronicle;
        -- V2 grants only its partition owner access to settings and schema creation.
        CREATE ROLE chronicle_maintenance NOLOGIN;
        IF EXISTS (SELECT FROM pg_roles WHERE rolname = 'chronicle_app'
                   AND (rolsuper OR rolbypassrls OR rolcreaterole))
           OR pg_has_role('chronicle_app', 'chronicle_admin', 'MEMBER')
           OR has_schema_privilege('chronicle_app', 'chronicle_v17', 'USAGE')
           OR has_schema_privilege('chronicle_app', 'public', 'CREATE')
           OR has_any_column_privilege('chronicle_app', 'public.chronicle_participant_token_key', 'SELECT')
           OR EXISTS (SELECT FROM pg_class WHERE oid IN ('public.studies'::regclass,
                         'public.devices'::regclass, 'public.study_participants'::regclass,
                         'public.data_deletion_operations'::regclass)
                      AND (NOT relrowsecurity OR pg_has_role('chronicle_app', relowner, 'MEMBER'))) THEN
            RAISE EXCEPTION 'Unsafe restored request role or study controls';
        END IF;
    END IF;
END $$;

ALTER TABLE public.study_deletion_schedule RENAME TO study_deletion_schedules;
ALTER TABLE public.app_usage_survey RENAME TO app_usage_survey_answers;
ALTER TABLE public.android_device_sensor_availability RENAME TO android_device_capabilities;
ALTER TABLE public.chronicle_participant_token_key RENAME TO participant_token_keys;
ALTER TABLE public.jwt_session_state RENAME TO jwt_session_states;

ALTER TABLE public.studies RENAME COLUMN lat TO latitude;
ALTER TABLE public.studies RENAME COLUMN lon TO longitude;
ALTER TABLE public.study_deletion_schedules RENAME COLUMN delete_after TO delete_after_at;
ALTER TABLE public.participant_collection_acknowledgment RENAME COLUMN recorded_at TO received_at;
ALTER TABLE public.api_keys RENAME COLUMN revoked TO is_revoked;
ALTER TABLE public.study_participants RENAME COLUMN capture_cutoff TO capture_cutoff_at;
ALTER TABLE public.study_limits RENAME COLUMN study_ends TO study_ends_at;
ALTER TABLE public.study_limits RENAME COLUMN data_expires TO data_expires_at;
ALTER TABLE public.candidates RENAME COLUMN expiration_date TO expires_at;
ALTER TABLE public.time_use_diary_submissions RENAME COLUMN submission_date TO submitted_at;
ALTER TABLE public.app_usage_survey_answers RENAME COLUMN submission_date TO submitted_at;
ALTER TABLE public.app_usage_survey_answers RENAME COLUMN event_timestamp TO event_at;
ALTER TABLE public.app_usage_survey_answers RENAME COLUMN timezone TO time_zone;
ALTER TABLE public.app_usage_survey_answers RENAME COLUMN users TO device_user_names;
ALTER TABLE public.questionnaires RENAME COLUMN active TO is_active;
ALTER TABLE public.permissions RENAME COLUMN expiration_date TO expires_at;
ALTER TABLE public.users RENAME COLUMN expiration TO profile_written_at_ms;
ALTER TABLE public.audit RENAME COLUMN acl_key TO object_acl_key_hex;
ALTER TABLE public.audit RENAME COLUMN id TO principal_securable_id;
ALTER TABLE public.audit RENAME COLUMN audit_event_type TO action;
ALTER TABLE public.audit RENAME COLUMN data TO details;
ALTER TABLE public.audit RENAME COLUMN event_timestamp TO occurred_at;
ALTER TABLE public.participant_token_keys RENAME COLUMN singleton TO is_singleton;
ALTER TABLE public.mobile_withdrawal_requests RENAME COLUMN already_withdrawn TO is_already_withdrawn;
ALTER TABLE public.participant_purge_cutoffs RENAME COLUMN cutoff TO cutoff_at;
ALTER TABLE public.webhook_deliveries RENAME COLUMN status TO http_status;
ALTER TABLE public.webhook_registrations RENAME COLUMN enabled TO is_enabled;

-- The writer binds an ordered hex ACL and serialized JSON. Preserve both representations.
ALTER TABLE public.audit
    ALTER COLUMN object_acl_key_hex TYPE text,
    ALTER COLUMN principal_securable_id TYPE uuid USING principal_securable_id::uuid,
    ALTER COLUMN principal_type TYPE text,
    ALTER COLUMN principal_id TYPE text,
    ALTER COLUMN action TYPE text,
    ALTER COLUMN study_id TYPE uuid USING study_id::uuid,
    ALTER COLUMN organization_id TYPE uuid USING organization_id::uuid,
    ALTER COLUMN details TYPE json USING details::json;

-- Unknown historical times and key identities must stay unknown.
ALTER TABLE public.participant_collection_acknowledgment
    ADD COLUMN acknowledged_ns smallint CHECK (acknowledged_ns BETWEEN 0 AND 999),
    ADD COLUMN acknowledged_offset_seconds integer CHECK (acknowledged_offset_seconds BETWEEN -64800 AND 64800),
    ADD COLUMN receipt_provenance smallint NOT NULL DEFAULT 1,
    ADD COLUMN signing_key_id uuid,
    ADD CHECK ((acknowledged_ns IS NULL) = (acknowledged_offset_seconds IS NULL)),
    ADD CHECK ((receipt_provenance = 1 AND signing_key_id IS NULL)
            OR (receipt_provenance IN (2,3) AND signing_key_id IS NOT NULL));
ALTER TABLE public.data_collection_settings_revisions
    ADD COLUMN receipt_provenance smallint NOT NULL DEFAULT 1,
    ADD COLUMN signing_key_id uuid,
    ADD CHECK ((receipt_provenance = 1 AND signing_key_id IS NULL)
            OR (receipt_provenance IN (2,3) AND signing_key_id IS NOT NULL));
ALTER TABLE public.participant_collection_acknowledgment ALTER COLUMN receipt_provenance DROP DEFAULT;
ALTER TABLE public.data_collection_settings_revisions ALTER COLUMN receipt_provenance DROP DEFAULT;

ALTER TABLE public.devices
    ADD COLUMN model text,
    ADD COLUMN os_version text,
    ADD COLUMN activated_at timestamptz,
    ADD COLUMN activation_attempt_id uuid,
    ADD UNIQUE (study_id, activation_attempt_id);
ALTER TABLE public.participant_purge_cutoffs ADD COLUMN erasure_operation_id uuid;

-- PostgreSQL tracks policy dependencies but leaves PL/pgSQL body text unchanged.
-- Retain deployed logic, owners, search paths and ACLs.
DO $$
DECLARE
    owner_fn text := pg_get_functiondef('public.chronicle_assert_acl_permanent_owner(uuid[])'::regprocedure);
    token_fn text := pg_get_functiondef('public.chronicle_participant_block_token(uuid,text)'::regprocedure);
    revision_fn text := pg_get_functiondef('public.record_data_collection_settings_revision()'::regprocedure);
    cutoff_fn text := pg_get_functiondef('public.chronicle_record_capture_cutoff()'::regprocedure);
BEGIN
    IF strpos(revision_fn, 'study_modules, issued_at)') = 0
       OR strpos(revision_fn, 'COALESCE(restored_issued_at, now()))') = 0
       OR strpos(owner_fn, 'expiration_date = ''infinity''::timestamptz') = 0
       OR strpos(token_fn, 'public.chronicle_participant_token_key WHERE singleton') = 0
       OR strpos(cutoff_fn, 'OLD.capture_cutoff') = 0 OR strpos(cutoff_fn, 'NEW.capture_cutoff') = 0 THEN
        RAISE EXCEPTION 'Unexpected V17 control function definition';
    END IF;
    -- Direct unsigned settings are never evidence of a signed recovery.
    EXECUTE replace(replace(revision_fn, 'study_modules, issued_at)', 'study_modules, issued_at, receipt_provenance)'),
                    'COALESCE(restored_issued_at, now()))', 'COALESCE(restored_issued_at, now()), 1)');
    EXECUTE replace(owner_fn, 'expiration_date', 'expires_at');
    EXECUTE replace(token_fn, 'public.chronicle_participant_token_key WHERE singleton',
                              'public.participant_token_keys WHERE is_singleton');
    -- Match the fresh trigger. Never start a restored closed window at the replay clock.
    IF strpos(cutoff_fn, 'restored_at timestamp with time zone;') = 0
       OR strpos(cutoff_fn, 'SELECT hard_stop_generation, hard_stopped_at INTO restored_generation, restored_at') = 0
       OR strpos(cutoff_fn, 'NEW.capture_cutoff := now();') = 0 THEN
        RAISE EXCEPTION 'Unexpected V17 capture cutoff trigger';
    END IF;
    cutoff_fn := replace(cutoff_fn, 'restored_at timestamp with time zone;',
                         'restored_at timestamp with time zone; restored_cutoff timestamp with time zone;');
    cutoff_fn := replace(cutoff_fn, 'SELECT hard_stop_generation, hard_stopped_at INTO restored_generation, restored_at',
                         'SELECT hard_stop_generation, hard_stopped_at, capture_cutoff INTO restored_generation, restored_at, restored_cutoff');
    cutoff_fn := replace(cutoff_fn, 'NEW.capture_cutoff := now();',
                         'NEW.capture_cutoff := COALESCE(restored_cutoff, now());');
    EXECUTE replace(cutoff_fn, '.capture_cutoff', '.capture_cutoff_at');
END $$;

CREATE OR REPLACE FUNCTION public.forward_legacy_audit_buffer_insert() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    INSERT INTO public.audit (
        object_acl_key_hex, principal_securable_id, principal_type, principal_id, action,
        study_id, organization_id, description, details, occurred_at,
        event_id, client_ip_ref, user_agent, request_path, request_method
    ) VALUES (
        NEW.acl_key, NEW.id::uuid, NEW.principal_type, NEW.principal_id, NEW.audit_event_type,
        NEW.study_id::uuid, NEW.organization_id::uuid, NEW.description, NEW.data::json, NEW.event_timestamp,
        NEW.event_id, NEW.client_ip_ref, NEW.user_agent, NEW.request_path, NEW.request_method
    ) ON CONFLICT DO NOTHING;
    RETURN NULL;
END $$;
