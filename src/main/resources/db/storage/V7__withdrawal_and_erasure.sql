-- ParticipantCollectionGate still checks historical capture windows and source decisions.
-- Serialize hard stops with the participant UPDATE, once per batch, before sensor summaries.
CREATE FUNCTION public.chronicle_check_collection() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
    devices_seen integer[];
    participant record;
    locked_devices integer := 0;
BEGIN
    IF TG_ARGV[0] = 'device' THEN
        devices_seen := ARRAY(SELECT DISTINCT device_id FROM arrivals);
    ELSE
        devices_seen := ARRAY(SELECT DISTINCT s.device_id FROM (SELECT DISTINCT stream_id FROM arrivals) a
                              LEFT JOIN public.streams s USING (stream_id));
    END IF;
    FOR participant IN
        SELECT p.study_id, p.participant_id, p.participation_status, p.processing_blocked_at
        FROM public.devices d JOIN public.study_participants p USING (study_id, participant_id)
        WHERE d.device_id = ANY(devices_seen)
        ORDER BY p.study_id, p.participant_id FOR SHARE OF p
    LOOP
        IF participant.processing_blocked_at IS NOT NULL
           OR participant.participation_status IS NULL
           OR participant.participation_status NOT IN ('ENROLLED', 'PAUSED', 'COLLECTION_COMPLETED') THEN
            RAISE check_violation USING MESSAGE = 'Participant collection stopped';
        END IF;
        -- A study erasure fences every device, even if individual statuses remain ENROLLED.
        IF to_regclass('public.data_deletion_operations') IS NOT NULL THEN
            IF EXISTS (SELECT FROM public.data_deletion_operations
                       WHERE study_id = participant.study_id
                         AND mode = 'STUDY_ERASURE' AND status NOT IN ('PREVIEW','CANCELLED')) THEN
                RAISE check_violation USING MESSAGE = 'Study collection stopped';
            END IF;
            IF EXISTS (SELECT FROM public.data_deletion_operations d
                       WHERE d.study_id = participant.study_id AND d.participant_id = participant.participant_id
                         AND d.mode = 'COLLECTED_DATA_PURGE' AND d.status IN ('ERASING','VERIFYING','FAILED')) THEN
                RAISE check_violation USING MESSAGE = 'Participant purge in progress';
            END IF;
        END IF;
        locked_devices := locked_devices + 1;
    END LOOP;
    IF locked_devices <> cardinality(devices_seen) THEN
        RAISE check_violation USING MESSAGE = 'Missing collection participant';
    END IF;
    RETURN NULL;
END
$$;
REVOKE ALL ON FUNCTION public.chronicle_check_collection() FROM PUBLIC;

-- Only the new storage families. Keep Screen Time lookups after their captures.
CREATE FUNCTION public.chronicle_stream_children() RETURNS text[]
LANGUAGE sql IMMUTABLE AS $$
    SELECT ARRAY[
        'android_sensor_bursts', 'android_usage_events', 'android_battery_readings',
        'android_interaction_events', 'android_audio_events', 'android_audio_content_events',
        'android_notification_events', 'android_sleep_events', 'android_activity_recognition_events',
        'android_health_metrics', 'android_connectivity_events', 'android_network_usage_buckets',
        'android_settings_snapshots', 'ios_screen_time_captures', 'ios_screen_state_events',
        'ios_motion_activities', 'ios_pedometer_bins', 'ios_battery_readings',
        'ios_network_path_events', 'ios_sound_classifications', 'ios_user_identifications',
        'upload_diagnostics', 'release_spans', 'android_system_events', 'android_in_app_sections',
        'android_shared_device_use', 'android_notifications', 'screen_time_items'
    ]
$$;
REVOKE ALL ON FUNCTION public.chronicle_stream_children() FROM PUBLIC;

DO $$
DECLARE
    family text;
BEGIN
    FOREACH family IN ARRAY public.chronicle_stream_children() || ARRAY['streams','uploads','upload_loss_counts']
    LOOP
        EXECUTE format('CREATE TRIGGER check_collection AFTER INSERT ON public.%I
            REFERENCING NEW TABLE AS arrivals FOR EACH STATEMENT
            EXECUTE FUNCTION public.chronicle_check_collection(%L)', family,
            CASE WHEN family IN ('streams','uploads','upload_loss_counts') THEN 'device' ELSE 'stream' END);
    END LOOP;
