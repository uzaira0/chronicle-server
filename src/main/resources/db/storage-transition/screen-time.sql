-- Offline V17 conversion. Stage only independently authenticated device, build, receipt
-- and timestamp evidence. In particular, the current timezone rules cannot supply old offsets.
CREATE TABLE public.v17_screen_time_identity (
    legacy_row_id bigint PRIMARY KEY,
    stream_id bigint NOT NULL,
    record_id uuid NOT NULL,
    client_record_id uuid NOT NULL,
    binding_sha256 bytea NOT NULL,
    evidence_sha256 bytea NOT NULL,
    target_sha256 bytea NOT NULL,
    -- Only clocks already present in the V17 row need JDBC reconstruction on export.
    had_first_pickup boolean NOT NULL,
    had_longest_activity boolean NOT NULL,
    had_screen_time_update boolean NOT NULL,
    UNIQUE (stream_id, record_id),
    FOREIGN KEY (stream_id, record_id) REFERENCES public.ios_screen_time_captures ON DELETE CASCADE
) USING tde_heap;

CREATE TABLE public.v17_screen_time_evidence (
    legacy_row_id bigint PRIMARY KEY REFERENCES chronicle_v17.ios_screen_time_usage (legacy_row_id) ON DELETE CASCADE,
    source_sha256 bytea NOT NULL CHECK (octet_length(source_sha256) = 32),
    stream_id bigint NOT NULL REFERENCES public.streams ON DELETE CASCADE,
    upload_id bigint NOT NULL REFERENCES public.uploads ON DELETE CASCADE,
    receipt_sha256 bytea NOT NULL CHECK (octet_length(receipt_sha256) = 32),
    build_id integer NOT NULL REFERENCES public.builds,
    build_sha256 bytea NOT NULL CHECK (octet_length(build_sha256) = 32),
    offset_seconds integer NOT NULL,
    observation_start_offset_seconds integer NOT NULL,
    observation_end_offset_seconds integer NOT NULL,
    first_pickup_offset_seconds integer,
    longest_activity_start_offset_seconds integer,
    longest_activity_end_offset_seconds integer,
    screen_time_updated_offset_seconds integer,
    recorded_ns smallint NOT NULL,
    observation_start_ns smallint NOT NULL,
    observation_end_ns smallint NOT NULL,
    first_pickup_ns smallint,
    longest_activity_start_ns smallint,
    longest_activity_end_ns smallint,
    screen_time_updated_ns smallint,
    record_id uuid,
    FOREIGN KEY (stream_id, record_id) REFERENCES public.v17_screen_time_identity (stream_id, record_id) ON DELETE CASCADE
) USING tde_heap;

-- The V1 hash uses character lengths, with NULL distinct from the empty string.
CREATE FUNCTION chronicle_v17.screen_time_labels(text, text, text, text) RETURNS bytea
LANGUAGE sql IMMUTABLE SET search_path = pg_catalog, pg_temp AS $$
    SELECT public.digest(coalesce(length($1)::text || ':' || $1, '-1:') ||
                         coalesce(length($2)::text || ':' || $2, '-1:') ||
                         coalesce(length($3)::text || ':' || $3, '-1:') ||
                         coalesce(length($4)::text || ':' || $4, '-1:'), 'sha256')
$$;

CREATE VIEW chronicle_v17.screen_time_kinds(code, name) WITH (security_invoker = true) AS
VALUES (1, 'application'), (2, 'webDomain'), (3, 'deviceHour'), (4, 'categoryHour');

CREATE VIEW chronicle_v17.screen_time_input WITH (security_invoker = true) AS
SELECT v.legacy_row_id, z.zone_id, k.code AS kind,
       sha256(record_send(ROW(v.study_id, v.participant_id, v.random_device_id, v.record_id,
           v.row_kind, v.capture_labels_hash, v.timezone, p.stream_id, p.upload_id, p.receipt_sha256,
           p.build_id, p.build_sha256))) AS binding_sha256
