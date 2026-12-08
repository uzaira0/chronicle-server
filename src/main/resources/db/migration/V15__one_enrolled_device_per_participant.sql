SET LOCAL lock_timeout = '5s';
SET LOCAL statement_timeout = '30s';

CREATE VIEW public.chronicle_active_enrollment_devices WITH (security_invoker = true) AS
SELECT device.key_id, device.study_id, device.participant_id, device.random_device_id
FROM public.api_keys device
JOIN public.study_participants participant USING (study_id, participant_id)
WHERE NOT device.revoked AND device.random_device_id IS NOT NULL
  AND participant.participation_status IN ('ENROLLED', 'PAUSED', 'COLLECTION_COMPLETED')
  AND EXISTS (
      SELECT 1 FROM public.participant_collection_acknowledgment ack
      WHERE ack.evidence_api_key_id = device.key_id AND ack.collection_trigger = 'ENROLLMENT'
  );

CREATE FUNCTION public.chronicle_require_enrollment_device(
    p_study_id uuid, p_participant_id text, p_device_id uuid
) RETURNS void
LANGUAGE plpgsql
SET search_path TO 'pg_catalog', 'public'
AS $$
BEGIN
    PERFORM pg_advisory_xact_lock(
        hashtextextended('chronicle-enrollment-participant:' || p_study_id::text || ':' || p_participant_id, 0)
    );
    -- Pending credentials have no enrollment acknowledgment for this key.
    IF EXISTS (
        SELECT 1 FROM public.chronicle_active_enrollment_devices device
        WHERE device.study_id = p_study_id AND device.participant_id = p_participant_id
          AND device.random_device_id <> p_device_id
    ) AND NOT EXISTS (
        SELECT 1 FROM public.chronicle_active_enrollment_devices device
        WHERE device.study_id = p_study_id AND device.participant_id = p_participant_id
          AND device.random_device_id = p_device_id
    ) THEN
        RAISE EXCEPTION USING ERRCODE = 'CB015', MESSAGE = 'Participant already has an enrolled device';
    END IF;
END
$$;

CREATE FUNCTION public.chronicle_guard_enrollment_binding() RETURNS trigger
LANGUAGE plpgsql
SET search_path TO 'pg_catalog', 'public'
AS $$
BEGIN
    IF TG_OP = 'UPDATE' THEN
        IF OLD.revoked_at IS NULL AND
            (OLD.study_id, OLD.participant_id, OLD.enrollment_random_device_id, OLD.enrollment_attempt_id)
            IS NOT DISTINCT FROM
            (NEW.study_id, NEW.participant_id, NEW.enrollment_random_device_id, NEW.enrollment_attempt_id)
        THEN
            RETURN NEW;
        END IF;
    END IF;
    PERFORM public.chronicle_require_enrollment_device(NEW.study_id, NEW.participant_id, NEW.enrollment_random_device_id);
    RETURN NEW;
END
$$;

CREATE TRIGGER chronicle_guard_enrollment_binding
BEFORE INSERT OR UPDATE OF study_id, participant_id, enrollment_attempt_id, enrollment_random_device_id, revoked_at
ON public.participant_form_access_codes
FOR EACH ROW
WHEN (NEW.enrollment_random_device_id IS NOT NULL AND NEW.revoked_at IS NULL)
EXECUTE FUNCTION public.chronicle_guard_enrollment_binding();

CREATE FUNCTION public.chronicle_guard_enrollment_acknowledgment() RETURNS trigger
LANGUAGE plpgsql
SET search_path TO 'pg_catalog', 'public'
AS $$
DECLARE
    device_id uuid;
BEGIN
    SELECT device.random_device_id INTO device_id
    FROM public.api_keys device
    WHERE device.key_id = NEW.evidence_api_key_id
      AND device.study_id = NEW.study_id AND device.participant_id = NEW.participant_id;
    IF device_id IS NOT NULL THEN
        PERFORM public.chronicle_require_enrollment_device(NEW.study_id, NEW.participant_id, device_id);
    END IF;
    RETURN NEW;
END
$$;

-- Two pending attempts can overlap. The first acknowledgment that commits occupies the participant.
CREATE TRIGGER chronicle_guard_enrollment_acknowledgment
BEFORE INSERT ON public.participant_collection_acknowledgment
FOR EACH ROW
WHEN (NEW.collection_trigger = 'ENROLLMENT' AND NEW.evidence_api_key_id IS NOT NULL)
EXECUTE FUNCTION public.chronicle_guard_enrollment_acknowledgment();
