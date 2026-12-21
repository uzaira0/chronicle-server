-- Match DeletionStudyFence and ParticipantCollectionGate before locking archive rows.
-- Importers must recheck the subject under lock and compare each observation to this lower bound.
CREATE FUNCTION public.chronicle_v17_cutoff(p_study uuid, p_participant text) RETURNS timestamptz
LANGUAGE plpgsql SECURITY INVOKER SET search_path = pg_catalog, pg_temp SET row_security = off AS $$
BEGIN
    PERFORM pg_advisory_xact_lock_shared(hashtextextended('chronicle-deletion:' || p_study::text, 0));
    PERFORM FROM public.studies s JOIN public.study_participants p USING (study_id)
    WHERE s.study_id = p_study AND p.participant_id = p_participant
      AND (s.lifecycle_status = 'ACTIVE' OR (s.lifecycle_status = 'ARCHIVED' AND s.collection_closed_at IS NOT NULL))
      AND p.processing_blocked_at IS NULL
      AND (p.participation_status = 'ENROLLED' OR
           (p.participation_status IN ('PAUSED', 'COLLECTION_COMPLETED') AND p.capture_cutoff_at IS NOT NULL))
    FOR SHARE OF s, p;
    IF NOT FOUND THEN
        RAISE check_violation USING MESSAGE = 'V17 collection unavailable';
    END IF;
    RETURN (SELECT cutoff_at FROM public.participant_purge_cutoffs
            WHERE study_id = p_study
              AND participant_block_token = public.chronicle_participant_block_token(p_study, p_participant));
END
$$;
REVOKE ALL ON FUNCTION public.chronicle_v17_cutoff(uuid, text)
    FROM PUBLIC, chronicle, chronicle_admin, chronicle_app, chronicle_maintenance;

-- Offline restore only. The operator authenticates the original capture and receipt
-- externally before staging evidence. The digests bind that evidence to these exact
-- restored rows, including the archive key. They do not authenticate a phone.
CREATE TABLE public.v17_usage_identity (
    legacy_row_id bigint PRIMARY KEY,
    stream_id bigint NOT NULL,
    record_id uuid NOT NULL,
    client_event_id text,
    random_device_id uuid NOT NULL,
    evidence_sha256 bytea NOT NULL,
    -- Offline reconstruction only. The app role can read IDs, never these V17 labels.
    legacy_activity_class text,
    legacy_username text,
    UNIQUE (stream_id, record_id),
    FOREIGN KEY (stream_id, record_id) REFERENCES public.android_usage_events ON DELETE CASCADE
) USING tde_heap;

CREATE TABLE public.v17_usage_evidence (
    legacy_row_id bigint PRIMARY KEY REFERENCES chronicle_v17.chronicle_usage_events (legacy_row_id) ON DELETE CASCADE,
    source_sha256 bytea NOT NULL CHECK (octet_length(source_sha256) = 32),
    stream_id bigint NOT NULL REFERENCES public.streams ON DELETE CASCADE,
    upload_id bigint NOT NULL REFERENCES public.uploads ON DELETE CASCADE,
    receipt_sha256 bytea NOT NULL CHECK (octet_length(receipt_sha256) = 32),
    platform text NOT NULL,
    distribution text NOT NULL CHECK (distribution ~ '[^[:space:]]'),
    version text NOT NULL CHECK (version ~ '[^[:space:]]'),
    build_number text NOT NULL CHECK (build_number ~ '[^[:space:]]'),
    recorded_at timestamptz NOT NULL,
    offset_seconds integer NOT NULL,
    recorded_offset_seconds integer NOT NULL,
    occurred_ns smallint NOT NULL,
    recorded_ns smallint NOT NULL,
    zone_provenance smallint NOT NULL,
    -- Filled only on success. Erasing the target removes the staged evidence too.
    record_id uuid,
    FOREIGN KEY (stream_id, record_id) REFERENCES public.v17_usage_identity (stream_id, record_id) ON DELETE CASCADE
) USING tde_heap;

CREATE VIEW public.v17_usage_export WITH (security_invoker = true) AS
SELECT s.study_id::varchar(36) AS study_id, s.participant_id, e.app_package_name, m.legacy_activity_class AS activity_class,
       e.interaction_type, e.event_type, e.occurred_at AS event_timestamp, e.timezone, m.legacy_username AS username,
       e.application_label, u.received_at AS uploaded_at, m.client_event_id, m.random_device_id,
       e.usage_identity_version, e.is_uncertain_reread AS uncertain_reread, m.legacy_row_id
FROM public.v17_usage_identity m JOIN public.android_usage_events e USING (stream_id, record_id)
JOIN public.streams s USING (stream_id)
JOIN public.uploads u USING (upload_id, device_id)
WHERE u.family = 23 AND e.standby_bucket IS NULL
  AND e.service_class IS NOT DISTINCT FROM
      CASE WHEN e.event_type IN (19, 20) THEN nullif(m.legacy_activity_class, '') END;
REVOKE ALL ON public.v17_usage_identity, public.v17_usage_evidence, public.v17_usage_export
    FROM PUBLIC, chronicle, chronicle_admin, chronicle_app, chronicle_maintenance;

