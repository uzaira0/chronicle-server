-- chronicle:destructive-approved iOS rows of battery_telemetry move to ios_battery in this migration and are removed from battery_telemetry only after they are copied (docs/design/per-platform-collection-sources.md, section 5).
-- Per-platform collection sources (docs/design/per-platform-collection-sources.md). The DataCollection setting
-- becomes version 3: an android section and an ios section of per-platform source ids. Each iOS source other than
-- Screen Time gets its own table. Section 9 of the design is the old -> new id mapping; this migration records it in
-- chronicle_collection_source_id_map_v3() and applies it to:
--   * every study's DataCollection setting (studies.settings), rewritten at its own settingsVersion;
--   * every collection acknowledgment, which gains the platform and build it was taken on;
--   * every bound enrollment receipt (participant_form_access_codes);
-- The append-only ledger data_collection_settings_revisions keeps its historical rows as issued; readers translate
-- them with chronicle_collection_settings_v3(), and the ledger trigger accepts a translated equal revision.
-- iOS rows of battery_telemetry move to ios_battery. connectivity_state_events and health_metrics have no device
-- column and no iOS table to move to (the iOS network-path record has fields the old rows lack; ios_healthkit is
-- reserved): their rows of participants whose only devices are iPhones are counted in the migration log and stay.

-- The old -> new id mapping, one row per new id. An old id with no row has no successor (time_use_diary,
-- gaze_tracking). On an iPhone the old usage_events id meant Screen Time and battery_telemetry meant iOS battery;
-- no other old id names an iOS source.
CREATE FUNCTION public.chronicle_collection_source_id_map_v3()
    RETURNS TABLE (platform text, old_id text, new_id text)
    LANGUAGE sql IMMUTABLE
    SET search_path TO 'pg_catalog', 'public'
AS $$
    SELECT * FROM (VALUES
        ('android', 'usage_events', 'android_usage_events'),
        ('android', 'in_app_activity_class', 'android_usage_events_activity_class'),
        ('android', 'device_lifecycle', 'android_device_lifecycle'),
        ('android', 'user_identification', 'android_user_identification'),
        ('android', 'upload_telemetry', 'android_upload_diagnostics'),
        ('android', 'sensor_availability', 'android_sensor_availability'),
        ('android', 'questionnaire', 'android_questionnaire'),
        ('android', 'battery_telemetry', 'android_battery'),
        ('android', 'sensor_accelerometer', 'android_sensor_accelerometer'),
        ('android', 'sensor_gyroscope', 'android_sensor_gyroscope'),
        ('android', 'sensor_magnetometer', 'android_sensor_magnetometer'),
        ('android', 'sensor_gravity', 'android_sensor_gravity'),
        ('android', 'sensor_linear_acceleration', 'android_sensor_linear_acceleration'),
        ('android', 'sensor_rotation_vector', 'android_sensor_rotation_vector'),
        ('android', 'sensor_step_counter', 'android_sensor_step_counter'),
        ('android', 'sensor_light', 'android_sensor_light'),
        ('android', 'sensor_proximity', 'android_sensor_proximity'),
        ('android', 'sensor_significant_motion', 'android_sensor_significant_motion'),
        ('android', 'sensor_tilt_detector', 'android_sensor_tilt_detector'),
        ('android', 'sensor_screen_orientation', 'android_sensor_screen_orientation'),
        ('android', 'interaction_events', 'android_accessibility_interaction'),
        ('android', 'audio_activity', 'android_audio_activity'),
        ('android', 'audio_content', 'android_audio_content'),
        ('android', 'notification_activity', 'android_notification_activity'),
        ('android', 'sleep', 'android_sleep_segments'),
        ('android', 'activity_recognition', 'android_activity_recognition'),
        ('android', 'health_connect', 'android_health_connect'),
        ('android', 'connectivity_state', 'android_connectivity'),
        ('android', 'app_network_usage', 'android_app_network_usage'),
        ('android', 'device_settings', 'android_device_settings'),
        ('android', 'app_inventory', 'android_app_inventory'),
        ('android', 'interaction_content', 'android_accessibility_content'),
        ('android', 'location', 'android_location'),
        ('android', 'communication_log', 'android_call_log'),
        ('android', 'communication_log', 'android_sms_log'),
        ('ios', 'usage_events', 'ios_screen_time'),
        ('ios', 'battery_telemetry', 'ios_battery')
    ) AS mapping(platform, old_id, new_id)
$$;

COMMENT ON FUNCTION public.chronicle_collection_source_id_map_v3() IS
    'V11 record of the collection module id -> per-platform source id mapping (design section 9).';

-- A stored JSON array of old module ids as the sorted array of their successors on one platform; ids with none drop.
CREATE FUNCTION public.chronicle_collection_source_ids_v3(source_platform text, ids jsonb) RETURNS jsonb
    LANGUAGE sql IMMUTABLE
    SET search_path TO 'pg_catalog', 'public'
