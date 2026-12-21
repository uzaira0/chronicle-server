-- One archived row per (study, participant, device, event_id). Retain the exact text
-- even when it parses as a UUID. Moving the first occurrence can change the V4 key.
CREATE TABLE public.v17_diagnostic_identity (
    legacy_row_id bigint PRIMARY KEY,
    stream_id bigint NOT NULL,
    record_id uuid NOT NULL,
    event_id text NOT NULL,
    binding_sha256 bytea NOT NULL,
    target_sha256 bytea NOT NULL,
    UNIQUE (stream_id, event_id),
    UNIQUE (stream_id, record_id),
    FOREIGN KEY (stream_id, record_id) REFERENCES public.upload_diagnostics ON UPDATE CASCADE ON DELETE CASCADE
) USING tde_heap;

-- Prepared offline. Digests bind source, receipt and build, without authenticating their origin.
CREATE TABLE public.v17_diagnostic_evidence (
    legacy_row_id bigint PRIMARY KEY REFERENCES chronicle_v17.upload_diagnostics (legacy_row_id) ON DELETE CASCADE,
    source_sha256 bytea NOT NULL CHECK (octet_length(source_sha256) = 32),
    stream_id bigint NOT NULL REFERENCES public.streams ON DELETE CASCADE,
    upload_id bigint NOT NULL REFERENCES public.uploads ON DELETE CASCADE,
    receipt_sha256 bytea NOT NULL CHECK (octet_length(receipt_sha256) = 32),
    build_id integer NOT NULL REFERENCES public.builds,
    build_sha256 bytea NOT NULL CHECK (octet_length(build_sha256) = 32),
    recorded_at timestamptz NOT NULL,
    record_id uuid,
    FOREIGN KEY (stream_id, record_id) REFERENCES public.v17_diagnostic_identity (stream_id, record_id)
        ON UPDATE CASCADE ON DELETE CASCADE
) USING tde_heap;

-- The V17 erasure registry accepts UUIDs only. Use the same subject scope for
-- historical text IDs that its event_id::uuid trigger could never delete.
CREATE TABLE chronicle_v17.diagnostic_text_erasures (
    study_id uuid, participant_block_token text, event_sha256 bytea,
    PRIMARY KEY (study_id, participant_block_token, event_sha256)
) USING tde_heap;
CREATE FUNCTION chronicle_v17.erase_diagnostic() RETURNS trigger
LANGUAGE plpgsql SECURITY INVOKER SET search_path = pg_catalog, pg_temp SET row_security = off AS $$
DECLARE
    subject uuid;
    person text;
    event text;
    token text;
BEGIN
    IF TG_TABLE_SCHEMA = 'chronicle_v17' THEN
        subject := OLD.study_id;
        person := OLD.participant_id;
        event := OLD.event_id;
        DELETE FROM public.upload_diagnostics t USING public.v17_diagnostic_identity m
        WHERE m.legacy_row_id = OLD.legacy_row_id AND (t.stream_id,t.record_id) = (m.stream_id,m.record_id);
    ELSE
        SELECT s.study_id, s.participant_id, m.event_id INTO subject, person, event
        FROM public.v17_diagnostic_identity m JOIN public.streams s USING (stream_id)
        WHERE m.stream_id = OLD.stream_id AND m.record_id = OLD.record_id;
        IF NOT FOUND THEN RETURN OLD; END IF;
    END IF;
    token := public.chronicle_participant_block_token(subject, person);
    IF pg_input_is_valid(event, 'uuid') THEN
        INSERT INTO public.upload_diagnostic_erasures VALUES (subject, token, event::uuid) ON CONFLICT DO NOTHING;
    ELSE
        INSERT INTO chronicle_v17.diagnostic_text_erasures VALUES (subject, token, sha256(convert_to(event,'UTF8')))
        ON CONFLICT DO NOTHING;
    END IF;
    RETURN OLD;
