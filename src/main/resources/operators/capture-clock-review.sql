-- Run with psql -X. See docs/capture-clock-review.md for evidence and parameters.
\set ON_ERROR_STOP on
\if :{?apply}
\else
  \set apply false
\endif
\if :{?participant_id}
\else
  \set participant_id ''
\endif
\if :apply
  BEGIN;
\else
  BEGIN READ ONLY;
\endif
SET LOCAL search_path = pg_catalog, public;
SET LOCAL TIME ZONE 'UTC';
SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '15s';

SELECT set_config('chronicle.capture_clock_scope',
                  jsonb_build_object('study', :'study_id'::uuid, 'participant', nullif(:'participant_id', ''),
                                     'apply', :'apply'::boolean)::text, true) \gset
\if :apply
  SELECT set_config('chronicle.capture_clock_correction', jsonb_build_object(
      'event_id', :'event_id'::uuid,
      'expected', :'expected_state'::jsonb,
      'corrected', :'corrected_times'::jsonb,
      'evidence', :'evidence_ref',
      'reference_time', :'reference_time'::timestamptz
  )::text, true) \gset
\endif

DO $review$
DECLARE
    scope jsonb := current_setting('chronicle.capture_clock_scope')::jsonb;
    review jsonb := nullif(current_setting('chronicle.capture_clock_correction', true), '')::jsonb;
    target_study uuid := scope->>'study';
    target_participant text := scope->>'participant';
    applying boolean := (scope->>'apply')::boolean;
    observed jsonb;
    proposed jsonb := review->'corrected';
    evidence_event public.audit%ROWTYPE;
    closed_windows tstzmultirange;
    cutoff timestamptz;
    hard_stop timestamptz;
    blocked_at timestamptz;
    reference_time timestamptz := review->>'reference_time';
    affected integer;
