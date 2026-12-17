-- Disposable encrypted fresh baseline. The owner simulates only the required writer's acknowledgement.
SAVEPOINT consent_recovery;
SET LOCAL plpgsql.check_asserts = on;
DO $$
DECLARE
    study uuid := gen_random_uuid();
    device uuid := gen_random_uuid();
    candidate uuid := gen_random_uuid();
    invitation uuid := gen_random_uuid();
    attempt uuid := gen_random_uuid();
    credential uuid := gen_random_uuid();
    withdrawal uuid := gen_random_uuid();
    operation uuid := gen_random_uuid();
    lease uuid := gen_random_uuid();
    deadline timestamptz;
BEGIN
    ASSERT current_database() = 'chronicle_fresh';
    ASSERT NOT has_table_privilege('chronicle_app','public.consent_recovery_outbox','SELECT');
    ASSERT NOT has_column_privilege('chronicle_app','public.consent_recovery_outbox','durable_at','UPDATE');
    INSERT INTO public.studies(study_id,title) VALUES (study,'Consent recovery fixture');
    INSERT INTO public.candidates(candidate_id) VALUES (candidate);
    INSERT INTO public.study_participants(study_id,participant_id,candidate_id,participation_status)
        VALUES (study,'pending',candidate,'ENROLLED');
    INSERT INTO public.participant_form_access_codes(access_code_id,token_hash,study_id,participant_id,
        form_kind,issuer_type,issued_by,expires_at)
        VALUES (invitation,gen_random_bytes(32),study,'pending','ENROLLMENT','RESEARCHER','fixture',now()+interval '1 hour');
    BEGIN
        UPDATE public.participant_form_access_codes SET exchanged_at=now(),enrollment_attempt_id=attempt,
            enrollment_source_device_hash=repeat('a',64),enrollment_random_device_id=device,
            enrollment_manifest_digest=repeat('b',64),enrollment_request_hash=repeat('c',64),
            enrollment_proposed_key_hash=repeat('d',64),enrollment_replay_expires_at=now()+interval '24 hours',
            enrollment_settings_version=1,enrollment_disclosure_version='1',
            enrollment_enabled_modules='[]',enrollment_required_modules='[]' WHERE access_code_id=invitation;
        RAISE EXCEPTION 'abort bind';
    EXCEPTION WHEN raise_exception THEN ASSERT SQLERRM = 'abort bind'; END;
    ASSERT NOT EXISTS (SELECT FROM public.consent_recovery_outbox WHERE event_id=attempt);
    UPDATE public.participant_form_access_codes SET exchanged_at=now()-interval '10 days',enrollment_attempt_id=attempt,
        enrollment_source_device_hash=repeat('a',64),enrollment_random_device_id=device,
        enrollment_manifest_digest=repeat('b',64),enrollment_request_hash=repeat('c',64),
        enrollment_proposed_key_hash=repeat('d',64),enrollment_replay_expires_at=now()-interval '9 days',
        enrollment_settings_version=1,enrollment_disclosure_version='1',
        enrollment_enabled_modules='[]',enrollment_required_modules='[]' WHERE access_code_id=invitation;
    ASSERT EXISTS (SELECT FROM public.consent_recovery_outbox WHERE event_id=attempt AND kind='ENROLLMENT'
        AND durable_at IS NULL AND payload->>'key_hash'=repeat('d',64) AND NOT payload ? 'token_hash');
    ASSERT EXISTS (SELECT FROM public.pending_enrollment_access_codes WHERE access_code_id=invitation);
    UPDATE public.participant_form_access_codes SET enrollment_replay_expires_at=now()+interval '24 hours'
        WHERE access_code_id=invitation;
    ASSERT NOT FOUND;
    BEGIN
        UPDATE public.participant_form_access_codes SET enrollment_settings_version=NULL,
            enrollment_disclosure_version=NULL,enrollment_enabled_modules=NULL,enrollment_required_modules=NULL,
            enrollment_replay_expires_at=now()+interval '24 hours' WHERE access_code_id=invitation;
        RAISE EXCEPTION 'Missing evidence authorized activation';
    EXCEPTION WHEN SQLSTATE 'CB016' THEN NULL; END;
    UPDATE public.consent_recovery_outbox SET durable_at=clock_timestamp() WHERE event_id=attempt;
    BEGIN
        UPDATE public.study_participants SET participation_status='NOT_ENROLLED' WHERE study_id=study;
        UPDATE public.study_participants SET participation_status='ENROLLED' WHERE study_id=study;
        UPDATE public.participant_form_access_codes SET enrollment_replay_expires_at=now()+interval '24 hours'
            WHERE access_code_id=invitation;
        RAISE EXCEPTION 'Generation change did not block activation';
    EXCEPTION WHEN SQLSTATE 'CB016' THEN NULL; END;
    BEGIN
        UPDATE public.participant_form_access_codes SET revoked_at=now() WHERE access_code_id=invitation;
        UPDATE public.participant_form_access_codes SET enrollment_replay_expires_at=now()+interval '24 hours'
            WHERE access_code_id=invitation;
        RAISE EXCEPTION 'Revoked invitation activated';
    EXCEPTION WHEN SQLSTATE 'CB016' THEN NULL; END;
    ASSERT EXISTS (SELECT FROM public.consent_recovery_outbox WHERE event_id=attempt AND activated_at IS NULL);
    UPDATE public.participant_form_access_codes SET enrollment_replay_expires_at=now()+interval '24 hours'
        WHERE access_code_id=invitation RETURNING enrollment_replay_expires_at INTO STRICT deadline;
    ASSERT deadline=now()+interval '24 hours';
    ASSERT EXISTS (SELECT FROM public.consent_recovery_outbox WHERE event_id=attempt AND activated_at IS NOT NULL);
    INSERT INTO public.devices(study_id, participant_id, random_device_id, device_type, source_device)
        VALUES (study,'pending',device,'Android','{}');
    INSERT INTO public.ios_battery_erasure_tombstones
        SELECT device_id,sha256(uuid_send(device)) FROM public.devices WHERE study_id=study AND random_device_id=device;
    INSERT INTO public.sensor_erasure_tombstones
        SELECT device_id,10,3 FROM public.devices WHERE study_id=study AND random_device_id=device;
    -- V17 installs without an invitation do not invent activation metadata. A revoked
    -- invitation, even after the grant was copied, can never fall through to that case.
    BEGIN
        INSERT INTO public.api_keys(key_id,study_id,key_hash,key_prefix,scope,created_by,expires_at,participant_id,random_device_id)
            VALUES (credential,study,repeat('e',64),'test','WRITE','fixture',now()+interval '1 day','pending',device);
        ASSERT EXISTS (SELECT FROM public.devices WHERE study_id=study AND random_device_id=device
            AND activation_attempt_id IS NULL AND activated_at IS NULL);
        RAISE SQLSTATE 'P1001';
    EXCEPTION WHEN SQLSTATE 'P1001' THEN NULL; END;
    BEGIN
        UPDATE public.participant_form_access_codes SET revoked_at=now() WHERE access_code_id=invitation;
        INSERT INTO public.api_keys(key_id,study_id,key_hash,key_prefix,scope,created_by,expires_at,participant_id,random_device_id)
            VALUES (credential,study,repeat('d',64),'test','WRITE','fixture',now()+interval '1 day','pending',device);
        RAISE EXCEPTION 'Revoked invitation installed a key';
    EXCEPTION WHEN SQLSTATE 'CB016' THEN NULL; END;
    ASSERT NOT EXISTS (SELECT FROM public.api_keys WHERE key_id=credential);
    ASSERT EXISTS (SELECT FROM public.devices WHERE study_id=study AND random_device_id=device
        AND activation_attempt_id IS NULL AND activated_at IS NULL);
    INSERT INTO public.api_keys(key_id,study_id,key_hash,key_prefix,scope,created_by,expires_at,participant_id,random_device_id)
        VALUES (credential,study,repeat('d',64),'test','WRITE','fixture',now()+interval '1 day','pending',device);
    ASSERT EXISTS (SELECT FROM public.devices WHERE activation_attempt_id=attempt AND activated_at IS NOT NULL);
    SET LOCAL TIME ZONE 'Asia/Kathmandu';
    INSERT INTO public.mobile_withdrawal_requests
        (request_id,api_key_id,study_id,participant_id,random_device_id,is_already_withdrawn,created_at)
        VALUES (withdrawal,credential,study,'pending',device,false,'2026-01-01 23:45:01.123456-03:30');
    ASSERT EXISTS (SELECT FROM public.consent_recovery_outbox WHERE kind='WITHDRAWAL' AND event_id=withdrawal
        AND payload->>'prior_capture_sha256' ~ '^[0-9a-f]{64}$'
        AND payload->>'created_at'='2026-01-02T03:15:01.123456Z');
    UPDATE public.study_participants SET participation_status='NOT_ENROLLED' WHERE study_id=study;
    UPDATE public.api_keys SET is_revoked=true WHERE key_id=credential;
    UPDATE public.api_keys SET is_revoked=true WHERE key_id=credential;
    ASSERT (SELECT count(*) FROM public.consent_recovery_outbox WHERE kind='REVOKE' AND event_id=credential)=1;
    ASSERT NOT public.chronicle_withdrawal_durable(withdrawal,credential);
    UPDATE public.consent_recovery_outbox SET durable_at=clock_timestamp() WHERE event_id=withdrawal;
    ASSERT public.chronicle_withdrawal_durable(withdrawal,credential);
    ASSERT NOT public.chronicle_withdrawal_durable(withdrawal,gen_random_uuid());
    -- Restoring an already-started operation supplies started_at before rearming it.
    INSERT INTO public.data_deletion_operations
        (operation_id,study_id,mode,status,requested_by,idempotency_key,registry_version,created_at,started_at)
        VALUES (operation,study,'STUDY_ERASURE','PREVIEW','fixture',gen_random_uuid(),1,
                '2026-01-02 04:00:00.123456+05:45','2026-01-01 21:30:00.02-03:00');
    UPDATE public.data_deletion_operations SET status='QUARANTINED' WHERE operation_id=operation;
    ASSERT NOT EXISTS (SELECT FROM public.consent_recovery_outbox WHERE event_id=operation);
    UPDATE public.data_deletion_operations SET status='FAILED',started_at=coalesce(started_at,now()) WHERE operation_id=operation;
    ASSERT EXISTS (SELECT FROM public.consent_recovery_outbox WHERE event_id=operation AND durable_at IS NULL
        AND payload->>'requested_at'='2026-01-01T22:15:00.123456Z'
        AND payload->>'started_at'='2026-01-02T00:30:00.020000Z');
    UPDATE public.consent_recovery_outbox SET durable_at=clock_timestamp() WHERE event_id=operation;
    UPDATE public.data_deletion_operations SET status='ERASING',started_at=coalesce(started_at,now()),
        worker_lease_token=lease,worker_lease_expires_at=now()+interval '30 minutes' WHERE operation_id=operation;
    ASSERT (SELECT count(*)=1 AND bool_and(durable_at IS NOT NULL) FROM public.consent_recovery_outbox WHERE event_id=operation);
    BEGIN
        UPDATE public.data_deletion_operations SET started_at=now() WHERE operation_id=operation;
        RAISE EXCEPTION 'Existing copy accepted for a different start';
    EXCEPTION WHEN unique_violation THEN NULL; END;
    operation := gen_random_uuid();
    INSERT INTO public.data_deletion_operations(operation_id,study_id,participant_id,mode,status,requested_by,idempotency_key,registry_version)
        VALUES (operation,study,'pending','WITHDRAW_AND_ERASE','QUARANTINED','fixture',withdrawal,1);
    ASSERT NOT EXISTS (SELECT FROM public.consent_recovery_outbox WHERE event_id=operation);
    PERFORM set_config('app.is_admin','true',true);
    PERFORM set_config('app.is_deletion_worker','true',true);
    UPDATE public.data_deletion_operations SET status='ERASING',started_at=now(),worker_lease_token=lease,
        worker_lease_expires_at=now()+interval '30 minutes' WHERE operation_id=operation;
    BEGIN
        PERFORM public.chronicle_erase_durable_storage(operation,lease);
        RAISE EXCEPTION 'Erasure ran without a durable copy';
    EXCEPTION WHEN SQLSTATE 'CB017' THEN NULL; END;
    UPDATE public.consent_recovery_outbox SET durable_at=clock_timestamp() WHERE event_id=operation;
    ASSERT public.chronicle_erase_durable_storage(operation,lease)->>'uploads' = '0';
    ASSERT public.chronicle_erase_durable_storage(operation,lease)->>'uploads' = '0';
    ASSERT NOT EXISTS (SELECT FROM public.ios_battery_erasure_tombstones JOIN public.devices USING (device_id)
                       WHERE study_id=study AND random_device_id=device);
    ASSERT EXISTS (SELECT FROM public.data_deletion_steps WHERE operation_id=operation
        AND asset_id='storage:ios_battery_erasure_tombstones' AND deleted_rows=1 AND attempt_count=2);
    ASSERT NOT EXISTS (SELECT FROM public.sensor_erasure_tombstones JOIN public.devices USING (device_id)
                       WHERE study_id=study AND random_device_id=device);
    ASSERT EXISTS (SELECT FROM public.data_deletion_steps WHERE operation_id=operation
        AND asset_id='storage:sensor_erasure_tombstones' AND deleted_rows=1 AND attempt_count=2);
    ASSERT EXISTS (SELECT FROM public.data_deletion_steps WHERE operation_id=operation
        AND asset_id='storage:uploads' AND status='VERIFIED' AND residual_rows=0 AND attempt_count=2);