END
$$;
DROP TRIGGER record_erased_diagnostic_ids ON chronicle_v17.upload_diagnostics;
CREATE TRIGGER record_erased_diagnostic_ids BEFORE DELETE ON chronicle_v17.upload_diagnostics
    FOR EACH ROW EXECUTE FUNCTION chronicle_v17.erase_diagnostic();
CREATE TRIGGER record_erased_diagnostic_ids BEFORE DELETE ON public.upload_diagnostics
    FOR EACH ROW EXECUTE FUNCTION chronicle_v17.erase_diagnostic();
REVOKE ALL ON FUNCTION chronicle_v17.erase_diagnostic() FROM PUBLIC;

-- Use the writer's participant-wide erased IDs and both completed and pending purge cutoffs.
CREATE VIEW chronicle_v17.diagnostic_inputs WITH (security_invoker = true) AS
SELECT v.legacy_row_id, p.stream_id, p.upload_id, p.build_id, p.recorded_at, p.record_id,
       module.code AS module_family, issue.code AS issue_code, hold.code AS capture_hold_reason,
       sha256(record_send(ROW(v.study_id,v.participant_id,v.random_device_id,v.event_id,
           p.stream_id,p.upload_id,p.receipt_sha256,p.build_id,p.build_sha256,p.recorded_at))) AS binding_sha256
FROM chronicle_v17.upload_diagnostics v JOIN public.v17_diagnostic_evidence p USING (legacy_row_id)
JOIN public.streams s ON s.stream_id = p.stream_id
JOIN public.sources src ON src.source_id = s.source_id AND src.name = 'android_upload_diagnostics'
JOIN public.devices d ON d.device_id = s.device_id AND d.device_type = 'Android'
JOIN public.uploads u ON u.upload_id = p.upload_id AND u.device_id = d.device_id
JOIN public.builds b ON b.build_id = p.build_id AND b.platform = 'android'
JOIN public.code_values module ON module.code_list = 'V17DiagnosticModule' AND module.name = v.module_family
JOIN public.code_values issue ON issue.code_list = 'V17DiagnosticIssue' AND issue.name = v.issue_code
LEFT JOIN public.code_values hold ON hold.code_list = 'V17DiagnosticHold' AND hold.name = v.capture_hold_reason
LEFT JOIN public.upload_diagnostics prior ON prior.stream_id = p.stream_id AND prior.record_id = p.record_id
CROSS JOIN LATERAL (SELECT public.chronicle_participant_block_token(v.study_id,v.participant_id) AS token) subject
WHERE (s.study_id, s.participant_id, d.random_device_id) = (v.study_id, v.participant_id, v.random_device_id)
  AND u.received_at = v.uploaded_at AND u.family = 24 AND u.records_stored > 0
  AND sha256(record_send(v)) = p.source_sha256 AND sha256(record_send(u)) = p.receipt_sha256
  AND sha256(record_send(b)) = p.build_sha256 AND (v.capture_hold_reason IS NULL OR hold.code IS NOT NULL)
  AND NOT EXISTS (SELECT FROM public.upload_diagnostic_erasures e WHERE e.study_id = v.study_id
      AND e.participant_block_token = subject.token
      AND e.event_id = CASE WHEN pg_input_is_valid(v.event_id,'uuid') THEN v.event_id::uuid END)
  AND NOT EXISTS (SELECT FROM chronicle_v17.diagnostic_text_erasures e WHERE e.study_id = v.study_id
      AND e.participant_block_token = subject.token AND e.event_sha256 = sha256(convert_to(v.event_id,'UTF8')))
  AND NOT EXISTS (SELECT FROM public.participant_purge_cutoffs c WHERE c.study_id = v.study_id
      AND c.participant_block_token = subject.token AND v.first_occurred_at < c.cutoff_at)
  AND NOT EXISTS (SELECT FROM public.data_deletion_operations o WHERE o.study_id = v.study_id
      AND o.participant_block_token = subject.token AND o.status = 'COMPLETED'
      AND least(v.first_occurred_at,prior.first_occurred_at) < coalesce(o.started_at,o.completed_at));