END
$$;
CREATE TRIGGER check_collection_update AFTER UPDATE ON public.upload_loss_counts
    REFERENCING NEW TABLE AS arrivals FOR EACH STATEMENT
    EXECUTE FUNCTION public.chronicle_check_collection('device');

-- Whole bursts can lose their last stream on cutoff. Keep only the retry identity,
-- independent of stream lifetimes, until full participant or study erasure.
CREATE TABLE public.sensor_erasure_tombstones (
    device_id integer NOT NULL REFERENCES public.devices (device_id),
    source_id smallint NOT NULL REFERENCES public.sources,
    capture_seq bigint NOT NULL CHECK (capture_seq >= 0),
    PRIMARY KEY (device_id, source_id, capture_seq)
) USING tde_heap;
ALTER TABLE public.sensor_erasure_tombstones ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.sensor_erasure_tombstones FORCE ROW LEVEL SECURITY;
CREATE POLICY visible_sensor_erasures ON public.sensor_erasure_tombstones FOR SELECT USING (
    device_id IN (SELECT device_id FROM public.devices)
);
GRANT SELECT ON public.sensor_erasure_tombstones TO chronicle_app;

-- Hash the phone UUID with the device ID. A native UUIDv7 would retain the capture clock.
CREATE TABLE public.ios_battery_erasure_tombstones (
    device_id integer NOT NULL REFERENCES public.devices (device_id),
    id_hash bytea NOT NULL CHECK (octet_length(id_hash) = 32),
    PRIMARY KEY (device_id, id_hash)
) USING tde_heap;
ALTER TABLE public.ios_battery_erasure_tombstones ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.ios_battery_erasure_tombstones FORCE ROW LEVEL SECURITY;
CREATE POLICY visible_battery_erasures ON public.ios_battery_erasure_tombstones FOR SELECT USING (
    device_id IN (SELECT device_id FROM public.devices)
);
GRANT SELECT ON public.ios_battery_erasure_tombstones TO chronicle_app;

-- Mirror ChronicleDataAssetRegistry capture times. A shared upload and client retry IDs
-- must survive exactly as long as their retained observations, regardless of receipt time.
CREATE FUNCTION public.chronicle_purge_storage(stream_ids bigint[], device_ids integer[], cutoff timestamptz)
RETURNS jsonb LANGUAGE plpgsql SET search_path = pg_catalog, pg_temp AS $$
DECLARE
    family text;
    observed text;
    predicate text;
    residual boolean;
    removed bigint;
    counts jsonb := '{}';
    survivors text[] := '{}';
    active_streams bigint[];
