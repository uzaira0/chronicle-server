-- The archive stays authoritative until both the reconstructed V17 row and the
-- projected PG19 row match. Evidence is supplied only by the offline verifier.
CREATE VIEW chronicle_v17.record_families (source, destination, source_name, family, platform, renames)
WITH (security_invoker = true) AS VALUES
    ('battery_telemetry', 'android_battery_readings', 'android_battery', 5, 'android',
        '{"low_power_mode":"is_low_power_mode"}'::jsonb),
    ('interaction_events', 'android_interaction_events', 'android_accessibility_interaction', 6, 'android',
        '{"node_bounds_left":"node_bounds_left_pixels",
        "node_bounds_top":"node_bounds_top_pixels",
        "node_bounds_right":"node_bounds_right_pixels",
        "node_bounds_bottom":"node_bounds_bottom_pixels",
        "raw_x":"raw_x_pixels",
        "raw_y":"raw_y_pixels",
        "screen_width":"screen_width_pixels",
        "screen_height":"screen_height_pixels",
        "scroll_delta_x":"scroll_delta_x_pixels",
        "scroll_delta_y":"scroll_delta_y_pixels",
        "event_time_millis":"event_uptime_millis",
        "dwell_millis_since_prev":"dwell_since_previous_millis",
        "scroll_velocity_x":"scroll_velocity_x_pixels_per_second",
        "scroll_velocity_y":"scroll_velocity_y_pixels_per_second",
        "scroll_reversed":"is_scroll_reversed"}'::jsonb),
    ('app_audio_activity', 'android_audio_events', 'android_audio_activity', 7, 'android',
        '{"audio_active":"is_audio_active",
        "route_connected":"is_route_connected",
        "max_media_volume":"media_volume_max",
        "dnd_active":"is_dnd_active",
        "call_active":"is_call_active"}'::jsonb),
    ('app_audio_content', 'android_audio_content_events', 'android_audio_content', 8, 'android', '{}'::jsonb),
    ('notification_activity', 'android_notification_events', 'android_notification_activity', 9, 'android',
        '{"ongoing":"is_ongoing"}'::jsonb),
    ('sleep_events', 'android_sleep_events', 'android_sleep_segments', 10, 'android',
        '{"segment_start_millis":"segment_start_at",
        "segment_end_millis":"segment_end_at",
        "confidence":"confidence_percent",
        "light":"light_level",
        "motion":"motion_level"}'::jsonb),
    ('activity_recognition_events', 'android_activity_recognition_events', 'android_activity_recognition', 11, 'android',
        '{"confidence":"confidence_percent"}'::jsonb),
    ('health_metrics', 'android_health_metrics', 'android_health_connect', 12, 'android',
        '{"start_millis":"period_start_at",
        "end_millis":"period_end_at"}'::jsonb),
    ('connectivity_state_events', 'android_connectivity_events', 'android_connectivity', 13, 'android',
        '{"connected":"is_connected",
        "metered":"is_metered",
        "validated":"is_validated"}'::jsonb),
    ('app_network_usage', 'android_network_usage_buckets', 'android_app_network_usage', 14, 'android',
        '{"bucket_start_millis":"bucket_start_at",
        "bucket_end_millis":"bucket_end_at"}'::jsonb),
    ('device_settings', 'android_settings_snapshots', 'android_device_settings', 4, 'android',
        '{"dark_mode":"is_dark_mode",
        "accessibility_enabled":"is_accessibility_enabled",
        "dnd_active":"is_dnd_active",
        "battery_saver":"is_battery_saver",
        "auto_rotate":"is_auto_rotate",
        "location_services_enabled":"is_location_enabled",
        "screen_brightness_auto":"is_screen_brightness_auto"}'::jsonb),
    ('ios_screen_state_events', 'ios_screen_state_events', 'ios_screen_state', 16, 'ios', '{}'::jsonb),
    ('ios_motion_activity', 'ios_motion_activities', 'ios_motion_activity', 17, 'ios',
        '{"start_date":"activity_start_at",
        "stationary":"is_stationary",
        "walking":"is_walking",
        "running":"is_running",
        "automotive":"is_automotive",
        "cycling":"is_cycling",
        "unknown":"is_unknown"}'::jsonb),
    ('ios_pedometer', 'ios_pedometer_bins', 'ios_pedometer', 18, 'ios',
        '{"bin_start":"bin_start_at",
        "bin_end":"bin_end_at",
        "average_active_pace":"average_active_pace_seconds_per_meter"}'::jsonb),
    ('ios_battery', 'ios_battery_readings', 'ios_battery', 19, 'ios',
        '{"low_power_mode":"is_low_power_mode"}'::jsonb),
    ('ios_network_path_events', 'ios_network_path_events', 'ios_network_path', 20, 'ios', '{}'::jsonb),
    ('ios_sound_classification', 'ios_sound_classifications', 'ios_sound_classification', 21, 'ios',
        '{"window_start":"window_start_at"}'::jsonb),
    ('ios_user_identification', 'ios_user_identifications', 'ios_user_identification', 22, 'ios', '{}'::jsonb);