CREATE VIEW public.v17_diagnostic_export WITH (security_invoker = true) AS
SELECT s.study_id, s.participant_id, d.random_device_id, m.event_id, t.diagnostic_day,
       module.name AS module_family, issue.name AS issue_code, t.occurrence_count, t.first_occurred_at,
       t.last_occurred_at, t.http_status::integer AS http_status, t.error_type, u.received_at AS uploaded_at,
       hold.name AS capture_hold_reason, m.legacy_row_id
FROM public.v17_diagnostic_identity m JOIN public.upload_diagnostics t USING (stream_id,record_id)
JOIN public.streams s USING (stream_id) JOIN public.devices d USING (device_id,study_id,participant_id)
JOIN public.uploads u USING (upload_id,device_id)
JOIN public.code_values module ON module.code_list = 'V17DiagnosticModule' AND module.code = t.module_family
JOIN public.code_values issue ON issue.code_list = 'V17DiagnosticIssue' AND issue.code = t.issue_code
LEFT JOIN public.code_values hold ON hold.code_list = 'V17DiagnosticHold' AND hold.code = t.capture_hold_reason;

CREATE VIEW chronicle_v17.mapped_diagnostics WITH (security_invoker = true) AS
SELECT i.legacy_row_id FROM chronicle_v17.diagnostic_inputs i
JOIN public.v17_diagnostic_identity m USING (legacy_row_id,stream_id,record_id)
JOIN public.upload_diagnostics t USING (stream_id,record_id,upload_id,build_id,recorded_at)
JOIN public.v17_diagnostic_export x USING (legacy_row_id)
JOIN chronicle_v17.upload_diagnostics v USING (legacy_row_id)
WHERE i.binding_sha256 = m.binding_sha256 AND sha256(record_send(t)) = m.target_sha256
  AND record_send(x) = record_send(v);

REVOKE ALL ON public.v17_diagnostic_identity, public.v17_diagnostic_evidence, public.v17_diagnostic_export,
    chronicle_v17.diagnostic_text_erasures, chronicle_v17.diagnostic_inputs, chronicle_v17.mapped_diagnostics
    FROM PUBLIC, chronicle, chronicle_app, chronicle_admin, chronicle_maintenance;

CREATE FUNCTION public.chronicle_migrate_diagnostic(p_legacy_row_id bigint) RETURNS uuid
LANGUAGE plpgsql SECURITY INVOKER SET search_path = pg_catalog, pg_temp SET row_security = off AS $$
DECLARE
    original chronicle_v17.upload_diagnostics;
    input chronicle_v17.diagnostic_inputs;
    previous public.upload_diagnostics;
    merged public.upload_diagnostics;
    subject uuid;
    person text;
    cutoff timestamptz;