AS $$
    SELECT CASE WHEN ids IS NULL THEN NULL ELSE COALESCE((
        SELECT jsonb_agg(DISTINCT mapping.new_id ORDER BY mapping.new_id)
        FROM jsonb_array_elements_text(ids) AS old(id)
        JOIN public.chronicle_collection_source_id_map_v3() AS mapping
          ON mapping.platform = source_platform AND mapping.old_id = old.id
    ), '[]'::jsonb) END
$$;

-- One old module entry as a source entry: enabled, required and consentEpoch, plus only the options the source
-- accepts, in the form the server writes them (defaults filled in, sensorPolicy naming only the source's sensor and
-- carrying no "@class").
CREATE FUNCTION public.chronicle_collection_source_entry_v3(new_id text, module jsonb) RETURNS jsonb
    LANGUAGE sql IMMUTABLE
    SET search_path TO 'pg_catalog', 'public'
AS $$
    SELECT jsonb_build_object(
               'enabled', (module ->> 'enabled')::boolean,
               'required', COALESCE((module ->> 'required')::boolean, false),
               'consentEpoch', COALESCE((module ->> 'consentEpoch')::integer, 1))
        || CASE WHEN new_id IN ('android_battery', 'android_health_connect', 'android_connectivity',
                                'android_app_network_usage', 'android_device_settings')
            THEN jsonb_build_object('collectionCadence', jsonb_build_object(
                'intervalSeconds', COALESCE((module -> 'collectionCadence' ->> 'intervalSeconds')::bigint, 900),
                'jitterSeconds', COALESCE((module -> 'collectionCadence' ->> 'jitterSeconds')::bigint, 0)))
            ELSE '{}'::jsonb END
        || CASE WHEN new_id = 'android_health_connect' AND jsonb_typeof(module -> 'healthConnectRecordTypes') = 'array'
            THEN jsonb_build_object('healthConnectRecordTypes', module -> 'healthConnectRecordTypes')
            ELSE '{}'::jsonb END
        || CASE WHEN new_id LIKE 'android\_sensor\_%' AND new_id <> 'android_sensor_availability'
                 AND jsonb_typeof(module -> 'sensorPolicy') = 'object'
            THEN jsonb_build_object('sensorPolicy', jsonb_build_object(
                -- The sensor of android_sensor_<name>: <name> in lower camel case, as AndroidSensorType spells it.
                'sensors', jsonb_build_array(lower(left(replace(initcap(replace(substr(new_id, 16), '_', ' ')), ' ', ''), 1))
                    || substr(replace(initcap(replace(substr(new_id, 16), '_', ' ')), ' ', ''), 2)),
                'samplingRateHz', COALESCE((module -> 'sensorPolicy' ->> 'samplingRateHz')::integer, 5),
                'dutyCycleActiveSeconds', COALESCE((module -> 'sensorPolicy' ->> 'dutyCycleActiveSeconds')::integer, 30),
                'dutyCyclePeriodSeconds', COALESCE((module -> 'sensorPolicy' ->> 'dutyCyclePeriodSeconds')::integer, 300)))
            ELSE '{}'::jsonb END
        || CASE WHEN new_id = 'android_accessibility_interaction' AND jsonb_typeof(module -> 'interactionPolicy') = 'object'
            THEN jsonb_build_object('interactionPolicy', jsonb_build_object(
                'gridRows', COALESCE((module -> 'interactionPolicy' ->> 'gridRows')::integer, 4),
                'gridCols', COALESCE((module -> 'interactionPolicy' ->> 'gridCols')::integer, 3),
                'captureClicks', COALESCE((module -> 'interactionPolicy' ->> 'captureClicks')::boolean, true),
                'captureScrolls', COALESCE((module -> 'interactionPolicy' ->> 'captureScrolls')::boolean, true),
                'captureElementPosition',
                    COALESCE((module -> 'interactionPolicy' ->> 'captureElementPosition')::boolean, true)))
            ELSE '{}'::jsonb END
$$;

-- A DataCollection setting in the version 3 shape. A version 3 setting (it has an android section) is returned as
-- it is; a version 2 setting ({"modules": {...}}) becomes an android section of the mapped sources and an ios
-- section in which only ios_screen_time is named, mirroring the old usage_events entry (every other iOS source keeps
-- its default, off), at the same settingsVersion. A module entry without a boolean "enabled" is left out, so its
-- source takes its default.
CREATE FUNCTION public.chronicle_collection_settings_v3(setting jsonb) RETURNS jsonb
    LANGUAGE sql IMMUTABLE
    SET search_path TO 'pg_catalog', 'public'
