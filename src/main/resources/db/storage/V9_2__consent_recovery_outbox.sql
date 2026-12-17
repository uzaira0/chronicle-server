-- The required repository writer owns durable_at and advances the cursor in the same transaction.
-- Identity gaps are legal after rollback. Only committed events enter the signed chain.
CREATE TABLE public.consent_cursor (
    chain uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    seq bigint NOT NULL DEFAULT 0 CHECK (seq >= 0),
    digest text NOT NULL DEFAULT repeat('0',64) CHECK (digest ~ '^[[:xdigit:]]{64}$')
) USING tde_heap;
CREATE UNIQUE INDEX consent_single_cursor ON public.consent_cursor ((true));
INSERT INTO public.consent_cursor DEFAULT VALUES;

CREATE TABLE public.consent_recovery_outbox (
    ordinal bigint GENERATED ALWAYS AS IDENTITY UNIQUE,
    kind text NOT NULL CHECK (kind IN ('ENROLLMENT','WITHDRAWAL','ERASURE','CANCEL','REVOKE','DECISION')),
    event_id uuid NOT NULL,
    study_id uuid NOT NULL,
    participant_id text,
    payload jsonb NOT NULL,
    durable_at timestamptz,
    activated_at timestamptz,
    PRIMARY KEY (kind, event_id),
    CHECK (participant_id IS NOT NULL OR (kind = 'ERASURE' AND payload->>'mode' IS NOT DISTINCT FROM 'STUDY_ERASURE')),
    CHECK (activated_at IS NULL OR (kind = 'ENROLLMENT' AND durable_at IS NOT NULL))
) USING tde_heap;
CREATE INDEX consent_pending ON public.consent_recovery_outbox (ordinal) WHERE durable_at IS NULL;
ALTER TABLE public.consent_recovery_outbox ALTER COLUMN participant_id SET STATISTICS 0;
ALTER TABLE public.consent_recovery_outbox ALTER COLUMN payload SET STATISTICS 0;
REVOKE ALL ON public.consent_cursor, public.consent_recovery_outbox FROM PUBLIC, chronicle_app;
ALTER TABLE public.consent_cursor ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.consent_cursor FORCE ROW LEVEL SECURITY;
ALTER TABLE public.consent_recovery_outbox ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.consent_recovery_outbox FORCE ROW LEVEL SECURITY;

-- Restriction capture also covers dashboard revocation and cancellation. No session token,
-- invitation token or plaintext mobile key may enter the recovery log.
CREATE FUNCTION public.chronicle_queue_consent() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
    event_kind text;
    event_key uuid;
    details jsonb;