CREATE TABLE public.v17_record_evidence (
    source text NOT NULL,
    legacy_row_id bigint NOT NULL CHECK (legacy_row_id > 0),
    source_sha256 bytea NOT NULL CHECK (octet_length(source_sha256) = 32),
    stream_id bigint NOT NULL REFERENCES public.streams ON DELETE CASCADE,
    upload_id bigint NOT NULL REFERENCES public.uploads ON DELETE CASCADE,
    receipt_sha256 bytea NOT NULL CHECK (octet_length(receipt_sha256) = 32),
    build_id integer NOT NULL REFERENCES public.builds,
    build_sha256 bytea NOT NULL CHECK (octet_length(build_sha256) = 32),
    random_device_id uuid NOT NULL,
    producer_version text,
    -- Keys are V17 timestamp column names. Each non-null instant requires
    -- captured [UTC offset in seconds, nanoseconds below one microsecond].
    clocks jsonb NOT NULL CHECK (jsonb_typeof(clocks) = 'object'),
    PRIMARY KEY (source, legacy_row_id)
) USING tde_heap;

-- Replacing a staging row must never mint a second identity for the original.
CREATE TABLE public.v17_record_identity (
    source text NOT NULL,
    legacy_row_id bigint NOT NULL,
    stream_id bigint NOT NULL REFERENCES public.streams ON DELETE CASCADE,
    original_id text,
    producer_version text,
    record_id uuid NOT NULL,
    evidence_sha256 bytea NOT NULL CHECK (octet_length(evidence_sha256) = 32),
    target_sha256 bytea NOT NULL CHECK (octet_length(target_sha256) = 32),
    PRIMARY KEY (source, legacy_row_id),
    UNIQUE (stream_id, record_id)
) USING tde_heap;
REVOKE ALL ON public.v17_record_evidence, public.v17_record_identity FROM PUBLIC, chronicle, chronicle_admin, chronicle_app, chronicle_maintenance;

CREATE FUNCTION chronicle_v17.encode_value(field text, label text) RETURNS smallint
LANGUAGE plpgsql STABLE STRICT SET search_path = pg_catalog, pg_temp AS $$
DECLARE
    result smallint;
BEGIN
    SELECT code INTO result FROM public.code_values WHERE code_list = field AND name = label;
    IF NOT FOUND THEN
        RAISE check_violation USING MESSAGE = 'Unmapped observation code for ' || field;
    END IF;
    RETURN result;
END $$;

-- Derive both directions from the same column map, using native types. JSON
-- round trips would lose the sign of zero and can alter numeric precision.
DO $install$
DECLARE
    f record;
    a record;
    col text;
    field text;
    suffix text;
    forward_expr text;
    reverse_expr text;
    target_type regtype;
    observed text;
    identifier text;
    columns text[];
    absent text[];
    expressions text[];
    restored text[];
    predicates text;
    projection text;
    clocks text;
    key_clock text;
    mapped text[] := '{}';