AS $$
    SELECT CASE
        WHEN setting IS NULL OR jsonb_typeof(setting) <> 'object' OR setting ? 'android' THEN setting
        ELSE jsonb_build_object(
            '@class', 'com.openlattice.chronicle.collection.CollectionSettings',
            'android', jsonb_build_object('sources', COALESCE((
                SELECT jsonb_object_agg(mapping.new_id, public.chronicle_collection_source_entry_v3(mapping.new_id, module.value))
                FROM jsonb_each(CASE WHEN jsonb_typeof(setting -> 'modules') = 'object'
                                     THEN setting -> 'modules' ELSE '{}'::jsonb END) AS module(old_id, value)
                JOIN public.chronicle_collection_source_id_map_v3() AS mapping
                  ON mapping.platform = 'android' AND mapping.old_id = module.old_id
                WHERE jsonb_typeof(module.value -> 'enabled') = 'boolean'
            ), '{}'::jsonb)),
            'ios', jsonb_build_object('sources',
                COALESCE((
                    SELECT jsonb_build_object('ios_screen_time', jsonb_build_object(
                        'enabled', (module.value ->> 'enabled')::boolean,
                        'required', COALESCE((module.value ->> 'required')::boolean, false),
                        'consentEpoch', COALESCE((module.value ->> 'consentEpoch')::integer, 1)))
                    FROM jsonb_each(CASE WHEN jsonb_typeof(setting -> 'modules') = 'object'
                                         THEN setting -> 'modules' ELSE '{}'::jsonb END) AS module(old_id, value)
                    WHERE module.old_id = 'usage_events' AND jsonb_typeof(module.value -> 'enabled') = 'boolean'
                ), '{}'::jsonb)),
            'version', 3,
            'settingsVersion', COALESCE((setting ->> 'settingsVersion')::integer, 1))
    END
$$;

COMMENT ON FUNCTION public.chronicle_collection_settings_v3(jsonb) IS
    'Reads a DataCollection setting of any stored shape as version 3; the ledger keeps version 2 revisions as issued.';

-- A collection decision recorded before V11, as V11 stores it. The platform is the device's whose key recorded the
-- decision, else the participant's when all their devices are iPhones, else Android; the module ids become that
-- platform's source ids; the build is the research build when a research-only source was accepted or declined
-- (Android: the seven research-flavour sources; iOS: any source but Screen Time), else the store build. This
-- migration rewrites the stored acknowledgments with it, and restore continuity reads the acknowledgments of a
-- checkpoint captured before V11 with it, so both give one decision the same row.
CREATE FUNCTION public.chronicle_collection_decision_v3(
    study uuid, participant text, evidence_key uuid, acknowledged jsonb, declined jsonb, unavailable jsonb)
    RETURNS TABLE (platform text, build text, acknowledged_modules jsonb, declined_modules jsonb,
                   unavailable_modules jsonb)
    LANGUAGE sql STABLE
    SET search_path TO 'pg_catalog', 'public'
AS $$
    WITH decided AS (
        SELECT CASE WHEN COALESCE(
                   (SELECT key_device.device_type
                    FROM public.api_keys mobile_key
                    JOIN public.devices key_device
                      ON key_device.study_id = mobile_key.study_id
                     AND key_device.random_device_id = mobile_key.random_device_id
                    WHERE mobile_key.key_id = evidence_key),
                   (SELECT 'Ios' FROM public.devices device
                    WHERE device.study_id = study AND device.participant_id = participant
                    HAVING bool_and(device.device_type = 'Ios'))) = 'Ios'
               THEN 'ios' ELSE 'android' END AS platform
    ), mapped AS (
        SELECT decided.platform,
               public.chronicle_collection_source_ids_v3(decided.platform, acknowledged) AS acknowledged_modules,
               public.chronicle_collection_source_ids_v3(decided.platform, declined) AS declined_modules,
               public.chronicle_collection_source_ids_v3(decided.platform, unavailable) AS unavailable_modules
        FROM decided
    )
    SELECT mapped.platform,
           CASE
               WHEN mapped.platform = 'android'
                    AND (mapped.acknowledged_modules || mapped.declined_modules) ?| ARRAY[
                        'android_accessibility_interaction', 'android_audio_activity', 'android_audio_content',
                        'android_notification_activity', 'android_sleep_segments', 'android_activity_recognition',
                        'android_health_connect'] THEN 'research'
               WHEN mapped.platform = 'android' THEN 'open'
               WHEN EXISTS (SELECT 1 FROM jsonb_array_elements_text(mapped.acknowledged_modules || mapped.declined_modules)
                                AS chosen(source_id)
                            WHERE chosen.source_id <> 'ios_screen_time') THEN 'research'
               ELSE 'app_store'
           END,
           mapped.acknowledged_modules, mapped.declined_modules, mapped.unavailable_modules
    FROM mapped
$$;

-- A bound enrollment receipt recorded before V11, as V11 stores it: the sources the participant was shown, on the
-- enrolling device's platform (Android when that device is not an iPhone on record). A receipt without an enabled
-- list is returned as it is. Used by this migration and by restore continuity, like the decision rule above.
CREATE FUNCTION public.chronicle_collection_receipt_v3(study uuid, enrolling_device uuid, enabled jsonb, required jsonb)
    RETURNS TABLE (enrollment_enabled_modules jsonb, enrollment_required_modules jsonb)
    LANGUAGE sql STABLE
    SET search_path TO 'pg_catalog', 'public'