BEGIN
    FOREACH family IN ARRAY array_remove(public.chronicle_stream_children(), 'screen_time_items') LOOP
        observed := CASE family
            WHEN 'android_sensor_bursts' THEN 'burst_end'
            WHEN 'android_usage_events' THEN 'occurred_at'
            WHEN 'android_sleep_events' THEN 'CASE WHEN event_type = 1 THEN segment_start_at ELSE recorded_at END'
            WHEN 'android_health_metrics' THEN 'period_start_at'
            WHEN 'android_network_usage_buckets' THEN 'bucket_start_at'
            WHEN 'ios_screen_time_captures' THEN 'least(recorded_at, observation_start_at)'
            WHEN 'ios_motion_activities' THEN 'activity_start_at'
            WHEN 'ios_pedometer_bins' THEN 'bin_start_at'
            WHEN 'ios_sound_classifications' THEN 'window_start_at'
            WHEN 'ios_user_identifications' THEN 'prompted_at'
            WHEN 'android_shared_device_use' THEN 'prompted_at'
            WHEN 'upload_diagnostics' THEN 'last_occurred_at'
            WHEN 'release_spans' THEN 'first_captured_at'
            ELSE 'recorded_at' END;
        predicate := format('FROM public.%I WHERE stream_id = ANY($1) AND ((%s) >= $2) IS NOT TRUE', family, observed);
        IF family = 'android_sensor_bursts' THEN
            -- Negative sequences are internal JSON sample groups, never phone burst identities.
            WITH erased AS (
                DELETE FROM public.android_sensor_bursts
                WHERE stream_id = ANY(stream_ids) AND (burst_end >= cutoff) IS NOT TRUE
                RETURNING stream_id, capture_seq
            ), marked AS (
                INSERT INTO public.sensor_erasure_tombstones (device_id, source_id, capture_seq)
                SELECT s.device_id, s.source_id, e.capture_seq FROM erased e
                JOIN public.streams s USING (stream_id) WHERE e.capture_seq >= 0
            )
            SELECT count(*) INTO removed FROM erased;
        ELSIF family = 'ios_battery_readings' THEN
            WITH erased AS (
                DELETE FROM public.ios_battery_readings
                WHERE stream_id = ANY(stream_ids) AND (recorded_at >= cutoff) IS NOT TRUE
                RETURNING stream_id, record_id
            )
            INSERT INTO public.ios_battery_erasure_tombstones (device_id, id_hash)
            SELECT s.device_id, sha256(int4send(s.device_id) || uuid_send(coalesce(c.client_id::uuid, e.record_id)))
            FROM erased e JOIN public.streams s USING (stream_id)
            LEFT JOIN public.client_record_ids c USING (stream_id, record_id);
            GET DIAGNOSTICS removed = ROW_COUNT;
        ELSE
            EXECUTE 'DELETE ' || predicate USING stream_ids, cutoff;
            GET DIAGNOSTICS removed = ROW_COUNT;
        END IF;
        counts := counts || jsonb_build_object(family, removed);
        EXECUTE 'SELECT EXISTS (SELECT ' || predicate || ')' INTO residual USING stream_ids, cutoff;
        IF residual THEN RAISE check_violation USING MESSAGE = 'Purge left observations before the cutoff'; END IF;
        survivors := array_append(survivors, format(
            'SELECT stream_id, upload_id, %s AS record_id FROM public.%I WHERE stream_id = ANY($1)',
            CASE WHEN family = 'android_sensor_bursts' THEN 'NULL::uuid' ELSE 'record_id' END, family));
    END LOOP;

    DELETE FROM public.screen_time_items i WHERE stream_id = ANY(stream_ids)
        AND NOT EXISTS (SELECT FROM public.ios_screen_time_captures c
                        WHERE (c.stream_id,c.screen_time_item_id) = (i.stream_id,i.screen_time_item_id));
    GET DIAGNOSTICS removed = ROW_COUNT;
    counts := counts || jsonb_build_object('screen_time_items', removed);
    -- SensorBurstCodec prefixes trimmed frames with six bytes and a little-endian position bitmap.
    DELETE FROM public.client_sensor_ids i WHERE stream_id = ANY(stream_ids)
        AND NOT EXISTS (SELECT FROM public.android_sensor_bursts b
            WHERE (b.stream_id,b.capture_seq) = (i.stream_id,i.capture_seq)
              AND CASE WHEN b.quality_flags & 4 = 0 THEN true
                       ELSE get_bit(b.payload, 48 + i.original_position) = 1 END);
    GET DIAGNOSTICS removed = ROW_COUNT;
    counts := counts || jsonb_build_object('client_sensor_ids', removed);
    EXECUTE format('WITH kept AS MATERIALIZED (%s), ids AS (
        DELETE FROM public.client_record_ids i WHERE stream_id = ANY($1)
          AND NOT EXISTS (SELECT FROM kept k WHERE (k.stream_id,k.record_id) = (i.stream_id,i.record_id)) RETURNING 1
    ), receipts AS (
        DELETE FROM public.uploads u WHERE device_id = ANY($2)
          AND NOT EXISTS (SELECT FROM kept k WHERE k.upload_id = u.upload_id) RETURNING 1
    ) SELECT ARRAY(SELECT DISTINCT stream_id FROM kept),
             $3 || jsonb_build_object(''uploads'', (SELECT count(*) FROM receipts),
                                      ''client_record_ids'', (SELECT count(*) FROM ids))',
        array_to_string(survivors, ' UNION ALL ')) INTO active_streams, counts USING stream_ids, device_ids, counts;
    -- Sensor summary triggers rebuild surviving days when bursts are trimmed or removed.
    FOREACH family IN ARRAY ARRAY['stream_days','stream_status','streams'] LOOP
        EXECUTE format('DELETE FROM public.%I WHERE stream_id = ANY($1) AND stream_id <> ALL($2)', family)
            USING stream_ids, active_streams;
        GET DIAGNOSTICS removed = ROW_COUNT;
        counts := counts || jsonb_build_object(family, removed);
    END LOOP;
    DELETE FROM public.upload_loss_counts WHERE device_id = ANY(device_ids)
        AND count_day::timestamp AT TIME ZONE 'UTC' < cutoff;
    GET DIAGNOSTICS removed = ROW_COUNT;
    RETURN counts || jsonb_build_object('upload_loss_counts', removed);