BEGIN
    CASE TG_TABLE_NAME
        WHEN 'participant_collection_acknowledgment' THEN
            event_kind := 'DECISION';
            event_key := NEW.id;
            details := jsonb_build_object('signature_sha256', encode(sha256(NEW.receipt_signature),'hex'));
        WHEN 'participant_form_access_codes' THEN
            event_key := NEW.enrollment_attempt_id;
            event_kind := 'ENROLLMENT';
            details := jsonb_build_object(
                'access_code_id', NEW.access_code_id, 'random_device_id', NEW.enrollment_random_device_id,
                'hard_stop_generation', (SELECT hard_stop_generation FROM public.study_participants
                    WHERE study_id = NEW.study_id AND participant_id = NEW.participant_id FOR SHARE),
                'manifest_digest', NEW.enrollment_manifest_digest, 'request_hash', NEW.enrollment_request_hash,
                'source_device_hash', NEW.enrollment_source_device_hash,
                'key_hash', NEW.enrollment_proposed_key_hash, 'settings_version', NEW.enrollment_settings_version,
                'disclosure_version', NEW.enrollment_disclosure_version,
                'enabled_modules', NEW.enrollment_enabled_modules, 'required_modules', NEW.enrollment_required_modules);
            -- A pending receipt remains cancellable and admits only the original protected retry.
            NEW.enrollment_replay_expires_at := 'infinity';
        WHEN 'cancelled_enrollment_attempts' THEN
            INSERT INTO public.consent_recovery_outbox(kind, event_id, study_id, participant_id, payload)
            SELECT 'CANCEL', NEW.attempt_id, study_id, participant_id, '{}'::jsonb
            FROM public.participant_form_access_codes WHERE enrollment_attempt_id = NEW.attempt_id;
            RETURN NEW;
        WHEN 'mobile_withdrawal_requests' THEN
            event_kind := 'WITHDRAWAL';
            event_key := NEW.request_id;
            details := jsonb_build_object('api_key_id', NEW.api_key_id, 'random_device_id', NEW.random_device_id,
                'is_already_withdrawn', NEW.is_already_withdrawn,
                'created_at', to_char(NEW.created_at AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.US"Z"'));
            -- A pause, completion or re-enrollment can occur between backup and withdrawal.
            -- Bind the state locked by the first request, before the status trigger runs.
            -- Built-in binary types keep the digest independent of zone and user-defined OIDs.
            IF NOT NEW.is_already_withdrawn THEN
                details := details || jsonb_build_object('prior_capture_sha256', (
                    SELECT encode(sha256(record_send(ROW(p.participation_status::text,
                        p.hard_stop_generation, p.hard_stopped_at, p.capture_cutoff_at,
                        p.closed_capture_windows))), 'hex')
                    FROM public.study_participants p
                    WHERE p.study_id = NEW.study_id AND p.participant_id = NEW.participant_id
                    FOR SHARE
                ));
            END IF;
        WHEN 'api_keys' THEN
            event_kind := 'REVOKE';
            event_key := NEW.key_id;
            details := jsonb_build_object('random_device_id', NEW.random_device_id);
        WHEN 'data_deletion_operations' THEN
            event_kind := 'ERASURE';
            event_key := NEW.operation_id;
            details := jsonb_build_object('mode', NEW.mode, 'idempotency_key', NEW.idempotency_key,
                'requested_at', to_char(NEW.created_at AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.US"Z"'),
                'started_at', to_char(NEW.started_at AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.US"Z"'));
    END CASE;
    INSERT INTO public.consent_recovery_outbox(kind, event_id, study_id, participant_id, payload)
    VALUES (event_kind, event_key, NEW.study_id, NEW.participant_id, details)
    ON CONFLICT (kind,event_id) DO NOTHING;
    -- A checkpoint may replay a signed decision whose outbox row survived.
    -- Erasure retries can also present the same irreversible start.
    -- Never overwrite the original fact or reuse evidence from another target.
    IF NOT FOUND AND NOT EXISTS (
        SELECT FROM public.consent_recovery_outbox e
        WHERE e.kind = event_kind AND e.event_id = event_key AND e.study_id = NEW.study_id
          AND e.participant_id IS NOT DISTINCT FROM NEW.participant_id
          AND CASE event_kind
              WHEN 'DECISION' THEN e.payload = details
              WHEN 'ERASURE' THEN e.payload->>'mode' = details->>'mode'
                  AND e.payload->>'idempotency_key' = details->>'idempotency_key'
                  AND (e.payload->>'started_at')::timestamptz = (details->>'started_at')::timestamptz
              ELSE false
          END
    ) THEN
        RAISE unique_violation USING MESSAGE = 'Conflicting recovery event';
    END IF;
    RETURN NEW;
END
$$;
REVOKE ALL ON FUNCTION public.chronicle_queue_consent() FROM PUBLIC;

-- The observation-only SQL fixture has no credential or deletion controls.
DO $$
BEGIN
    -- Only a newly signed original can establish independent recovery evidence.
    IF EXISTS (SELECT FROM pg_attribute WHERE attrelid = to_regclass('public.participant_collection_acknowledgment')
               AND attname = 'receipt_signature' AND NOT attisdropped) THEN
        CREATE TRIGGER queue_signed_decision AFTER INSERT ON public.participant_collection_acknowledgment
            FOR EACH ROW WHEN (NEW.receipt_provenance = 2) EXECUTE FUNCTION public.chronicle_queue_consent();
    END IF;
    IF to_regclass('public.participant_form_access_codes') IS NOT NULL THEN
        CREATE TRIGGER queue_enrollment BEFORE UPDATE OF enrollment_attempt_id
        ON public.participant_form_access_codes FOR EACH ROW
        WHEN (NEW.enrollment_attempt_id IS NOT NULL AND OLD.enrollment_attempt_id IS NULL)
        EXECUTE FUNCTION public.chronicle_queue_consent();
        CREATE TRIGGER queue_cancellation AFTER INSERT ON public.cancelled_enrollment_attempts FOR EACH ROW
        EXECUTE FUNCTION public.chronicle_queue_consent();
        CREATE TRIGGER queue_withdrawal AFTER INSERT ON public.mobile_withdrawal_requests
        FOR EACH ROW EXECUTE FUNCTION public.chronicle_queue_consent();
        CREATE TRIGGER queue_key_revocation AFTER UPDATE OF is_revoked ON public.api_keys
        FOR EACH ROW WHEN (NEW.participant_id IS NOT NULL AND NEW.is_revoked AND NOT OLD.is_revoked)
        EXECUTE FUNCTION public.chronicle_queue_consent();
        -- A scheduled study deletion can still be cancelled. Record the owner's irreversible start.
        -- Reconciliation can restore started_at in PREVIEW, then rearm as FAILED.
        CREATE TRIGGER queue_erasure AFTER INSERT OR UPDATE OF started_at, status ON public.data_deletion_operations
        FOR EACH ROW WHEN (NEW.started_at IS NOT NULL AND NEW.status IN ('ERASING','VERIFYING','FAILED'))
        EXECUTE FUNCTION public.chronicle_queue_consent();

        -- Import existing restrictions as pending work. Neither a historical request
        -- nor a prior worker lease proves the independent repository has a copy.
        INSERT INTO public.consent_recovery_outbox(kind,event_id,study_id,participant_id,payload)
        SELECT 'WITHDRAWAL', request_id, study_id, participant_id,
               jsonb_build_object('api_key_id',api_key_id,'random_device_id',random_device_id,
                                  'is_already_withdrawn',is_already_withdrawn,
                                  'created_at',to_char(created_at AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.US"Z"'))
        FROM public.mobile_withdrawal_requests ORDER BY created_at, request_id;
        INSERT INTO public.consent_recovery_outbox(kind,event_id,study_id,participant_id,payload)
        SELECT 'ERASURE', operation_id, study_id, participant_id,
               jsonb_build_object('mode',mode,'idempotency_key',idempotency_key,
                                  'requested_at',to_char(created_at AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.US"Z"'),
                                  'started_at',to_char(started_at AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.US"Z"'))
        FROM public.data_deletion_operations
        WHERE started_at IS NOT NULL AND status IN ('ERASING','VERIFYING','FAILED')
        ORDER BY started_at, operation_id;
    END IF;
END $$;

-- The caller already holds the invitation and device locks and matched every field of
-- the protected retry. Only this transition can turn the pending receipt into a finite one.
CREATE FUNCTION public.chronicle_activate_consent() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
    grant_row public.consent_recovery_outbox;
    participant public.study_participants;
BEGIN
    SELECT * INTO grant_row FROM public.consent_recovery_outbox
    WHERE kind = 'ENROLLMENT' AND event_id = NEW.enrollment_attempt_id AND study_id = NEW.study_id
      AND participant_id = NEW.participant_id AND activated_at IS NULL
      AND payload->>'access_code_id' = NEW.access_code_id::text
      AND payload->>'random_device_id' = NEW.enrollment_random_device_id::text
      AND payload->>'manifest_digest' = NEW.enrollment_manifest_digest
      AND payload->>'request_hash' = NEW.enrollment_request_hash
      AND payload->>'source_device_hash' = NEW.enrollment_source_device_hash
      AND payload->>'key_hash' = NEW.enrollment_proposed_key_hash
      AND payload->>'settings_version' = NEW.enrollment_settings_version::text
      AND payload->>'disclosure_version' = NEW.enrollment_disclosure_version
      AND payload->'enabled_modules' = NEW.enrollment_enabled_modules
      AND payload->'required_modules' = NEW.enrollment_required_modules
    FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION USING ERRCODE = 'CB016', MESSAGE = 'Missing or mismatched enrollment evidence';
    END IF;
    IF grant_row.durable_at IS NULL THEN RETURN NULL; END IF;
    SELECT * INTO participant FROM public.study_participants
    WHERE study_id = NEW.study_id AND participant_id = NEW.participant_id FOR SHARE;
    IF NEW.revoked_at IS NOT NULL OR participant.processing_blocked_at IS NOT NULL
       OR participant.participation_status IN ('NOT_ENROLLED','ERASED')
       OR participant.hard_stop_generation IS DISTINCT FROM (grant_row.payload->>'hard_stop_generation')::bigint
       OR EXISTS (SELECT FROM public.cancelled_enrollment_attempts WHERE attempt_id = NEW.enrollment_attempt_id)
       OR EXISTS (SELECT FROM public.api_keys WHERE key_hash = NEW.enrollment_proposed_key_hash AND is_revoked)
       OR EXISTS (SELECT FROM public.mobile_withdrawal_requests
                  WHERE study_id = NEW.study_id AND participant_id = NEW.participant_id)
       OR EXISTS (SELECT FROM public.data_deletion_operations WHERE study_id = NEW.study_id
                  AND (participant_id = NEW.participant_id OR mode = 'STUDY_ERASURE')
                  AND status NOT IN ('PREVIEW','CANCELLED') AND created_at >= NEW.exchanged_at)
       OR public.chronicle_has_participant_erasure(NEW.study_id, NEW.participant_id) THEN
        RAISE EXCEPTION USING ERRCODE = 'CB016', MESSAGE = 'Enrollment no longer authorized';
    END IF;
    PERFORM public.chronicle_require_enrollment_device(NEW.study_id, NEW.participant_id, NEW.enrollment_random_device_id);
    UPDATE public.consent_recovery_outbox SET activated_at = clock_timestamp() WHERE ordinal = grant_row.ordinal;
    RETURN NEW;
END
$$;
REVOKE ALL ON FUNCTION public.chronicle_activate_consent() FROM PUBLIC;

-- Registration creates the device between grant activation and key installation.
-- Fence restrictions that committed in that interval and stamp the original activation.
CREATE FUNCTION public.chronicle_install_consent() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
    grant_row public.consent_recovery_outbox;
    binding record;
BEGIN
    -- Lock even revoked invitations. Only a missing binding or a historical
    -- finite binding without a grant can follow the pre-transition path.
    BEGIN
        SELECT c.enrollment_attempt_id, c.revoked_at, c.enrollment_replay_expires_at INTO STRICT binding
        FROM public.participant_form_access_codes c
        WHERE c.study_id = NEW.study_id AND c.participant_id = NEW.participant_id
          AND c.enrollment_random_device_id = NEW.random_device_id AND c.enrollment_proposed_key_hash = NEW.key_hash
        FOR SHARE;
    EXCEPTION WHEN no_data_found THEN RETURN NEW;
    END;
    IF binding.revoked_at IS NOT NULL OR NOT COALESCE(isfinite(binding.enrollment_replay_expires_at),false) THEN
        RAISE EXCEPTION USING ERRCODE = 'CB016', MESSAGE = 'Enrollment no longer authorized';
    END IF;
    SELECT * INTO grant_row FROM public.consent_recovery_outbox
    WHERE kind = 'ENROLLMENT' AND event_id = binding.enrollment_attempt_id;
    IF NOT FOUND THEN RETURN NEW; END IF;
    IF grant_row.activated_at IS NULL OR grant_row.durable_at IS NULL
       OR public.chronicle_has_participant_erasure(NEW.study_id, NEW.participant_id)
       OR EXISTS (SELECT FROM public.mobile_withdrawal_requests
                  WHERE study_id = NEW.study_id AND participant_id = NEW.participant_id) THEN
        RAISE EXCEPTION USING ERRCODE = 'CB016', MESSAGE = 'Enrollment no longer authorized';
    END IF;
    PERFORM FROM public.study_participants WHERE study_id = NEW.study_id AND participant_id = NEW.participant_id
        AND processing_blocked_at IS NULL AND participation_status = 'ENROLLED'
        AND hard_stop_generation = COALESCE((grant_row.payload->>'hard_stop_generation')::bigint, 0)
        FOR SHARE;
    IF NOT FOUND THEN RAISE EXCEPTION USING ERRCODE = 'CB016', MESSAGE = 'Stale enrollment generation'; END IF;
    UPDATE public.devices SET activated_at = grant_row.activated_at, activation_attempt_id = grant_row.event_id
    WHERE study_id = NEW.study_id AND participant_id = NEW.participant_id AND random_device_id = NEW.random_device_id;
    IF NOT FOUND THEN RAISE check_violation USING MESSAGE = 'Missing enrollment device'; END IF;
    RETURN NEW;
END
$$;
REVOKE ALL ON FUNCTION public.chronicle_install_consent() FROM PUBLIC;
DO $$
BEGIN
    IF to_regclass('public.participant_form_access_codes') IS NOT NULL THEN
        CREATE TRIGGER install_consent BEFORE INSERT ON public.api_keys FOR EACH ROW
        WHEN (NEW.random_device_id IS NOT NULL AND NOT NEW.is_revoked)
        EXECUTE FUNCTION public.chronicle_install_consent();
        CREATE TRIGGER activate_consent BEFORE UPDATE OF enrollment_replay_expires_at
        ON public.participant_form_access_codes FOR EACH ROW
        WHEN (OLD.enrollment_replay_expires_at = 'infinity' AND isfinite(NEW.enrollment_replay_expires_at))
        EXECUTE FUNCTION public.chronicle_activate_consent();
    END IF;
END $$;

CREATE FUNCTION public.chronicle_withdrawal_durable(request uuid, device_key uuid) RETURNS boolean
LANGUAGE sql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
    SELECT EXISTS (SELECT FROM public.consent_recovery_outbox
        WHERE kind = 'WITHDRAWAL' AND event_id = request AND payload->>'api_key_id' = device_key::text
          AND durable_at IS NOT NULL)
$$;
REVOKE ALL ON FUNCTION public.chronicle_withdrawal_durable(uuid,uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.chronicle_withdrawal_durable(uuid,uuid) TO chronicle_app;

-- A phone may erase held originals after seeing this cutoff. The operation survives
-- completion by block token, even when its participant_id has been cleared.
CREATE FUNCTION public.chronicle_purge_durable(op uuid, study uuid, subject_token text, cutoff timestamptz)
RETURNS boolean LANGUAGE plpgsql STABLE STRICT SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
BEGIN
    RETURN EXISTS (
        SELECT FROM public.data_deletion_operations d
        JOIN public.consent_recovery_outbox e ON e.kind='ERASURE' AND e.event_id=d.operation_id
        WHERE d.operation_id=op AND d.study_id=study AND d.participant_block_token=subject_token
          AND d.status IN ('ERASING','VERIFYING','FAILED','COMPLETED')
          AND d.mode='COLLECTED_DATA_PURGE' AND d.started_at=cutoff AND isfinite(cutoff)
          AND e.durable_at IS NOT NULL AND e.study_id=d.study_id
          AND public.chronicle_participant_block_token(e.study_id,e.participant_id)=subject_token
          AND e.payload->>'mode'=d.mode AND e.payload->>'idempotency_key'=d.idempotency_key::text
          AND (e.payload->>'started_at')::timestamptz=cutoff
    );
END $$;
REVOKE ALL ON FUNCTION public.chronicle_purge_durable(uuid,uuid,text,timestamptz) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.chronicle_purge_durable(uuid,uuid,text,timestamptz) TO chronicle_app;

-- The app cannot execute the raw privileged V7 function. Require both the worker's
-- live lease and an acknowledged operation with its original target and cutoff.
CREATE FUNCTION public.chronicle_durable_erasure(op uuid, lease uuid,
    OUT study_id uuid, OUT participant_id text, OUT mode text, OUT started_at timestamptz)
LANGUAGE plpgsql SET search_path = pg_catalog, pg_temp AS $$
DECLARE
    operation record;
BEGIN
    IF public.chronicle_is_deletion_worker() IS NOT TRUE THEN
        RAISE insufficient_privilege USING MESSAGE = 'Deletion worker required';
    END IF;
    SELECT d.* INTO STRICT operation FROM public.data_deletion_operations d
    WHERE d.operation_id = op AND d.status = 'ERASING' AND d.worker_lease_token = lease
      AND d.worker_lease_expires_at > clock_timestamp() FOR UPDATE;
    IF NOT EXISTS (SELECT FROM public.consent_recovery_outbox e
        WHERE kind = 'ERASURE' AND event_id = op AND e.study_id = operation.study_id
          AND e.participant_id IS NOT DISTINCT FROM operation.participant_id
          AND payload->>'mode' = operation.mode AND payload->>'idempotency_key' = operation.idempotency_key::text
          AND (payload->>'started_at')::timestamptz = operation.started_at AND durable_at IS NOT NULL) THEN
        RAISE EXCEPTION USING ERRCODE = 'CB017', MESSAGE = 'Erasure recovery backup pending';
    END IF;
    IF operation.mode = 'COLLECTED_DATA_PURGE' THEN
        PERFORM FROM public.participant_purge_cutoffs c WHERE c.study_id = operation.study_id
            AND c.participant_block_token = public.chronicle_participant_block_token(operation.study_id, operation.participant_id)
            AND c.cutoff_at >= operation.started_at AND isfinite(operation.started_at) FOR SHARE;
        IF NOT FOUND THEN RAISE check_violation USING MESSAGE = 'Missing participant purge cutoff'; END IF;
    END IF;
    study_id := operation.study_id;
    participant_id := operation.participant_id;
    mode := operation.mode;
    started_at := operation.started_at;
END $$;
REVOKE ALL ON FUNCTION public.chronicle_durable_erasure(uuid,uuid) FROM PUBLIC;

-- Only the codec worker can distinguish retained samples inside a compressed burst.
CREATE FUNCTION public.chronicle_purge_bursts(op uuid, lease uuid)
RETURNS TABLE(stream_id bigint, capture_seq bigint, burst_start timestamptz, cutoff_at timestamptz,
              reading_count smallint, value_count smallint, codec smallint, payload bytea,
              burst_end timestamptz, quality_flags smallint)
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
    operation record;
BEGIN
    SELECT * INTO STRICT operation FROM public.chronicle_durable_erasure(op, lease);
    IF operation.mode <> 'COLLECTED_DATA_PURGE' THEN RETURN; END IF;
    RETURN QUERY SELECT b.stream_id,b.capture_seq,b.burst_start,operation.started_at,b.reading_count,
                        b.value_count,b.codec,b.payload,b.burst_end,b.quality_flags
        FROM public.android_sensor_bursts b JOIN public.streams s USING (stream_id)
        WHERE s.study_id = operation.study_id AND s.participant_id = operation.participant_id
          AND b.burst_start < operation.started_at AND b.burst_end >= operation.started_at
        ORDER BY b.stream_id,b.capture_seq FOR UPDATE OF b;
END $$;
REVOKE ALL ON FUNCTION public.chronicle_purge_bursts(uuid,uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.chronicle_purge_bursts(uuid,uuid) TO chronicle_app;

CREATE FUNCTION public.chronicle_erase_durable_storage(op uuid, lease uuid, trims jsonb DEFAULT '[]') RETURNS jsonb
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
    operation record;
    counts jsonb;
    expected bigint;
    applied bigint;
    trimmed bigint;
BEGIN
    SELECT * INTO STRICT operation FROM public.chronicle_durable_erasure(op, lease);
    IF operation.mode = 'COLLECTED_DATA_PURGE' THEN
        WITH mixed AS MATERIALIZED (SELECT * FROM public.chronicle_purge_bursts(op, lease)),
        replacements AS (
            SELECT stream_id,capture_seq,reading_count,quality_flags,codec,decode(payload,'base64') AS payload
            FROM jsonb_to_recordset(trims) AS t(stream_id bigint,capture_seq bigint,reading_count smallint,
                                                quality_flags smallint,codec smallint,payload text)
        ), positions AS (
            SELECT *,get_byte(payload,4) + 256 * get_byte(payload,5) AS original_count
            FROM replacements WHERE octet_length(payload) >= 8
        ), changed AS (
            UPDATE public.android_sensor_bursts b SET reading_count=t.reading_count,quality_flags=t.quality_flags,
                codec=t.codec,payload=t.payload
            FROM mixed m JOIN positions t USING (stream_id,capture_seq)
            WHERE (b.stream_id,b.capture_seq,b.burst_start) = (m.stream_id,m.capture_seq,m.burst_start)
              AND t.reading_count BETWEEN 1 AND m.reading_count AND t.quality_flags BETWEEN 4 AND 7
              AND t.codec = m.codec AND substring(t.payload FOR 4)=decode('00000000','hex')
              AND t.original_count = CASE WHEN m.quality_flags & 4 = 0 THEN m.reading_count
                                          ELSE get_byte(m.payload,4) + 256 * get_byte(m.payload,5) END
              AND octet_length(t.payload) > 6 + (t.original_count + 7) / 8
              AND bit_count(substring(t.payload FROM 7 FOR (t.original_count + 7) / 8)) = t.reading_count
              AND (t.reading_count < m.reading_count OR
                   (t.payload,t.codec,t.quality_flags) = (m.payload,m.codec,m.quality_flags))
            RETURNING m.reading_count-t.reading_count AS removed
        )
        SELECT (SELECT count(*) FROM mixed),count(*),coalesce(sum(removed),0)
            INTO expected,applied,trimmed FROM changed;
        IF applied <> expected OR applied IS DISTINCT FROM jsonb_array_length(trims) THEN
            RAISE check_violation USING MESSAGE = 'Incomplete sensor purge';
        END IF;
    ELSIF trims IS DISTINCT FROM '[]'::jsonb THEN
        RAISE check_violation USING MESSAGE = 'Unexpected sensor trim';
    END IF;
    counts := public.chronicle_erase_storage(op, lease);
    IF operation.mode = 'COLLECTED_DATA_PURGE' THEN
        counts := counts || jsonb_build_object('trimmed_sensor_readings',trimmed);
    ELSIF EXISTS (SELECT FROM public.streams WHERE study_id = operation.study_id AND (operation.mode = 'STUDY_ERASURE' OR participant_id = operation.participant_id))
       OR EXISTS (SELECT FROM public.uploads JOIN public.devices USING (device_id)
                  WHERE study_id = operation.study_id AND (operation.mode = 'STUDY_ERASURE' OR participant_id = operation.participant_id))
       OR EXISTS (SELECT FROM public.upload_loss_counts JOIN public.devices USING (device_id)
                  WHERE study_id = operation.study_id AND (operation.mode = 'STUDY_ERASURE' OR participant_id = operation.participant_id)) THEN
        RAISE check_violation USING MESSAGE = 'Erasure left storage rows';
    END IF;
    -- Include V7 counts in the existing deletion proof, preserving the first sweep on retry.
    INSERT INTO public.data_deletion_steps(operation_id, study_id, asset_id, ordinal, status, attempt_count,
        deleted_rows, residual_rows, verified_at)
    SELECT op, operation.study_id, 'storage:' || family,
        (SELECT COALESCE(max(ordinal), -1) FROM public.data_deletion_steps WHERE operation_id = op)
            + row_number() OVER (ORDER BY family),
        'VERIFIED', 1, removed, 0, clock_timestamp()
    FROM (
        SELECT key AS family, value::bigint AS removed FROM jsonb_each_text(counts - 'chronicle_v17')
        UNION ALL
        SELECT 'chronicle_v17.' || key, value::bigint FROM jsonb_each_text(counts->'chronicle_v17')
    ) erased
    ON CONFLICT (operation_id, asset_id) DO UPDATE SET
        attempt_count = data_deletion_steps.attempt_count + 1,
        deleted_rows = data_deletion_steps.deleted_rows + EXCLUDED.deleted_rows,
        verified_at = EXCLUDED.verified_at;
    RETURN counts;
END
$$;
REVOKE ALL ON FUNCTION public.chronicle_erase_durable_storage(uuid,uuid,jsonb) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.chronicle_erase_durable_storage(uuid,uuid,jsonb) TO chronicle_app;


-- Keep V17's table allowlist, worker checks and ACLs. The recovery log must survive
-- the generic study sweep, and controls cannot disappear before the storage proof.
DO $$
DECLARE
    procedure_id regprocedure;
    definition text;
BEGIN
    IF to_regclass('public.participant_form_access_codes') IS NULL THEN RETURN; END IF;
    FOREACH procedure_id IN ARRAY ARRAY[
        'public.chronicle_count_study_rows_for_erasure(text,uuid)'::regprocedure,
        'public.chronicle_discover_study_erasure_tables(uuid)'::regprocedure,
        'public.chronicle_delete_study_rows(text,uuid)'::regprocedure
    ] LOOP
        definition := pg_get_functiondef(procedure_id);
        IF strpos(definition, '''data_deletion_audit_outbox''') = 0 THEN
            RAISE EXCEPTION 'Missing study erasure exclusions';
        END IF;
        definition := replace(definition, '''data_deletion_audit_outbox''',
            '''data_deletion_audit_outbox'', ''consent_recovery_outbox''');
        IF procedure_id = 'public.chronicle_delete_study_rows(text,uuid)'::regprocedure THEN
            IF strpos(definition, 'operation.worker_lease_expires_at > now()') = 0 THEN
                RAISE EXCEPTION 'Missing study erasure lease check';
            END IF;
            definition := replace(definition, 'operation.worker_lease_expires_at > now()', $guard$
                operation.worker_lease_expires_at > clock_timestamp()
                AND operation.participant_id IS NULL
                AND EXISTS (
                    SELECT FROM public.consent_recovery_outbox e
                    JOIN public.data_deletion_steps s ON s.operation_id = e.event_id AND s.study_id = e.study_id
                    WHERE e.kind = 'ERASURE' AND e.event_id = operation.operation_id AND e.study_id = target_study_id
                      AND e.durable_at IS NOT NULL AND e.payload->>'mode' = 'STUDY_ERASURE'
                      AND s.asset_id = 'storage:streams' AND s.status = 'VERIFIED' AND s.residual_rows = 0
                )$guard$);
        END IF;
        EXECUTE definition;
    END LOOP;
END $$;