AS $$
    SELECT CASE WHEN enabled IS NULL THEN enabled
                ELSE public.chronicle_collection_source_ids_v3(receipt.platform, enabled) END,
           CASE WHEN enabled IS NULL THEN required
                ELSE public.chronicle_collection_source_ids_v3(receipt.platform, required) END
    FROM (SELECT CASE WHEN (SELECT device.device_type FROM public.devices device
                            WHERE device.study_id = study AND device.random_device_id = enrolling_device) = 'Ios'
                      THEN 'ios' ELSE 'android' END AS platform) receipt
$$;

-- The ios_battery record id of a battery_telemetry sample: its sample id when that is a UUID, else a stable UUID
-- derived from it. This migration moves iOS battery rows with it, and a rollback to a release before V11 finds the
-- ios_battery rows its backup still holds as battery_telemetry rows with it.
CREATE FUNCTION public.chronicle_collection_ios_battery_record_v3(sample_id text) RETURNS uuid
    LANGUAGE sql IMMUTABLE
    SET search_path TO 'pg_catalog', 'public'
AS $$
    SELECT CASE WHEN sample_id ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
                THEN sample_id::uuid
                ELSE md5('ios_battery:' || sample_id)::uuid END
$$;

GRANT EXECUTE ON FUNCTION public.chronicle_collection_source_id_map_v3() TO chronicle_app, chronicle_admin, chronicle;
GRANT EXECUTE ON FUNCTION public.chronicle_collection_source_ids_v3(text, jsonb) TO chronicle_app, chronicle_admin, chronicle;
GRANT EXECUTE ON FUNCTION public.chronicle_collection_source_entry_v3(text, jsonb) TO chronicle_app, chronicle_admin, chronicle;
GRANT EXECUTE ON FUNCTION public.chronicle_collection_settings_v3(jsonb) TO chronicle_app, chronicle_admin, chronicle;
GRANT EXECUTE ON FUNCTION public.chronicle_collection_decision_v3(uuid, text, uuid, jsonb, jsonb, jsonb)
    TO chronicle_app, chronicle_admin, chronicle;
GRANT EXECUTE ON FUNCTION public.chronicle_collection_receipt_v3(uuid, uuid, jsonb, jsonb)
    TO chronicle_app, chronicle_admin, chronicle;
GRANT EXECUTE ON FUNCTION public.chronicle_collection_ios_battery_record_v3(text) TO chronicle_app, chronicle_admin, chronicle;

-- The ledger stays append-only: a revision is the same evidence when the stored row equals the candidate, or when the
-- stored version 2 row reads as the candidate. A revision the restore replays from its protected checkpoint keeps the
-- time it was first issued: only the checkpoint can supply that time (application roles cannot write its schema, and
-- reconciliation runs before they start), as chronicle_record_capture_cutoff() imports an earlier database's stop.
CREATE OR REPLACE FUNCTION public.record_data_collection_settings_revision() RETURNS trigger
    LANGUAGE plpgsql SECURITY DEFINER
    SET search_path TO 'pg_catalog', 'public', 'pg_temp'
    AS $_$
DECLARE
    candidate JSONB;
    candidate_version INTEGER;
    restored_issued_at TIMESTAMPTZ;
BEGIN
    IF TG_RELID IS DISTINCT FROM 'public.studies'::pg_catalog.regclass
       OR TG_OP NOT IN ('INSERT', 'UPDATE') THEN
        RAISE EXCEPTION
            'DataCollection revision writer may execute only from the public.studies settings trigger';
    END IF;

    candidate := NEW.settings -> 'DataCollection';
    IF candidate IS NULL OR jsonb_typeof(candidate) <> 'object' THEN
        RETURN NEW;
    END IF;
    IF COALESCE(candidate ->> 'settingsVersion', '') !~ '^[1-9][0-9]*$' THEN
        RAISE EXCEPTION 'DataCollection settingsVersion must be a positive server-issued revision';
    END IF;
    candidate_version := (candidate ->> 'settingsVersion')::INTEGER;

    IF to_regclass('chronicle_restore_continuity.data_collection_settings_revisions') IS NOT NULL THEN
        SELECT restored.issued_at INTO restored_issued_at
        FROM chronicle_restore_continuity.data_collection_settings_revisions restored
        WHERE restored.study_id = NEW.study_id
          AND restored.settings_version = candidate_version
          AND restored.setting = candidate
          AND restored.study_modules = COALESCE(NEW.modules, '{}'::jsonb);
    END IF;

    INSERT INTO data_collection_settings_revisions (study_id, settings_version, setting, study_modules, issued_at)
    VALUES (NEW.study_id, candidate_version, candidate, COALESCE(NEW.modules, '{}'::jsonb),
            COALESCE(restored_issued_at, now()))
    ON CONFLICT (study_id, settings_version) DO NOTHING;

    IF NOT FOUND AND NOT EXISTS (
        SELECT 1
        FROM data_collection_settings_revisions
        WHERE study_id = NEW.study_id
          AND settings_version = candidate_version
          AND (setting = candidate OR public.chronicle_collection_settings_v3(setting) = candidate)
    ) THEN
        RAISE EXCEPTION 'DataCollection revision % for study % already has different immutable evidence',
            candidate_version, NEW.study_id
            USING ERRCODE = '23505';
    END IF;
    RETURN NEW;