END $$;
REVOKE ALL ON FUNCTION public.chronicle_purge_storage(bigint[],integer[],timestamptz) FROM PUBLIC;

-- Privileged worker step only, after external consent-log durability. Never infer erase
-- permission from a withdrawal. Return deletion counts to the caller for its proof.
CREATE FUNCTION public.chronicle_erase_storage(p_operation uuid, p_lease uuid) RETURNS jsonb
LANGUAGE plpgsql SECURITY INVOKER SET search_path = pg_catalog, pg_temp SET row_security = off AS $$
DECLARE
    target record;
    device_ids integer[];
    stream_ids bigint[];
    family text;
    removed bigint;
    counts jsonb := '{}';
    archived jsonb := '{}';
BEGIN
    -- FOR UPDATE fixes the lease token and deadline, but waiting on other rows consumes lease time.
    SELECT * INTO STRICT target
    FROM public.data_deletion_operations
    WHERE operation_id = p_operation AND status = 'ERASING'
      AND ((mode IN ('WITHDRAW_AND_ERASE','COLLECTED_DATA_PURGE') AND participant_id IS NOT NULL)
           OR (mode = 'STUDY_ERASURE' AND participant_id IS NULL))
      AND worker_lease_token = p_lease AND worker_lease_expires_at > clock_timestamp()
    FOR UPDATE;
    IF target.mode = 'STUDY_ERASURE' THEN
        -- A retry can run after the controls worker already removed the study.
        PERFORM FROM public.study_participants WHERE study_id = target.study_id ORDER BY participant_id FOR UPDATE;
    ELSE
        PERFORM FROM public.study_participants
        WHERE study_id = target.study_id AND participant_id = target.participant_id
          AND (target.mode = 'COLLECTED_DATA_PURGE' OR participation_status IN ('NOT_ENROLLED','ERASED')
               OR processing_blocked_at IS NOT NULL)
        FOR UPDATE;
        IF NOT FOUND THEN
            RAISE check_violation USING MESSAGE = 'Participant collection must be stopped before erasure';
        END IF;
    END IF;
    device_ids := ARRAY(SELECT device_id FROM public.devices
        WHERE study_id = target.study_id AND (target.mode = 'STUDY_ERASURE' OR participant_id = target.participant_id)
        ORDER BY device_id FOR UPDATE);
    stream_ids := ARRAY(SELECT stream_id FROM public.streams
        WHERE study_id = target.study_id AND (target.mode = 'STUDY_ERASURE' OR participant_id = target.participant_id)
        ORDER BY stream_id FOR UPDATE);

    IF target.worker_lease_expires_at <= clock_timestamp() THEN
        RAISE no_data_found USING MESSAGE = 'Erasure lease expired while locking storage';
    END IF;
    -- Derived alerts can refer to erased data even when no device ever uploaded.
    DELETE FROM public.participant_alerts WHERE study_id = target.study_id
        AND (target.mode = 'STUDY_ERASURE' OR participant_id = target.participant_id);
    GET DIAGNOSTICS removed = ROW_COUNT;
    IF EXISTS (SELECT FROM public.participant_alerts WHERE study_id = target.study_id
        AND (target.mode = 'STUDY_ERASURE' OR participant_id = target.participant_id)) THEN
        RAISE check_violation USING MESSAGE = 'Erasure left participant alerts';
    END IF;
    counts := counts || jsonb_build_object('participant_alerts', removed);
    IF target.mode = 'COLLECTED_DATA_PURGE' THEN
        IF to_regnamespace('chronicle_v17') IS NOT NULL OR to_regclass('public.v17_record_identity') IS NOT NULL THEN
            RAISE feature_not_supported USING MESSAGE = 'Cutoff purge requires fresh storage';
        END IF;
        counts := counts || public.chronicle_purge_storage(stream_ids, device_ids, target.started_at);
        IF target.worker_lease_expires_at <= clock_timestamp() THEN
            RAISE no_data_found USING MESSAGE = 'Purge lease expired during deletion';
        END IF;
        RETURN counts;
    END IF;
    FOREACH family IN ARRAY public.chronicle_stream_children() || ARRAY['stream_days','stream_status','streams']
    LOOP
        EXECUTE format('DELETE FROM public.%I WHERE stream_id = ANY($1)', family) USING stream_ids;
        GET DIAGNOSTICS removed = ROW_COUNT;
        counts := counts || jsonb_build_object(family, removed);
    END LOOP;
    FOREACH family IN ARRAY ARRAY['sensor_erasure_tombstones','ios_battery_erasure_tombstones','upload_loss_counts','uploads']
    LOOP
        EXECUTE format('DELETE FROM public.%I WHERE device_id = ANY($1)', family) USING device_ids;
        GET DIAGNOSTICS removed = ROW_COUNT;
        counts := counts || jsonb_build_object(family, removed);
    END LOOP;
    IF EXISTS (SELECT FROM public.sensor_erasure_tombstones WHERE device_id = ANY(device_ids)) THEN
        RAISE check_violation USING MESSAGE = 'Erasure left sensor tombstones';
    END IF;
    IF EXISTS (SELECT FROM public.ios_battery_erasure_tombstones WHERE device_id = ANY(device_ids)) THEN
        RAISE check_violation USING MESSAGE = 'Erasure left battery tombstones';
    END IF;
    -- The transition keeps a restricted archive, even for rows with no stream.
    -- Delete it only after target cleanup has released its evidence references.
    IF to_regnamespace('chronicle_v17') IS NULL AND to_regclass('public.v17_record_identity') IS NOT NULL THEN
        RAISE check_violation USING MESSAGE = 'Missing V17 archive on transitioned database';
    END IF;
    IF to_regnamespace('chronicle_v17') IS NOT NULL THEN
        FOR family IN SELECT source FROM chronicle_v17.record_families
            UNION ALL VALUES ('android_sensor_data'), ('chronicle_usage_events'),
                             ('ios_screen_time_usage'), ('upload_diagnostics')
        LOOP
            EXECUTE format('DELETE FROM chronicle_v17.%I WHERE study_id::uuid = $1 AND ($3 OR participant_id = $2)', family)
                USING target.study_id, target.participant_id, target.mode = 'STUDY_ERASURE';
            GET DIAGNOSTICS removed = ROW_COUNT;
            archived := archived || jsonb_build_object(family, removed);
        END LOOP;
        IF (SELECT count(*) FROM jsonb_object_keys(archived)) <> 22 THEN
            RAISE check_violation USING MESSAGE = 'Incomplete V17 archive inventory';
        END IF;
        IF target.mode = 'STUDY_ERASURE' THEN
            -- Match the study worker's removal of UUID diagnostic tombstones.
            DELETE FROM chronicle_v17.diagnostic_text_erasures WHERE study_id = target.study_id;
            GET DIAGNOSTICS removed = ROW_COUNT;
            counts := counts || jsonb_build_object('diagnostic_text_erasures', removed);
        END IF;
        counts := counts || jsonb_build_object('chronicle_v17', archived);
    END IF;
    IF target.worker_lease_expires_at <= clock_timestamp() THEN
        RAISE no_data_found USING MESSAGE = 'Erasure lease expired during deletion';
    END IF;
    RETURN counts;
END
$$;
REVOKE ALL ON FUNCTION public.chronicle_erase_storage(uuid,uuid) FROM PUBLIC;