BEGIN
    SELECT study_id, participant_id, public.chronicle_v17_cutoff(study_id,participant_id)
    INTO STRICT subject, person, cutoff FROM chronicle_v17.upload_diagnostics WHERE legacy_row_id = p_legacy_row_id;
    SELECT * INTO STRICT original FROM chronicle_v17.upload_diagnostics
    WHERE legacy_row_id = p_legacy_row_id AND study_id = subject AND participant_id = person FOR SHARE;
    IF original.first_occurred_at < cutoff THEN
        RAISE check_violation USING MESSAGE = 'V17 diagnostic predates participant purge';
    END IF;
    PERFORM FROM public.v17_diagnostic_evidence WHERE legacy_row_id = p_legacy_row_id FOR UPDATE;
    SELECT * INTO STRICT input FROM chronicle_v17.diagnostic_inputs WHERE legacy_row_id = p_legacy_row_id;

    -- V17 reports carry none of the detail fields (read window, clock shift, rows, bucket, prompt, versions).
    merged := ROW(input.recorded_at, input.upload_id, input.record_id, input.stream_id,
        original.first_occurred_at, original.last_occurred_at, NULL, NULL, NULL, input.build_id, original.diagnostic_day,
        original.occurrence_count, NULL, NULL, NULL, 0, input.module_family, input.issue_code, 0, 0, original.http_status,
        input.capture_hold_reason, NULL, NULL, NULL, NULL, NULL, NULL, NULL, original.error_type,
        NULL, NULL, NULL, NULL, NULL, NULL);
    IF input.record_id IS NOT NULL THEN
        SELECT t.* INTO STRICT previous FROM public.v17_diagnostic_identity m
        JOIN public.upload_diagnostics t USING (stream_id,record_id)
        WHERE m.legacy_row_id = p_legacy_row_id AND m.event_id = original.event_id
          AND m.stream_id = input.stream_id AND m.record_id = input.record_id
          AND m.binding_sha256 = input.binding_sha256 AND m.target_sha256 = sha256(record_send(t))
        FOR UPDATE OF t, m;
        IF previous IS NOT DISTINCT FROM merged THEN RETURN previous.record_id; END IF;
        -- Re-attested V17 report. Only the five fields in UploadDiagnosticsUploadService may change.
        IF (previous.upload_id,previous.build_id,previous.recorded_at,previous.diagnostic_day,
            previous.module_family,previous.issue_code,previous.capture_hold_reason) IS DISTINCT FROM
           (merged.upload_id,merged.build_id,merged.recorded_at,merged.diagnostic_day,
            merged.module_family,merged.issue_code,merged.capture_hold_reason) THEN
            RAISE check_violation USING MESSAGE = 'Conflicting V17 diagnostic attribution';
        END IF;
        merged.first_occurred_at := least(previous.first_occurred_at,merged.first_occurred_at);
        merged.last_occurred_at := greatest(previous.last_occurred_at,merged.last_occurred_at);
        merged.occurrence_count := greatest(previous.occurrence_count,merged.occurrence_count);
        IF merged.first_occurred_at < cutoff THEN
            RAISE check_violation USING MESSAGE = 'Merged diagnostic predates participant purge';
        END IF;
    END IF;
    -- Keep the UUID suffix on rekey. Cascading FKs move evidence and identity atomically.
    merged.record_id := (lpad(to_hex(greatest(0, floor(extract(epoch FROM merged.first_occurred_at)
        * 1000))::bigint), 12, '0') || right(replace(coalesce(input.record_id,uuidv7())::text,'-',''),20))::uuid;
    IF input.record_id IS NULL THEN
        INSERT INTO public.upload_diagnostics SELECT merged.*;
        INSERT INTO public.v17_diagnostic_identity VALUES
            (p_legacy_row_id, input.stream_id, merged.record_id, original.event_id, input.binding_sha256, sha256(record_send(merged)));
        UPDATE public.v17_diagnostic_evidence SET record_id = merged.record_id WHERE legacy_row_id = p_legacy_row_id;
    ELSE
        UPDATE public.upload_diagnostics SET record_id = merged.record_id, first_occurred_at = merged.first_occurred_at,
            last_occurred_at = merged.last_occurred_at, occurrence_count = merged.occurrence_count,
            http_status = merged.http_status, error_type = merged.error_type
        WHERE stream_id = input.stream_id AND record_id = input.record_id;
        UPDATE public.v17_diagnostic_identity SET target_sha256 = sha256(record_send(merged))
        WHERE legacy_row_id = p_legacy_row_id;
    END IF;
    RETURN merged.record_id;
END
$$;
REVOKE ALL ON FUNCTION public.chronicle_migrate_diagnostic(bigint)
    FROM PUBLIC, chronicle, chronicle_admin, chronicle_app, chronicle_maintenance;