END $$;
ROLLBACK TO consent_recovery;

SAVEPOINT collected_data_purge;
SET LOCAL plpgsql.check_asserts = on;
DO $$
DECLARE
    study uuid := gen_random_uuid();
    candidate uuid := gen_random_uuid();
    device integer;
    sid bigint;
    receipt bigint;
    build integer;
    op uuid := gen_random_uuid();
    lease uuid := gen_random_uuid();
    sensor bigint;
    zone integer;
    replacement jsonb;
    old_id uuid := uuidv7(interval '-1 day');
    kept_id uuid := uuidv7();
    cutoff timestamptz := uuid_extract_timestamp(kept_id);
    removed jsonb;
BEGIN
    ASSERT current_database() = 'chronicle_fresh';
    INSERT INTO public.studies(study_id,title) VALUES (study,'Purge fixture');
    INSERT INTO public.candidates(candidate_id) VALUES (candidate);
    INSERT INTO public.study_participants(study_id,participant_id,candidate_id,participation_status)
        VALUES (study,'active',candidate,'ENROLLED');
    INSERT INTO public.devices(study_id,participant_id,random_device_id,device_type,source_device)
        VALUES (study,'active',gen_random_uuid(),'Android','{}') RETURNING device_id INTO device;
    INSERT INTO public.streams(study_id,study_key,participant_id,device_id,source_id)
        SELECT study,study_key,'active',device,1 FROM public.studies WHERE study_id=study RETURNING stream_id INTO sid;
    INSERT INTO public.builds(platform,distribution,version,build_number)
        VALUES ('android','direct','purge','1') RETURNING build_id INTO build;
    INSERT INTO public.uploads(received_at,device_id,records_sent,records_stored,records_duplicate,
        records_rejected,body_bytes,wire_bytes,family,outcome)
        VALUES (now(),device,2,2,0,0,100,90,23,1) RETURNING upload_id INTO receipt;
    INSERT INTO public.client_record_ids VALUES (sid,'old',old_id),(sid,'kept',kept_id);
    INSERT INTO public.android_usage_events
        SELECT uuid_extract_timestamp(id),receipt,id,sid,cutoff+interval '1 day',0,0,1,build,0,0,2,2,false,
               'fixture','Activity','Fixture','user','UTC','Resumed' FROM unnest(ARRAY[old_id,kept_id]) id;
    -- The SQL worker checks the alias bitmap. SensorPurgeTest exercises both compressed frame codecs.
    INSERT INTO public.time_zones(name) VALUES ('Etc/Purge') RETURNING zone_id INTO zone;
    PERFORM public.chronicle_sensor_partitions_prepare(study_key,now()) FROM public.studies WHERE study_id=study;
    INSERT INTO public.streams(study_id,study_key,participant_id,device_id,source_id)
        SELECT study,study_key,'active',device,9 FROM public.studies WHERE study_id=study RETURNING stream_id INTO sensor;
    INSERT INTO public.android_sensor_bursts
        SELECT now(),cutoff-interval '1 second',cutoff,receipt,sensor,-1,zone,0,build,study_key,2,1,1,0,'fixture'::bytea
        FROM public.studies WHERE study_id=study;
    INSERT INTO public.client_sensor_ids VALUES (sensor,-1,gen_random_uuid(),0),(sensor,-1,gen_random_uuid(),1);
    replacement := jsonb_build_array(jsonb_build_object('stream_id',sensor,'capture_seq',-1,'reading_count',1,
        'quality_flags',6,'codec',1,'payload',encode(decode('00000000020002ff','hex'),'base64')));
    PERFORM set_config('app.is_admin','true',true);
    PERFORM set_config('app.is_deletion_worker','true',true);
    INSERT INTO public.data_deletion_operations(operation_id,study_id,participant_id,mode,status,requested_by,
        idempotency_key,registry_version,started_at,worker_lease_token,worker_lease_expires_at)
        VALUES (op,study,'active','COLLECTED_DATA_PURGE','ERASING','fixture',gen_random_uuid(),1,
                cutoff,lease,now()+interval '30 minutes');
    BEGIN
        PERFORM public.chronicle_erase_durable_storage(op,lease);
        RAISE EXCEPTION 'Purge ran without durable recovery';
    EXCEPTION WHEN SQLSTATE 'CB017' THEN NULL; END;
    UPDATE public.consent_recovery_outbox SET durable_at=clock_timestamp() WHERE event_id=op;
    BEGIN
        PERFORM public.chronicle_erase_durable_storage(op,lease);
        RAISE EXCEPTION 'Purge ran without its cutoff';
    EXCEPTION WHEN check_violation THEN NULL; END;
    INSERT INTO public.participant_purge_cutoffs(study_id,participant_block_token,cutoff_at)
        VALUES (study,public.chronicle_participant_block_token(study,'active'),cutoff);
    BEGIN
        INSERT INTO public.upload_loss_counts VALUES (1,1,device,current_date,1,1);
        RAISE EXCEPTION 'Collection accepted during purge';
    EXCEPTION WHEN check_violation THEN NULL; END;
    SET LOCAL ROLE chronicle_app;
    ASSERT (SELECT count(*) = 1 FROM public.chronicle_purge_bursts(op,lease));
    BEGIN
        PERFORM public.chronicle_erase_durable_storage(op,lease);
        RAISE EXCEPTION 'Purge skipped mixed burst';
    EXCEPTION WHEN check_violation THEN NULL; END;
    BEGIN
        PERFORM public.chronicle_erase_durable_storage(op,lease,replacement || replacement);
        RAISE EXCEPTION 'Purge accepted duplicate trim';
    EXCEPTION WHEN check_violation THEN NULL; END;
    removed := public.chronicle_erase_durable_storage(op,lease,replacement);
    ASSERT removed->>'android_usage_events' = '1' AND removed->>'trimmed_sensor_readings' = '1';
    ASSERT public.chronicle_erase_durable_storage(op,lease,replacement)->>'android_usage_events' = '0';
    RESET ROLE;
    ASSERT (SELECT count(*)=1 AND bool_and(record_id=kept_id) FROM public.android_usage_events WHERE stream_id=sid);
    ASSERT (SELECT count(*)=1 AND bool_and(record_id=kept_id) FROM public.client_record_ids WHERE stream_id=sid);
    ASSERT EXISTS (SELECT FROM public.uploads WHERE upload_id=receipt);
    ASSERT (SELECT count(*)=1 AND bool_and(original_position=1) FROM public.client_sensor_ids WHERE stream_id=sensor);
    ASSERT (SELECT records_total=1 FROM public.stream_status WHERE stream_id=sensor);
    ASSERT EXISTS (SELECT FROM public.data_deletion_steps WHERE operation_id=op
        AND asset_id='storage:android_usage_events' AND status='VERIFIED' AND deleted_rows=1 AND residual_rows=0);
    UPDATE public.data_deletion_operations SET status='COMPLETED',worker_lease_token=NULL,worker_lease_expires_at=NULL
        WHERE operation_id=op;
    ASSERT EXISTS (SELECT FROM public.study_participants WHERE study_id=study AND participation_status='ENROLLED'
        AND processing_blocked_at IS NULL);
    INSERT INTO public.upload_loss_counts VALUES (1,1,device,current_date,1,1);
    BEGIN
        PERFORM public.chronicle_erase_durable_storage(op,lease);
        RAISE EXCEPTION 'Completed purge replayed';
    EXCEPTION WHEN no_data_found THEN NULL; END;
END $$;
ROLLBACK TO collected_data_purge;