CREATE FUNCTION public.chronicle_migrate_usage(p_legacy_row_id bigint) RETURNS uuid
LANGUAGE plpgsql SECURITY INVOKER SET search_path = pg_catalog, pg_temp SET row_security = off AS $$
DECLARE
    original chronicle_v17.chronicle_usage_events;
    proof public.v17_usage_evidence;
    expected public.android_usage_events;
    matched_build integer;
    subject_study text;
    subject_participant text;
    purge_cutoff timestamptz;
BEGIN
    SELECT study_id, participant_id, public.chronicle_v17_cutoff(study_id::uuid, participant_id)
        INTO STRICT subject_study, subject_participant, purge_cutoff
        FROM chronicle_v17.chronicle_usage_events WHERE legacy_row_id = p_legacy_row_id;
    SELECT * INTO STRICT original FROM chronicle_v17.chronicle_usage_events
        WHERE legacy_row_id = p_legacy_row_id AND study_id = subject_study
          AND participant_id = subject_participant FOR SHARE;
    IF original.event_timestamp < purge_cutoff THEN
        RAISE check_violation USING MESSAGE = 'V17 usage predates participant purge';
    END IF;
    SELECT * INTO STRICT proof FROM public.v17_usage_evidence
        WHERE legacy_row_id = p_legacy_row_id FOR UPDATE;

    SELECT b.build_id INTO matched_build
    FROM public.streams s JOIN public.devices d USING (device_id, study_id, participant_id)
    JOIN public.uploads u USING (device_id)
    JOIN public.sources src USING (source_id)
    JOIN public.builds b ON (b.platform, b.distribution, b.version, b.build_number) =
                            (proof.platform, proof.distribution, proof.version, proof.build_number)
    WHERE s.stream_id = proof.stream_id AND src.name = 'android_usage_events'
      AND s.study_id::text = original.study_id AND s.participant_id = original.participant_id
      AND d.random_device_id = original.random_device_id AND d.device_type = 'Android'
      AND b.platform = 'android' AND u.upload_id = proof.upload_id AND u.family = 23
      AND u.received_at = original.uploaded_at AND u.records_stored > 0
      AND sha256(record_send(original)) = proof.source_sha256
      AND sha256(record_send(u)) = proof.receipt_sha256
    FOR SHARE OF s, d, u, b;
    IF NOT FOUND THEN
        RAISE check_violation USING MESSAGE = 'Unmatched V17 usage evidence';
    END IF;

    -- The UUID prefix is a storage constraint. The original client ID stays verbatim.
    expected := ROW(original.event_timestamp, proof.upload_id, proof.record_id, proof.stream_id,
        proof.recorded_at, proof.offset_seconds, proof.recorded_offset_seconds, original.event_type,
        matched_build, proof.occurred_ns, proof.recorded_ns, proof.zone_provenance,
        -- Only foreground services have a class in App Usage. Preserve the original labels separately
        -- for the offline comparison without synthesizing In-App Sections or Shared Device Use records.
        original.usage_identity_version, NULL::integer, original.uncertain_reread, original.app_package_name,
        CASE WHEN original.event_type IN (19, 20) THEN nullif(original.activity_class, '') END,
        original.application_label, original.timezone, original.interaction_type);
    IF proof.record_id IS NOT NULL THEN
        IF NOT EXISTS (
            SELECT FROM public.v17_usage_identity m
            JOIN public.android_usage_events e USING (stream_id, record_id)
            WHERE m.legacy_row_id = p_legacy_row_id AND m.evidence_sha256 = sha256(record_send(proof))
              AND m.client_event_id IS NOT DISTINCT FROM original.client_event_id
              AND m.legacy_activity_class IS NOT DISTINCT FROM original.activity_class
              AND m.legacy_username IS NOT DISTINCT FROM original.username
              AND m.random_device_id = original.random_device_id AND e IS NOT DISTINCT FROM expected
        ) THEN
            RAISE check_violation USING MESSAGE = 'Conflicting V17 usage replay';
        END IF;
        RETURN proof.record_id;
    END IF;

    expected.record_id := (lpad(to_hex(greatest(0, floor(extract(epoch FROM original.event_timestamp)
        * 1000))::bigint), 12, '0') || right(replace(uuidv7()::text, '-', ''), 20))::uuid;
    INSERT INTO public.android_usage_events SELECT expected.*;
    proof.record_id := expected.record_id;
    INSERT INTO public.v17_usage_identity VALUES (p_legacy_row_id, proof.stream_id, proof.record_id,
        original.client_event_id, original.random_device_id, sha256(record_send(proof)),
        original.activity_class, original.username);
    UPDATE public.v17_usage_evidence SET record_id = proof.record_id WHERE legacy_row_id = p_legacy_row_id;
    RETURN proof.record_id;
END
$$;
REVOKE ALL ON FUNCTION public.chronicle_migrate_usage(bigint)
    FROM PUBLIC, chronicle, chronicle_admin, chronicle_app, chronicle_maintenance;