FROM chronicle_v17.ios_screen_time_usage v
JOIN public.v17_screen_time_evidence p USING (legacy_row_id)
JOIN public.streams s ON s.stream_id = p.stream_id AND s.study_id = v.study_id AND s.participant_id = v.participant_id
JOIN public.devices d ON d.device_id = s.device_id AND d.random_device_id = v.random_device_id
JOIN public.sources src ON src.source_id = s.source_id AND src.name = 'ios_screen_time'
JOIN public.uploads u ON u.upload_id = p.upload_id AND u.device_id = d.device_id
JOIN public.builds b ON b.build_id = p.build_id
JOIN public.time_zones z ON z.name = v.timezone
JOIN chronicle_v17.screen_time_kinds k ON k.name = v.row_kind
WHERE d.device_type = 'Ios' AND b.platform = 'ios'
  -- Only applications and domains can retain a schema-1 receipt after a richer retry.
  AND (u.family = 3 OR (u.family = 2 AND v.row_kind IN ('application', 'webDomain')))
  AND u.received_at = v.uploaded_at AND u.records_stored > 0
  AND sha256(record_send(v)) = p.source_sha256 AND sha256(record_send(u)) = p.receipt_sha256
  AND sha256(record_send(b)) = p.build_sha256
  AND v.capture_labels_hash = chronicle_v17.screen_time_labels(v.app_name, v.bundle_identifier, v.web_domain, v.category_name)
  AND CASE v.row_kind
      WHEN 'application' THEN v.web_domain IS NULL AND
           (v.bundle_identifier ~ '[^[:space:]]' OR v.app_name ~ '[^[:space:]]')
      WHEN 'webDomain' THEN v.web_domain IS NOT NULL AND v.app_name IS NULL AND v.bundle_identifier IS NULL
      WHEN 'deviceHour' THEN num_nonnulls(v.app_name, v.bundle_identifier, v.web_domain, v.category_name) = 0
      WHEN 'categoryHour' THEN v.category_name ~ '[^[:space:]]' AND
           num_nonnulls(v.app_name, v.bundle_identifier, v.web_domain) = 0
      END;

-- Reconstruct the physical V17 columns from the target alone. Do not normalize the
-- pre-schema-2 bundle-as-name convention here: only the newest-capture query does that.
CREATE VIEW public.v17_screen_time_export WITH (security_invoker = true) AS
SELECT s.study_id, s.participant_id, d.random_device_id, m.client_record_id AS record_id,
       k.name AS row_kind,
       -- Restore JDBC rounding for V17 columns only. Native storage always keeps the floor and residual.
       t.recorded_at + (t.recorded_ns / 500) * interval '1 microsecond' AS captured_at,
       t.observation_start_at + (t.observation_start_ns / 500) * interval '1 microsecond' AS observation_start,
       t.observation_end_at + (t.observation_end_ns / 500) * interval '1 microsecond' AS observation_end, z.name AS timezone,
       i.app_name, i.bundle_identifier, i.web_domain, i.category_name, t.duration_seconds,
       t.notification_count, t.pickup_count,
       t.first_pickup_at + (t.first_pickup_ns / 500) * interval '1 microsecond' AS first_pickup_at,
       t.longest_activity_start_at + (t.longest_activity_start_ns / 500) * interval '1 microsecond' AS longest_activity_start,
       t.longest_activity_end_at + (t.longest_activity_end_ns / 500) * interval '1 microsecond' AS longest_activity_end,
       t.pickups_without_app_count,
       t.screen_time_updated_at + (t.screen_time_updated_ns / 500) * interval '1 microsecond' AS screen_time_updated_at,
       t.device_model, u.received_at AS uploaded_at,
       chronicle_v17.screen_time_labels(i.app_name, i.bundle_identifier, i.web_domain, i.category_name) AS capture_labels_hash,
       t.capture_order, t.capture_sequence_generation, t.capture_sequence, m.legacy_row_id