BEGIN
    FOR f IN SELECT * FROM chronicle_v17.record_families LOOP
        columns := ARRAY['stream_id', 'upload_id', 'record_id', 'build_id', 'zone_id'];
        expressions := ARRAY['p.stream_id','p.upload_id','(SELECT m.record_id FROM public.v17_record_identity m
            WHERE m.source = p.source AND m.legacy_row_id = p.legacy_row_id)','p.build_id','z.zone_id'];
        restored := '{}';
        predicates := '';
        identifier := CASE WHEN f.platform = 'ios' THEN 'record_id'
                           WHEN f.source = 'battery_telemetry' THEN 'sample_id' ELSE 'event_id' END;
        observed := CASE WHEN f.platform = 'ios' THEN 'recorded_at' ELSE 'sample_timestamp' END;
        FOR a IN SELECT attname::text AS key, atttypid::regtype AS typ
                 FROM pg_attribute WHERE attrelid = format('chronicle_v17.%I', f.source)::regclass
                 AND attnum > 0 AND NOT attisdropped ORDER BY attnum LOOP
            col := coalesce(f.renames ->> a.key, a.key);
            IF a.key = observed THEN col := 'recorded_at'; END IF;
            forward_expr := format('v.%I', a.key);
            reverse_expr := format('t.%I', col);
            CASE
                WHEN a.key = 'legacy_row_id' THEN reverse_expr := 'p.legacy_row_id';
                WHEN a.key = 'study_id' THEN reverse_expr := 's.study_id';
                WHEN a.key = 'participant_id' THEN reverse_expr := 's.participant_id';
                WHEN a.key = identifier THEN reverse_expr := format('p.original_id::%s', a.typ);
                WHEN a.key = 'random_device_id' THEN
                    predicates := predicates || ' AND v.random_device_id = d.random_device_id';
                    reverse_expr := 'd.random_device_id';
                WHEN a.key = 'device_type' THEN
                    predicates := predicates || ' AND v.device_type = d.device_type';
                    reverse_expr := 'd.device_type';
                WHEN a.key = 'producer_version' THEN
                    predicates := predicates || ' AND v.producer_version IS NOT DISTINCT FROM p.producer_version';
                    reverse_expr := 'p.producer_version';
                WHEN a.key = 'timezone' THEN reverse_expr := 'z.name';
                WHEN a.key = 'uploaded_at' THEN reverse_expr := 'u.received_at';
                ELSE
                    IF a.key = 'level_percent' THEN
                        -- A V17 percentage proves only a ratio over 100.
                        col := 'battery_level';
                        columns := columns || ARRAY['battery_scale'];
                        expressions := expressions || ARRAY['100'];
                        reverse_expr := 't.battery_level';
                    END IF;
                    IF f.source = 'ios_user_identification' AND a.key = 'answer' THEN
                        -- Only the two legacy choices and an explicit nonresponse are reversible.
                        predicates := predicates || $answer$
                            AND v.answer IN ('participant', 'someone_else', 'no_answer')
                            AND (v.answer = 'no_answer') = (v.answered_at IS NULL)$answer$;
                        forward_expr := $answer$CASE v.answer WHEN 'participant' THEN 'Study Participant'
                            WHEN 'someone_else' THEN 'Someone Else' END$answer$;
                        reverse_expr := $answer$CASE t.answer WHEN 'Study Participant' THEN 'participant'
                            WHEN 'Someone Else' THEN 'someone_else' ELSE 'no_answer' END$answer$;
                    END IF;
                    SELECT atttypid INTO STRICT target_type FROM pg_attribute
                    WHERE attrelid = format('public.%I', f.destination)::regclass AND attname = col AND NOT attisdropped;
                    field := f.source || '.' || a.key;
                    IF target_type = 'smallint'::regtype AND a.typ = 'text'::regtype THEN
                        forward_expr := format('chronicle_v17.encode_value(%L, v.%I)', field, a.key);
                        reverse_expr := format('(SELECT name FROM public.code_values WHERE code_list=%L AND code=t.%I)', field, col);
                    ELSIF target_type = 'smallint[]'::regtype AND a.typ = 'text[]'::regtype THEN
                        forward_expr := format('ARRAY(SELECT chronicle_v17.encode_value(%L, x)
                            FROM unnest(v.%I) WITH ORDINALITY AS e(x,n) ORDER BY n)', field, a.key);
                        reverse_expr := format('ARRAY(SELECT c.name FROM unnest(t.%I) WITH ORDINALITY AS e(x,n)
                            LEFT JOIN public.code_values c ON c.code_list=%L AND c.code=x ORDER BY n)', col, field);
                    ELSIF target_type = 'timestamptz'::regtype THEN
                        IF a.typ = 'bigint'::regtype THEN
                            forward_expr := format('timestamptz ''epoch'' + (v.%I::text || '' milliseconds'')::interval', a.key);
                            reverse_expr := format('(extract(epoch FROM t.%I)*1000)::bigint', col);
                        END IF;
                        suffix := left(col, -3);
                        columns := columns || ARRAY[CASE WHEN col = 'recorded_at' THEN 'offset_seconds'
                            ELSE suffix || '_offset_seconds' END, suffix || '_ns'];
                        -- PostgreSQL's current zone rules cannot establish what the device observed.
                        predicates := predicates || format(' AND CASE WHEN v.%1$I IS NULL
                            THEN NOT (p.clocks ? %1$L)
                            ELSE jsonb_array_length(p.clocks -> %1$L) = 2
                             AND jsonb_typeof(p.clocks -> %1$L -> 0) = ''number''
                             AND jsonb_typeof(p.clocks -> %1$L -> 1) = ''number'' END', a.key);
                        expressions := expressions || ARRAY[
                            format('(p.clocks -> %L ->> 0)::integer', a.key),
                            format('(p.clocks -> %L ->> 1)::smallint', a.key)];
                    ELSIF target_type <> a.typ THEN
                        RAISE EXCEPTION 'No conversion for % (% to %)', field, a.typ, target_type;
                    END IF;
                    columns := array_append(columns, col);
                    expressions := array_append(expressions, forward_expr);
            END CASE;
            restored := array_append(restored, reverse_expr);
        END LOOP;

        -- V17 had scheduled battery samples and settings snapshots only. It recorded none of
        -- the new device fields. Name them explicitly so an unknown destination column still fails.
        IF f.source IN ('battery_telemetry', 'device_settings') THEN
            columns := array_append(columns, 'trigger');
            expressions := array_append(expressions, '1::smallint'); -- SAMPLE or SNAPSHOT
        END IF;
        absent := CASE f.source
            WHEN 'connectivity_state_events' THEN ARRAY['is_airplane_mode']
            WHEN 'device_settings' THEN ARRAY[
                'screen_timeout_millis', 'screen_width_pixels', 'screen_height_pixels', 'screen_density_dpi',
                'screen_xdpi', 'screen_ydpi', 'display_rotation', 'is_stay_awake_while_charging',
                'is_auto_time', 'is_auto_time_zone', 'is_screen_lock_set', 'is_chronicle_battery_optimized',
                'is_data_saver_enabled', 'configuration_changes', 'home_screen_app']
            ELSE ARRAY[]::text[] END;
        columns := columns || absent;
        expressions := expressions || array_fill('NULL'::text, ARRAY[cardinality(absent)]);

        SELECT string_agg(expressions[array_position(columns, attname::text)], ', ' ORDER BY attnum),
               string_agg(expressions[array_position(columns, attname::text)], ', ' ORDER BY attnum)
                   FILTER (WHERE atttypid = 'timestamptz'::regtype)
        INTO STRICT projection, clocks
        FROM pg_attribute WHERE attrelid = format('public.%I', f.destination)::regclass
            AND attnum > 0 AND NOT attisdropped
        HAVING count(*) = cardinality(columns) AND bool_and(attname::text = ANY(columns));
        key_clock := CASE f.source WHEN 'health_metrics' THEN 'period_start_at'
                                   WHEN 'app_network_usage' THEN 'bucket_start_at' ELSE 'recorded_at' END;

        EXECUTE format($sql$
            CREATE VIEW chronicle_v17.input_%1$I WITH (security_invoker = true) AS
            SELECT v.legacy_row_id, s.study_id, s.participant_id, v.%2$I::text AS original_id,
                   ROW(%3$s)::public.%4$I AS projected, least(%5$s) AS earliest,
                   %6$s AS key_time
            FROM chronicle_v17.%1$I v
            JOIN public.v17_record_evidence p ON p.source = %1$L AND p.legacy_row_id = v.legacy_row_id
            JOIN public.streams s ON s.stream_id = p.stream_id
                AND s.study_id::text = v.study_id::text AND s.participant_id = v.participant_id
            JOIN public.sources src ON src.source_id = s.source_id AND src.name = %7$L
            JOIN public.devices d ON d.device_id = s.device_id AND d.random_device_id = p.random_device_id
                AND lower(d.device_type) = %8$L
            JOIN public.builds b ON b.build_id = p.build_id AND b.platform = %8$L
            JOIN public.uploads u ON u.device_id = s.device_id AND u.upload_id = p.upload_id
                AND u.received_at = v.uploaded_at AND u.family = %9$s AND u.records_stored > 0
            JOIN public.time_zones z ON z.name = v.timezone
            WHERE sha256(record_send(v)) = p.source_sha256 AND sha256(record_send(b)) = p.build_sha256
              AND sha256(record_send(u)) = p.receipt_sha256 %10$s
        $sql$, f.source, identifier, projection, f.destination, clocks,
            expressions[array_position(columns, key_clock)], f.source_name, f.platform, f.family, predicates);

        -- Export only from the replacement and its sidecar, never from the archived row.
        EXECUTE format($sql$
            CREATE VIEW chronicle_v17.export_%1$I WITH (security_invoker = true) AS
            SELECT (ROW(%2$s)::chronicle_v17.%1$I).*
            FROM public.%3$I t JOIN public.v17_record_identity p USING (stream_id, record_id)
            JOIN public.streams s USING (stream_id)
            JOIN public.devices d ON d.device_id = s.device_id
            JOIN public.time_zones z ON z.zone_id = t.zone_id
            JOIN public.uploads u ON u.upload_id = t.upload_id
            WHERE p.source = %1$L
        $sql$, f.source, array_to_string(restored, ', '), f.destination);

        EXECUTE format($sql$
            CREATE VIEW chronicle_v17.valid_%1$I WITH (security_invoker = true) AS
            SELECT p.source, p.legacy_row_id
            FROM public.v17_record_identity p JOIN public.%2$I t USING (stream_id, record_id)
            JOIN public.v17_record_evidence e ON e.source = p.source AND e.legacy_row_id = p.legacy_row_id
                AND sha256(record_send(e)) = p.evidence_sha256
            JOIN chronicle_v17.input_%1$I i ON i.legacy_row_id = p.legacy_row_id
            JOIN chronicle_v17.export_%1$I x ON x.legacy_row_id = p.legacy_row_id
            WHERE p.source = %1$L AND sha256(record_send(t)) = p.target_sha256
              AND record_send(t) = record_send(i.projected)
              AND sha256(record_send(x)) = e.source_sha256
              AND NOT EXISTS (SELECT FROM public.participant_purge_cutoffs c WHERE c.study_id = i.study_id
                  AND c.participant_block_token = public.chronicle_participant_block_token(i.study_id, i.participant_id)
                  AND i.earliest < c.cutoff_at)
        $sql$, f.source, f.destination);
        mapped := array_append(mapped, format('TABLE chronicle_v17.valid_%I', f.source));
    END LOOP;
    EXECUTE 'CREATE VIEW chronicle_v17.mapped_records WITH (security_invoker = true) AS '
            || array_to_string(mapped, ' UNION ALL ');
END $install$;

-- Offline V17 comparison only. A missing platform or an iOS label is not
-- evidence of an Android device. Never mask a broken mapping with its source.
CREATE VIEW chronicle_v17.reconciled_battery_telemetry WITH (security_invoker = true) AS
SELECT r.* FROM (
    SELECT x.* FROM chronicle_v17.export_battery_telemetry x
        JOIN chronicle_v17.valid_battery_telemetry USING (legacy_row_id)
    UNION ALL
    SELECT v.* FROM chronicle_v17.battery_telemetry v
    -- Only rows structurally ineligible for an Android binding may come from the archive.
    WHERE (v.random_device_id IS NULL OR lower(v.device_type) IS DISTINCT FROM 'android')
      AND NOT EXISTS (SELECT FROM public.v17_record_identity i
                      WHERE i.source = 'battery_telemetry' AND i.legacy_row_id = v.legacy_row_id)
      AND NOT EXISTS (SELECT FROM public.v17_record_evidence e
                      WHERE e.source = 'battery_telemetry' AND e.legacy_row_id = v.legacy_row_id)
) r WHERE NOT coalesce(r.sample_timestamp < public.chronicle_v17_cutoff(r.study_id, r.participant_id), false);
REVOKE ALL ON chronicle_v17.reconciled_battery_telemetry
    FROM PUBLIC, chronicle, chronicle_admin, chronicle_app, chronicle_maintenance;

CREATE FUNCTION public.chronicle_migrate_record(p_source text, p_row bigint) RETURNS uuid
LANGUAGE plpgsql SECURITY INVOKER SET search_path = pg_catalog, pg_temp SET row_security = off AS $$
DECLARE
    destination_table text;
    subject record;
    candidate record;
    proof public.v17_record_evidence;
    assigned uuid;
    cutoff timestamptz;
    millis bigint;
    insert_columns text;
    insert_values text;
    target_hash bytea;
    intact boolean;
BEGIN
    SELECT destination INTO STRICT destination_table FROM chronicle_v17.record_families WHERE source = p_source;
    EXECUTE format('SELECT study_id::uuid AS study, participant_id FROM chronicle_v17.%I WHERE legacy_row_id = $1',
                   p_source) INTO STRICT subject USING p_row;
    cutoff := public.chronicle_v17_cutoff(subject.study, subject.participant_id);
    SELECT * INTO STRICT proof FROM public.v17_record_evidence
        WHERE source = p_source AND legacy_row_id = p_row FOR UPDATE;
    EXECUTE format('SELECT * FROM chronicle_v17.input_%I WHERE legacy_row_id = $1
                    AND study_id = $2 AND participant_id = $3 FOR SHARE', p_source)
        INTO STRICT candidate USING p_row, subject.study, subject.participant_id;
    IF candidate.earliest < cutoff THEN
        RAISE check_violation USING MESSAGE = 'V17 record predates participant purge';
    END IF;
    SELECT record_id INTO assigned FROM public.v17_record_identity
        WHERE source = p_source AND legacy_row_id = p_row FOR SHARE;
    IF NOT FOUND THEN
        millis := greatest(0, floor(extract(epoch FROM candidate.key_time) * 1000))::bigint;
        IF millis > 281474976710655 THEN
            RAISE check_violation USING MESSAGE = 'V17 timestamp outside UUIDv7 range';
        END IF;
        assigned := (lpad(to_hex(millis), 12, '0') || right(replace(uuidv7()::text, '-', ''), 20))::uuid;
        SELECT string_agg(quote_ident(attname), ', ' ORDER BY attnum),
               string_agg(format('(projected).%I', attname), ', ' ORDER BY attnum)
        INTO insert_columns, insert_values FROM pg_attribute
        WHERE attrelid = format('public.%I', destination_table)::regclass
          AND attnum > 0 AND NOT attisdropped AND attname <> 'record_id';
        EXECUTE format('INSERT INTO public.%I AS t (%s, record_id)
                        SELECT %s, $2 FROM chronicle_v17.input_%I WHERE legacy_row_id = $1
                        RETURNING sha256(record_send(t))', destination_table, insert_columns, insert_values, p_source)
            INTO STRICT target_hash USING p_row, assigned;
        INSERT INTO public.v17_record_identity
            (source, legacy_row_id, stream_id, original_id, producer_version, record_id, evidence_sha256, target_sha256)
        VALUES (p_source, p_row, proof.stream_id, candidate.original_id, proof.producer_version, assigned,
                sha256(record_send(proof)), target_hash);
    END IF;
    EXECUTE format('SELECT EXISTS (SELECT FROM chronicle_v17.valid_%I WHERE legacy_row_id = $1)', p_source)
        INTO intact USING p_row;
    IF NOT intact THEN
        RAISE check_violation USING MESSAGE = 'V17 record failed round trip';
    END IF;
    RETURN assigned;
END $$;

REVOKE ALL ON FUNCTION public.chronicle_migrate_record(text, bigint), chronicle_v17.encode_value(text, text)
    FROM PUBLIC, chronicle, chronicle_admin, chronicle_app, chronicle_maintenance;