BEGIN
    -- Lock only the table whose timestamp-maintenance trigger must be suspended during replacement.
    -- All locking, trigger state, correction and audit share this transaction and roll back together.
    IF target_participant IS NULL THEN
        IF applying THEN LOCK TABLE public.studies IN SHARE ROW EXCLUSIVE MODE; END IF;
        SELECT jsonb_build_object('event_id', capture_clock_dispute_event_id,
            'status', lifecycle_status, 'revision', settings_revision,
            'closed_windows', closed_capture_windows::text, 'cutoff', collection_closed_at)
        INTO STRICT observed FROM public.studies WHERE study_id = target_study;
    ELSE
        IF applying THEN LOCK TABLE public.study_participants IN SHARE ROW EXCLUSIVE MODE; END IF;
        SELECT jsonb_build_object('event_id', capture_clock_dispute_event_id,
            'status', participation_status, 'revision', status_revision,
            'closed_windows', closed_capture_windows::text, 'cutoff', capture_cutoff,
            'hard_stop', hard_stopped_at, 'blocked_at', processing_blocked_at,
            'hard_stop_generation', hard_stop_generation)
        INTO STRICT observed FROM public.study_participants
        WHERE study_id = target_study AND participant_id = target_participant;
    END IF;

    SELECT * INTO STRICT evidence_event FROM public.audit
    WHERE event_id = (observed->>'event_id')::uuid AND study_id = target_study::text
      AND data::jsonb @> '{"captureClockDisputed":true}'::jsonb
      AND ((data::jsonb ? 'participantRef') = (target_participant IS NOT NULL));
    RAISE NOTICE 'Recorded state %', observed;
    RAISE NOTICE 'Original event % (%) %', evidence_event.event_id, evidence_event.audit_event_type, evidence_event.data;
    IF NOT applying THEN RETURN; END IF;

    IF observed IS DISTINCT FROM review->'expected' OR
       evidence_event.event_id IS DISTINCT FROM (review->>'event_id')::uuid THEN
        RAISE EXCEPTION 'Scope, revision, current boundaries or audit event changed. Preview again.';
    END IF;
    IF coalesce(review->>'evidence', '') !~ '^[a-zA-Z0-9._/#:-]{1,120}$' OR
       reference_time IS NULL OR NOT isfinite(reference_time) OR
       abs(extract(epoch FROM clock_timestamp() - reference_time)) > 30 THEN
        RAISE EXCEPTION 'Provide an independent evidence reference and a fresh UTC clock reading.';
    END IF;
    IF public.chronicle_has_participant_erasure(target_study, target_participant) THEN
        RAISE EXCEPTION 'Scope has an active or completed erasure.';
    END IF;
    IF jsonb_typeof(proposed) IS DISTINCT FROM 'object' OR NOT proposed ?& ARRAY['cutoff','closed_windows'] OR
       (target_participant IS NOT NULL AND NOT proposed ?& ARRAY['hard_stop','blocked_at']) THEN
        RAISE EXCEPTION 'Supply every corrected timestamp and the complete normalized closed windows.';
    END IF;

    closed_windows := (proposed->>'closed_windows')::tstzmultirange;
    cutoff := proposed->>'cutoff';
    hard_stop := proposed->>'hard_stop';
    blocked_at := proposed->>'blocked_at';
    IF closed_windows IS NULL OR EXISTS (
        SELECT 1 FROM unnest(closed_windows) w
        WHERE lower_inf(w) OR upper_inf(w) OR NOT isfinite(lower(w)) OR NOT isfinite(upper(w))
          OR upper(w) > clock_timestamp()
    ) OR EXISTS (
        SELECT 1 FROM unnest(ARRAY[cutoff, hard_stop, blocked_at]) t
        WHERE t IS NOT NULL AND (NOT isfinite(t) OR t > clock_timestamp())
    ) OR ((cutoff IS NULL) <> (observed->>'cutoff' IS NULL))
      OR ((hard_stop IS NULL) <> (observed->>'hard_stop' IS NULL))
      OR ((blocked_at IS NULL) <> (observed->>'blocked_at' IS NULL)) THEN
        RAISE EXCEPTION 'Corrected boundaries must be finite, preserve active stop fields and end before this transaction.';
    END IF;

    IF target_participant IS NULL THEN
        ALTER TABLE public.studies DISABLE TRIGGER record_study_capture_cutoff;
        UPDATE public.studies SET collection_closed_at = cutoff, closed_capture_windows = closed_windows,
            capture_clock_dispute_event_id = NULL, settings_revision = settings_revision + 1
        WHERE study_id = target_study AND capture_clock_dispute_event_id = evidence_event.event_id;
        GET DIAGNOSTICS affected = ROW_COUNT;
        ALTER TABLE public.studies ENABLE TRIGGER record_study_capture_cutoff;
    ELSE
        ALTER TABLE public.study_participants DISABLE TRIGGER record_capture_cutoff;
        UPDATE public.study_participants SET capture_cutoff = cutoff, closed_capture_windows = closed_windows,
            hard_stopped_at = hard_stop, processing_blocked_at = blocked_at,
            capture_clock_dispute_event_id = NULL, status_revision = status_revision + 1
        WHERE study_id = target_study AND participant_id = target_participant
          AND capture_clock_dispute_event_id = evidence_event.event_id;
        GET DIAGNOSTICS affected = ROW_COUNT;
        ALTER TABLE public.study_participants ENABLE TRIGGER record_capture_cutoff;
    END IF;
    IF affected <> 1 OR abs(extract(epoch FROM clock_timestamp() - reference_time)) > 30 THEN
        RAISE EXCEPTION 'Scope or UTC reading changed. The correction was rolled back.';
    END IF;

    INSERT INTO public.audit (
        acl_key, id, principal_type, principal_id, audit_event_type, study_id, organization_id,
        description, data, event_timestamp, event_id
    ) VALUES (
        evidence_event.acl_key, '00000000-0000-0000-0000-000000000000', 'USER', session_user,
        'CAPTURE_CLOCK_DISPUTE_RESOLVED', target_study::text, evidence_event.organization_id,
        'Verified capture boundary times replaced by database operator',
        jsonb_strip_nulls(jsonb_build_object('originalEventId', evidence_event.event_id,
            'participantRef', evidence_event.data::jsonb->>'participantRef', 'evidenceRef', review->>'evidence',
            'previousRevision', observed->'revision'))::text,
        clock_timestamp(), gen_random_uuid()
    );
    RAISE NOTICE 'Updated one scope and appended the recovery audit event.';
END;
$review$;

\if :apply
  COMMIT;
\else
  ROLLBACK;
\endif