END;
$_$;

-- One table per iOS source other than Screen Time. Every row is one record the phone captured once, identified by
-- record_id per participant, with the device time (recorded_at, stored as its instant) and the IANA zone as captured.
CREATE TABLE public.ios_screen_state_events (
    study_id uuid NOT NULL,
    participant_id text NOT NULL,
    random_device_id uuid NOT NULL,
    record_id uuid NOT NULL,
    recorded_at timestamp with time zone NOT NULL,
    timezone text NOT NULL,
    kind text NOT NULL,
    state text NOT NULL,
    observed_by text,
    producer_version text,
    uploaded_at timestamp with time zone DEFAULT now() NOT NULL,
    PRIMARY KEY (study_id, participant_id, record_id)
);

CREATE TABLE public.ios_motion_activity (
    study_id uuid NOT NULL,
    participant_id text NOT NULL,
    random_device_id uuid NOT NULL,
    record_id uuid NOT NULL,
    recorded_at timestamp with time zone NOT NULL,
    timezone text NOT NULL,
    start_date timestamp with time zone NOT NULL,
    confidence text NOT NULL,
    stationary boolean NOT NULL,
    walking boolean NOT NULL,
    running boolean NOT NULL,
    automotive boolean NOT NULL,
    cycling boolean NOT NULL,
    unknown boolean NOT NULL,
    producer_version text,
    uploaded_at timestamp with time zone DEFAULT now() NOT NULL,
    PRIMARY KEY (study_id, participant_id, record_id)
);

CREATE TABLE public.ios_pedometer (
    study_id uuid NOT NULL,
    participant_id text NOT NULL,
    random_device_id uuid NOT NULL,
    record_id uuid NOT NULL,
    recorded_at timestamp with time zone NOT NULL,
    timezone text NOT NULL,
    bin_start timestamp with time zone NOT NULL,
    bin_end timestamp with time zone NOT NULL,
    steps bigint NOT NULL,
    distance_meters double precision,
    floors_ascended integer,
    floors_descended integer,
    average_active_pace double precision,
    producer_version text,
    uploaded_at timestamp with time zone DEFAULT now() NOT NULL,
    PRIMARY KEY (study_id, participant_id, record_id)
);

CREATE TABLE public.ios_battery (
    study_id uuid NOT NULL,
    participant_id text NOT NULL,
    random_device_id uuid NOT NULL,
    record_id uuid NOT NULL,
    recorded_at timestamp with time zone NOT NULL,
    timezone text NOT NULL,
    level double precision,
    state text NOT NULL,
    low_power_mode boolean,
    observed_by text,
    producer_version text,
    uploaded_at timestamp with time zone DEFAULT now() NOT NULL,
    PRIMARY KEY (study_id, participant_id, record_id),
    CONSTRAINT ios_battery_level_check CHECK (level IS NULL OR (level >= 0 AND level <= 1))
);

CREATE TABLE public.ios_network_path_events (
    study_id uuid NOT NULL,
    participant_id text NOT NULL,
    random_device_id uuid NOT NULL,
    record_id uuid NOT NULL,
    recorded_at timestamp with time zone NOT NULL,
    timezone text NOT NULL,
    status text NOT NULL,
    interfaces text[] NOT NULL,
    is_expensive boolean NOT NULL,
    is_constrained boolean NOT NULL,
    producer_version text,
    uploaded_at timestamp with time zone DEFAULT now() NOT NULL,
    PRIMARY KEY (study_id, participant_id, record_id)
);

CREATE TABLE public.ios_sound_classification (
    study_id uuid NOT NULL,
    participant_id text NOT NULL,
    random_device_id uuid NOT NULL,
    record_id uuid NOT NULL,
    recorded_at timestamp with time zone NOT NULL,
    timezone text NOT NULL,
    window_start timestamp with time zone NOT NULL,
    window_seconds integer NOT NULL,
    labels jsonb NOT NULL,
    producer_version text,
    uploaded_at timestamp with time zone DEFAULT now() NOT NULL,
    PRIMARY KEY (study_id, participant_id, record_id),
    CONSTRAINT ios_sound_classification_labels_check CHECK (jsonb_typeof(labels) = 'array'),
    CONSTRAINT ios_sound_classification_window_seconds_check CHECK (window_seconds > 0)
);