FROM public.v17_screen_time_identity m JOIN public.ios_screen_time_captures t USING (stream_id, record_id)
JOIN public.screen_time_items i USING (stream_id, screen_time_item_id)
JOIN chronicle_v17.screen_time_kinds k ON k.code = i.row_kind
JOIN public.streams s USING (stream_id) JOIN public.devices d USING (device_id)
JOIN public.uploads u USING (device_id, upload_id) JOIN public.time_zones z USING (zone_id);

CREATE VIEW chronicle_v17.mapped_screen_time WITH (security_invoker = true) AS
SELECT v.legacy_row_id
FROM chronicle_v17.ios_screen_time_usage v
JOIN chronicle_v17.screen_time_input a USING (legacy_row_id)
JOIN public.v17_screen_time_evidence p USING (legacy_row_id)
JOIN public.v17_screen_time_identity m ON (m.legacy_row_id, m.stream_id, m.record_id) =
                                         (p.legacy_row_id, p.stream_id, p.record_id)
JOIN public.ios_screen_time_captures t ON (t.stream_id, t.record_id) = (p.stream_id, p.record_id)
JOIN public.v17_screen_time_export x ON x.legacy_row_id = v.legacy_row_id
WHERE to_jsonb(v) = to_jsonb(x) AND a.binding_sha256 = m.binding_sha256
  AND (m.had_first_pickup, m.had_longest_activity, m.had_screen_time_update) =
      (v.first_pickup_at IS NOT NULL, v.longest_activity_start IS NOT NULL, v.screen_time_updated_at IS NOT NULL)
  AND sha256(record_send(t)) = m.target_sha256
  AND sha256(record_send(p)) = m.evidence_sha256
  AND NOT EXISTS (SELECT FROM public.participant_purge_cutoffs c WHERE c.study_id = v.study_id
      AND c.participant_block_token = public.chronicle_participant_block_token(v.study_id, v.participant_id)
      AND least(t.recorded_at, t.observation_start_at) < c.cutoff_at);

REVOKE ALL ON public.v17_screen_time_identity, public.v17_screen_time_evidence, public.v17_screen_time_export,
    chronicle_v17.screen_time_kinds, chronicle_v17.screen_time_input, chronicle_v17.mapped_screen_time
    FROM PUBLIC, chronicle, chronicle_admin, chronicle_app, chronicle_maintenance;
REVOKE ALL ON FUNCTION chronicle_v17.screen_time_labels(text, text, text, text)
    FROM PUBLIC, chronicle, chronicle_admin, chronicle_app, chronicle_maintenance;

CREATE FUNCTION public.chronicle_migrate_screen_time(p_legacy_row_id bigint) RETURNS uuid
LANGUAGE plpgsql SECURITY INVOKER SET search_path = pg_catalog, pg_temp SET row_security = off AS $$
DECLARE
    v chronicle_v17.ios_screen_time_usage;
    p public.v17_screen_time_evidence;
    expected public.ios_screen_time_captures;
    prior public.ios_screen_time_captures;
    subject uuid;
    person text;
    cutoff timestamptz;
    input chronicle_v17.screen_time_input;
    item integer;
    order_seq regclass := pg_get_serial_sequence('public.ios_screen_time_captures', 'capture_order');