CREATE TABLE public.ios_user_identification (
    study_id uuid NOT NULL,
    participant_id text NOT NULL,
    random_device_id uuid NOT NULL,
    record_id uuid NOT NULL,
    recorded_at timestamp with time zone NOT NULL,
    timezone text NOT NULL,
    prompted_at timestamp with time zone NOT NULL,
    answered_at timestamp with time zone,
    answer text NOT NULL,
    prompt_trigger text NOT NULL,
    threshold_minutes integer,
    producer_version text,
    uploaded_at timestamp with time zone DEFAULT now() NOT NULL,
    PRIMARY KEY (study_id, participant_id, record_id)
);

-- The wiring every participant data table carries: producer version bound, the participant's capture-time index,
-- study isolation, the erasure quarantine and processing block on reads, the erasure mutation guard, and the grants
-- of the other collection tables.
DO $$
DECLARE
    source record;
BEGIN
    FOR source IN
        SELECT * FROM (VALUES
            ('ios_screen_state_events', 'recorded_at', 'iOS screen and lock state changes (ios_screen_state).'),
            ('ios_motion_activity', 'start_date', 'iOS CMMotionActivity samples (ios_motion_activity).'),
            ('ios_pedometer', 'bin_start', 'iOS CMPedometer bins (ios_pedometer).'),
            ('ios_battery', 'recorded_at', 'iOS battery level, state and Low Power Mode (ios_battery).'),
            ('ios_network_path_events', 'recorded_at', 'iOS NWPathMonitor path changes (ios_network_path).'),
            ('ios_sound_classification', 'window_start', 'iOS SoundAnalysis classifier windows; labels only, no audio (ios_sound_classification).'),
            ('ios_user_identification', 'prompted_at', 'iOS who-is-using-the-phone prompts and answers (ios_user_identification).')
        ) AS tables(name, observed_at, description)
    LOOP
        EXECUTE format($sql$ALTER TABLE public.%1$I ADD CONSTRAINT %2$I CHECK (producer_version IS NULL OR (char_length(producer_version) <= 64 AND producer_version ~ ('[' || chr(92) || 's' || chr(92) || 'S]*[^' || chr(92) || 'u0009-' || chr(92) || 'u000D' || chr(92) || 'u0020' || chr(92) || 'u0085' || chr(92) || 'u00A0' || chr(92) || 'u1680' || chr(92) || 'u2000-' || chr(92) || 'u200A' || chr(92) || 'u2028' || chr(92) || 'u2029' || chr(92) || 'u202F' || chr(92) || 'u205F' || chr(92) || 'u3000][' || chr(92) || 's' || chr(92) || 'S]*')))$sql$,
            source.name, source.name || '_producer_version_check');
        EXECUTE format('CREATE INDEX %I ON public.%I USING btree (study_id, participant_id, %I)',
            'idx_' || source.name || '_study_participant_observed', source.name, source.observed_at);
        EXECUTE format('ALTER TABLE public.%I ENABLE ROW LEVEL SECURITY', source.name);
        EXECUTE format('ALTER TABLE ONLY public.%I FORCE ROW LEVEL SECURITY', source.name);
        EXECUTE format($sql$CREATE POLICY %I ON public.%I USING (((SELECT public.chronicle_rls_is_admin()) OR (study_id IN (SELECT public.chronicle_authorized_study_ids())))) WITH CHECK (((SELECT public.chronicle_rls_is_admin()) OR (study_id IN (SELECT public.chronicle_authorized_study_ids()))))$sql$,
            'study_isolation_' || source.name, source.name);
        EXECUTE format($sql$CREATE POLICY %I ON public.%I AS RESTRICTIVE FOR SELECT USING (((SELECT public.chronicle_is_deletion_worker()) OR NOT (COALESCE((study_id)::text IN (SELECT public.chronicle_erasing_study_ids()), false) OR COALESCE(((study_id)::text, participant_id) IN (SELECT erasing.study_id, erasing.participant_id FROM public.chronicle_erasing_participants() erasing), false))))$sql$,
            'deletion_quarantine_' || source.name, source.name);
        EXECUTE format($sql$CREATE POLICY %I ON public.%I AS RESTRICTIVE FOR SELECT USING (((SELECT public.chronicle_is_deletion_worker()) OR NOT COALESCE(((study_id)::text, participant_id) IN (SELECT blocked.study_id, blocked.participant_id FROM public.chronicle_processing_blocked_participants() blocked), false)))$sql$,
            'processing_block_' || source.name, source.name);
        EXECUTE format('CREATE TRIGGER deletion_mutation_guard_insert AFTER INSERT ON public.%I REFERENCING NEW TABLE AS new_rows FOR EACH STATEMENT EXECUTE FUNCTION public.chronicle_guard_participant_mutation()', source.name);
        EXECUTE format('CREATE TRIGGER deletion_mutation_guard_update AFTER UPDATE ON public.%I REFERENCING NEW TABLE AS new_rows FOR EACH STATEMENT EXECUTE FUNCTION public.chronicle_guard_participant_mutation()', source.name);
        EXECUTE format('REVOKE ALL ON TABLE public.%I FROM PUBLIC, chronicle_app, chronicle_admin, chronicle', source.name);
        EXECUTE format('GRANT SELECT,INSERT,DELETE,UPDATE ON TABLE public.%I TO chronicle_app', source.name);
        EXECUTE format('GRANT ALL ON TABLE public.%I TO chronicle_admin', source.name);
        EXECUTE format('GRANT SELECT,INSERT,DELETE,UPDATE ON TABLE public.%I TO chronicle', source.name);
        EXECUTE format('COMMENT ON TABLE public.%I IS %L', source.name, source.description);
    END LOOP;
END
$$;

-- Each acknowledgment names the platform its sources belong to and the build that took the decision. A fresh
-- install has the columns from the table definition already.
ALTER TABLE public.participant_collection_acknowledgment
    ADD COLUMN IF NOT EXISTS platform text,
    ADD COLUMN IF NOT EXISTS build text;

DO $$
DECLARE
    rewritten bigint;
    ios_dropped bigint;
    codes bigint;
    studies_rewritten bigint;
    battery_moved bigint;
    battery_left bigint;
    connectivity_left bigint;
    health_left bigint;
BEGIN
    -- Row security and the erasure guards would otherwise hide or refuse rows of participants being erased; the
    -- migration rewrites every row in place, as the deletion worker may.
    PERFORM set_config('app.is_admin', 'true', true);
    PERFORM set_config('app.is_deletion_worker', 'true', true);

    -- Acknowledgments, by chronicle_collection_decision_v3. The trail is append-only for the application roles; the
    -- migration owner rewrites each row once, with row security lifted for the owner for this statement only.
    CREATE TEMPORARY TABLE v11_ack_decided ON COMMIT DROP AS
        SELECT ack.id, decided.*,
               (SELECT count(*) FROM jsonb_array_elements_text(ack.acknowledged_modules || ack.declined_modules
                                                                || ack.unavailable_modules)) AS old_count
        FROM public.participant_collection_acknowledgment ack
        CROSS JOIN LATERAL public.chronicle_collection_decision_v3(ack.study_id, ack.participant_id,
            ack.evidence_api_key_id, ack.acknowledged_modules, ack.declined_modules, ack.unavailable_modules) decided
        WHERE ack.platform IS NULL;

    ALTER TABLE public.participant_collection_acknowledgment NO FORCE ROW LEVEL SECURITY;
    UPDATE public.participant_collection_acknowledgment ack
    SET platform = decided.platform,
        build = decided.build,
        acknowledged_modules = decided.acknowledged_modules,
        declined_modules = decided.declined_modules,
        unavailable_modules = decided.unavailable_modules
    FROM v11_ack_decided decided
    WHERE ack.id = decided.id;
    GET DIAGNOSTICS rewritten = ROW_COUNT;
    ALTER TABLE public.participant_collection_acknowledgment FORCE ROW LEVEL SECURITY;

    SELECT COALESCE(sum(decided.old_count - (
               SELECT count(*) FROM jsonb_array_elements_text(decided.acknowledged_modules
                                                              || decided.declined_modules
                                                              || decided.unavailable_modules))), 0)
    INTO ios_dropped
    FROM v11_ack_decided decided
    WHERE decided.platform = 'ios';
    RAISE NOTICE 'Rewrote % collection acknowledgments to source ids; % iOS decisions on modules with no iOS source were dropped',
        rewritten, ios_dropped;

    -- Bound enrollment receipts, by chronicle_collection_receipt_v3.
    UPDATE public.participant_form_access_codes code
    SET (enrollment_enabled_modules, enrollment_required_modules) = (
        SELECT translated.enrollment_enabled_modules, translated.enrollment_required_modules
        FROM public.chronicle_collection_receipt_v3(code.study_id, code.enrollment_random_device_id,
            code.enrollment_enabled_modules, code.enrollment_required_modules) translated)
    WHERE code.enrollment_enabled_modules IS NOT NULL;
    GET DIAGNOSTICS codes = ROW_COUNT;
    RAISE NOTICE 'Rewrote % enrollment receipts to source ids', codes;

    -- Every study's DataCollection setting, at its own settingsVersion. The ledger trigger accepts it because the
    -- revision it recorded reads as this setting.
    UPDATE public.studies study
    SET settings = jsonb_set(study.settings, '{DataCollection}',
                             public.chronicle_collection_settings_v3(study.settings -> 'DataCollection'))
    WHERE jsonb_typeof(study.settings -> 'DataCollection') = 'object'
      AND NOT (study.settings -> 'DataCollection' ? 'android');
    GET DIAGNOSTICS studies_rewritten = ROW_COUNT;
    RAISE NOTICE 'Rewrote % study DataCollection settings to version 3', studies_rewritten;

    -- iOS battery rows: a row the iOS upload stored (device_type Ios), or a row with no device type of a participant
    -- whose only devices are iPhones. Its level becomes the 0..1 fraction iOS reports and its charging state the iOS
    -- state; the sample id is the record id (a non-UUID id is mapped to a stable UUID). A row whose device cannot be
    -- named stays in battery_telemetry and is counted.
    CREATE TEMPORARY TABLE v11_ios_battery ON COMMIT DROP AS
        SELECT battery.study_id, battery.participant_id, battery.sample_id,
               COALESCE(battery.random_device_id, (
                   -- The participant's one iPhone; none when they enrolled several.
                   SELECT (array_agg(DISTINCT device.random_device_id))[1] FROM public.devices device
                   WHERE device.study_id = battery.study_id AND device.participant_id = battery.participant_id
                     AND device.device_type = 'Ios'
                   HAVING count(DISTINCT device.random_device_id) = 1)) AS random_device_id
        FROM public.battery_telemetry battery
        WHERE battery.device_type = 'Ios'
           OR (battery.device_type IS NULL AND (
                SELECT bool_and(device.device_type = 'Ios') FROM public.devices device
                WHERE device.study_id = battery.study_id AND device.participant_id = battery.participant_id));

    INSERT INTO public.ios_battery (study_id, participant_id, random_device_id, record_id, recorded_at, timezone,
                                    level, state, low_power_mode, observed_by, producer_version, uploaded_at)
    SELECT battery.study_id, battery.participant_id, moved.random_device_id,
           public.chronicle_collection_ios_battery_record_v3(battery.sample_id),
           battery.sample_timestamp, battery.timezone, battery.level_percent / 100.0,
           CASE battery.charging_state
               WHEN 'DISCHARGING' THEN 'unplugged'
               WHEN 'CHARGING' THEN 'charging'
               WHEN 'FULL' THEN 'full'
               ELSE 'unknown' END,
           battery.low_power_mode, NULL, battery.producer_version, battery.uploaded_at
    FROM public.battery_telemetry battery
    JOIN v11_ios_battery moved
      ON moved.study_id = battery.study_id AND moved.participant_id = battery.participant_id
     AND moved.sample_id = battery.sample_id
    WHERE moved.random_device_id IS NOT NULL
    ON CONFLICT (study_id, participant_id, record_id) DO NOTHING;
    GET DIAGNOSTICS battery_moved = ROW_COUNT;

    DELETE FROM public.battery_telemetry battery
    USING v11_ios_battery moved
    WHERE moved.study_id = battery.study_id AND moved.participant_id = battery.participant_id
      AND moved.sample_id = battery.sample_id AND moved.random_device_id IS NOT NULL
      AND EXISTS (
          SELECT 1 FROM public.ios_battery copied
          WHERE copied.study_id = battery.study_id AND copied.participant_id = battery.participant_id
            AND copied.record_id = public.chronicle_collection_ios_battery_record_v3(battery.sample_id));
    SELECT count(*) INTO battery_left FROM v11_ios_battery WHERE random_device_id IS NULL;
    RAISE NOTICE 'Moved % iOS battery rows to ios_battery; % iOS battery rows name no device and stay in battery_telemetry',
        battery_moved, battery_left;

    -- Rows these tables hold for participants whose only devices are iPhones have no iOS table to move to.
    SELECT count(*) INTO connectivity_left FROM public.connectivity_state_events event
    WHERE (SELECT bool_and(device.device_type = 'Ios') FROM public.devices device
           WHERE device.study_id = event.study_id AND device.participant_id = event.participant_id);
    SELECT count(*) INTO health_left FROM public.health_metrics metric
    WHERE (SELECT bool_and(device.device_type = 'Ios') FROM public.devices device
           WHERE device.study_id = metric.study_id AND device.participant_id = metric.participant_id);
    RAISE NOTICE 'Left % connectivity_state_events rows and % health_metrics rows of iPhone-only participants in place',
        connectivity_left, health_left;
END
$$;

ALTER TABLE public.participant_collection_acknowledgment
    ALTER COLUMN platform SET NOT NULL,
    ALTER COLUMN build SET NOT NULL,
    ADD CONSTRAINT participant_collection_ack_platform_check CHECK (platform IN ('android', 'ios'));

COMMENT ON COLUMN public.participant_collection_acknowledgment.platform IS 'Platform whose collection sources this decision names (android or ios).';
COMMENT ON COLUMN public.participant_collection_acknowledgment.build IS 'Build that took the decision: an Android flavour (amazon, open, research) or an iOS build (app_store, research); V11 inferred it for older rows from the sources decided.';
COMMENT ON COLUMN public.participant_collection_acknowledgment.acknowledged_modules IS 'JSON array of the collection source ids (of this row''s platform) the participant accepted in this snapshot.';
COMMENT ON COLUMN public.participant_collection_acknowledgment.declined_modules IS 'JSON array of the collection source ids (of this row''s platform) the participant declined in this snapshot.';
COMMENT ON COLUMN public.participant_collection_acknowledgment.unavailable_modules IS 'JSON array of the collection source ids (of this row''s platform) this device or build cannot collect; capability evidence, not a decline.';