BEGIN
    SELECT study_id, participant_id, public.chronicle_v17_cutoff(study_id, participant_id)
        INTO STRICT subject, person, cutoff FROM chronicle_v17.ios_screen_time_usage
        WHERE legacy_row_id = p_legacy_row_id;
    SELECT * INTO STRICT v FROM chronicle_v17.ios_screen_time_usage WHERE legacy_row_id = p_legacy_row_id
        AND study_id = subject AND participant_id = person FOR SHARE;
    IF least(v.captured_at, v.observation_start) < cutoff THEN
        RAISE check_violation USING MESSAGE = 'V17 Screen Time predates participant purge';
    END IF;
    SELECT * INTO STRICT p FROM public.v17_screen_time_evidence WHERE legacy_row_id = p_legacy_row_id FOR UPDATE;
    SELECT * INTO input FROM chronicle_v17.screen_time_input
        WHERE legacy_row_id = p_legacy_row_id FOR SHARE;
    IF NOT FOUND THEN
        RAISE check_violation USING MESSAGE = 'Unmatched V17 Screen Time evidence';
    END IF;

    SELECT screen_time_item_id INTO item FROM public.screen_time_items
        WHERE stream_id = p.stream_id AND row_kind = input.kind AND
              (app_name, bundle_identifier, web_domain, category_name) IS NOT DISTINCT FROM
              (v.app_name, v.bundle_identifier, v.web_domain, v.category_name) FOR SHARE;
    IF item IS NULL AND p.record_id IS NULL THEN
        INSERT INTO public.screen_time_items (stream_id, row_kind, app_name, bundle_identifier, web_domain, category_name)
        VALUES (p.stream_id, input.kind, v.app_name, v.bundle_identifier, v.web_domain, v.category_name)
        RETURNING screen_time_item_id INTO item;
    END IF;
    -- Undo V17 JDBC rounding, including carries across midnight. The legacy unique
    -- index and the UUID prefix must describe the same clock as native captures.
    expected := ROW(v.captured_at - (p.recorded_ns / 500) * interval '1 microsecond', p.upload_id, p.record_id, p.stream_id,
        v.observation_start - (p.observation_start_ns / 500) * interval '1 microsecond',
        v.observation_end - (p.observation_end_ns / 500) * interval '1 microsecond',
        v.first_pickup_at - (p.first_pickup_ns / 500) * interval '1 microsecond',
        v.longest_activity_start - (p.longest_activity_start_ns / 500) * interval '1 microsecond',
        v.longest_activity_end - (p.longest_activity_end_ns / 500) * interval '1 microsecond',
        v.screen_time_updated_at - (p.screen_time_updated_ns / 500) * interval '1 microsecond',
        v.capture_sequence_generation, v.capture_sequence, v.capture_order, NULL, input.zone_id, p.offset_seconds,
        p.build_id, item, p.observation_start_offset_seconds, p.observation_end_offset_seconds, v.duration_seconds,
        v.notification_count, v.pickup_count, p.first_pickup_offset_seconds, p.longest_activity_start_offset_seconds,
        p.longest_activity_end_offset_seconds, v.pickups_without_app_count, p.screen_time_updated_offset_seconds,
        -- V17 had no selection rows.
        NULL, NULL, NULL, NULL,
        p.recorded_ns, p.observation_start_ns, p.observation_end_ns, p.first_pickup_ns,
        p.longest_activity_start_ns, p.longest_activity_end_ns, p.screen_time_updated_ns, NULL, v.device_model);

    IF least(expected.recorded_at, expected.observation_start_at) < cutoff THEN
        RAISE check_violation USING MESSAGE = 'V17 Screen Time predates participant purge';
    END IF;
    IF p.record_id IS NULL THEN
        expected.record_id := (lpad(to_hex(greatest(0, floor(extract(epoch FROM expected.recorded_at) * 1000))::bigint),
                                   12, '0') || right(replace(uuidv7()::text, '-', ''), 20))::uuid;
        INSERT INTO public.ios_screen_time_captures OVERRIDING SYSTEM VALUE SELECT expected.*;
        p.record_id := expected.record_id;
        INSERT INTO public.v17_screen_time_identity VALUES
            (p_legacy_row_id, p.stream_id, p.record_id, v.record_id, input.binding_sha256,
             sha256(record_send(p)), sha256(record_send(expected)), v.first_pickup_at IS NOT NULL,
             v.longest_activity_start IS NOT NULL, v.screen_time_updated_at IS NOT NULL);
        UPDATE public.v17_screen_time_evidence SET record_id = p.record_id WHERE legacy_row_id = p_legacy_row_id;
    ELSE
        SELECT t.* INTO prior FROM public.ios_screen_time_captures t
        JOIN public.v17_screen_time_identity m USING (stream_id, record_id)
        WHERE t.stream_id = p.stream_id AND t.record_id = p.record_id AND m.legacy_row_id = p_legacy_row_id
          AND m.client_record_id = v.record_id AND m.binding_sha256 = input.binding_sha256
          AND m.target_sha256 = sha256(record_send(t)) FOR UPDATE OF t, m;
        IF NOT FOUND THEN
            RAISE check_violation USING MESSAGE = 'Damaged V17 Screen Time mapping';
        END IF;
        IF prior IS DISTINCT FROM expected THEN
            -- V17 can complete its reduced row on a richer retry. Keep every already supplied value.
            UPDATE public.ios_screen_time_captures SET
                first_pickup_at = coalesce(first_pickup_at, expected.first_pickup_at),
                first_pickup_offset_seconds = coalesce(first_pickup_offset_seconds, expected.first_pickup_offset_seconds),
                first_pickup_ns = coalesce(first_pickup_ns, expected.first_pickup_ns),
                longest_activity_start_at = coalesce(longest_activity_start_at, expected.longest_activity_start_at),
                longest_activity_start_offset_seconds = coalesce(longest_activity_start_offset_seconds, expected.longest_activity_start_offset_seconds),
                longest_activity_start_ns = coalesce(longest_activity_start_ns, expected.longest_activity_start_ns),
                longest_activity_end_at = coalesce(longest_activity_end_at, expected.longest_activity_end_at),
                longest_activity_end_offset_seconds = coalesce(longest_activity_end_offset_seconds, expected.longest_activity_end_offset_seconds),
                longest_activity_end_ns = coalesce(longest_activity_end_ns, expected.longest_activity_end_ns),
                pickups_without_app_count = coalesce(pickups_without_app_count, expected.pickups_without_app_count),
                screen_time_updated_at = coalesce(screen_time_updated_at, expected.screen_time_updated_at),
                screen_time_updated_offset_seconds = coalesce(screen_time_updated_offset_seconds, expected.screen_time_updated_offset_seconds),
                screen_time_updated_ns = coalesce(screen_time_updated_ns, expected.screen_time_updated_ns),
                device_model = coalesce(device_model, expected.device_model)
            WHERE stream_id = p.stream_id AND record_id = p.record_id RETURNING * INTO STRICT prior;
            IF prior IS DISTINCT FROM expected THEN
                RAISE check_violation USING MESSAGE = 'Conflicting V17 Screen Time replay';
            END IF;
            UPDATE public.v17_screen_time_identity SET evidence_sha256 = sha256(record_send(p)),
                target_sha256 = sha256(record_send(expected)), had_first_pickup = v.first_pickup_at IS NOT NULL,
                had_longest_activity = v.longest_activity_start IS NOT NULL,
                had_screen_time_update = v.screen_time_updated_at IS NOT NULL
            WHERE legacy_row_id = p_legacy_row_id;
        END IF;
    END IF;
    IF NOT EXISTS (SELECT FROM chronicle_v17.mapped_screen_time WHERE legacy_row_id = p_legacy_row_id) THEN
        RAISE check_violation USING MESSAGE = 'Incomplete V17 Screen Time mapping';
    END IF;
    IF v.capture_order > coalesce(pg_sequence_last_value(order_seq), 0) THEN
        PERFORM setval(order_seq, v.capture_order);
    END IF;
    RETURN p.record_id;
END
$$;
REVOKE ALL ON FUNCTION public.chronicle_migrate_screen_time(bigint)
    FROM PUBLIC, chronicle, chronicle_admin, chronicle_app, chronicle_maintenance;
