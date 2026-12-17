-- Run only in the disposable fresh/converted fixtures. Roll the whole probe back.
SAVEPOINT study_erasure;
SET LOCAL plpgsql.check_asserts = on;
DO $$
DECLARE
    converted boolean := to_regnamespace('chronicle_v17') IS NOT NULL;
    target uuid := '00000000-0000-4000-8000-000000000001';
    other uuid := gen_random_uuid();
    study uuid;
    candidate uuid;
    phone uuid;
    device integer;
    sid bigint;
    kept_stream bigint;
    kept_device integer;
    withdrawal uuid := gen_random_uuid();
    credential uuid := gen_random_uuid();
    op uuid := gen_random_uuid();
    lease uuid := gen_random_uuid();
    removed jsonb;
    ids bigint[];
    family text;
    remaining boolean;
BEGIN
    IF current_database() NOT IN ('chronicle_fresh','chronicle_migration_test')
       OR current_setting('server_version_num')::int / 10000 <> 19 THEN
        RAISE EXCEPTION 'Disposable PG19 fixtures only';
    END IF;
    IF converted THEN
        ASSERT (SELECT count(*) = 22 AND sum(total_rows) = 33 AND sum(unmapped_rows) = 2 FROM chronicle_v17.unresolved);
        INSERT INTO chronicle_v17.battery_telemetry (study_id,participant_id,sample_id,sample_timestamp,
            timezone,uploaded_at,level_percent,charging_state)
        VALUES (target,'streamless','erase',now(),'Etc/UTC',now(),30,'CHARGING'),
               (other,'streamless','keep',now(),'Etc/UTC',now(),40,'CHARGING');
    ELSE
        target := gen_random_uuid();
        INSERT INTO public.studies(study_id,title) VALUES (target,'Erasure fixture');
    END IF;
    INSERT INTO public.studies(study_id,title) VALUES (other,'Retained fixture');
    FOREACH study IN ARRAY ARRAY[target, other] LOOP
        candidate := gen_random_uuid();
        phone := gen_random_uuid();
        INSERT INTO public.candidates(candidate_id) VALUES (candidate);
        INSERT INTO public.study_participants(study_id,participant_id,candidate_id,participation_status)
            VALUES (study,'same-id',candidate,'ENROLLED');
        INSERT INTO public.devices(study_id,participant_id,random_device_id,device_type,source_device)
            VALUES (study,'same-id',phone,'Android','{}') RETURNING device_id INTO device;
        INSERT INTO public.streams(study_id,study_key,participant_id,device_id,source_id)
            SELECT study,study_key,'same-id',device,1 FROM public.studies WHERE study_id=study
            RETURNING stream_id INTO sid;
        INSERT INTO public.sensor_erasure_tombstones VALUES (device,10,3);
        INSERT INTO public.ios_battery_erasure_tombstones VALUES (device,sha256(uuid_send(phone)));
        INSERT INTO public.client_record_ids VALUES (sid,'same-client-id',gen_random_uuid());
        INSERT INTO public.uploads(received_at,device_id,records_sent,records_stored,records_duplicate,
            records_rejected,body_bytes,wire_bytes,family,outcome) VALUES (now(),device,1,0,1,0,100,90,23,1);
        INSERT INTO public.participant_alerts(study_id,participant_id,kind,source_id,first_seen_at,last_seen_at,details)
            VALUES (study,'same-id','NO_DATA',1,now(),now(),'{}');
        IF study=other THEN
            kept_stream := sid;
            kept_device := device;
        ELSE
            INSERT INTO public.mobile_withdrawal_requests(request_id,api_key_id,study_id,participant_id,
                random_device_id,is_already_withdrawn) VALUES (withdrawal,credential,study,'same-id',phone,false);
            UPDATE public.study_participants SET participation_status='NOT_ENROLLED'
                WHERE study_id=study AND participant_id='same-id';
        END IF;
    END LOOP;
    candidate := gen_random_uuid();
    INSERT INTO public.candidates(candidate_id) VALUES (candidate);
    INSERT INTO public.study_participants(study_id,participant_id,candidate_id,participation_status)
        VALUES (target,'still-enrolled',candidate,'ENROLLED');
    INSERT INTO public.devices(study_id,participant_id,random_device_id,device_type,source_device)
        VALUES (target,'still-enrolled',gen_random_uuid(),'Android','{}') RETURNING device_id INTO device;
    ids := ARRAY(SELECT stream_id FROM public.streams WHERE study_id=target);
    INSERT INTO public.data_deletion_operations(operation_id,study_id,mode,status,requested_by,idempotency_key,registry_version)
        VALUES (op,target,'STUDY_ERASURE','QUARANTINED','fixture',gen_random_uuid(),1);
    ASSERT NOT EXISTS (SELECT FROM public.consent_recovery_outbox WHERE event_id=op);
    BEGIN
        INSERT INTO public.uploads(received_at,device_id,records_sent,records_stored,records_duplicate,
            records_rejected,body_bytes,wire_bytes,family,outcome) VALUES (now(),device,1,0,1,0,100,90,23,1);
        RAISE EXCEPTION 'Study accepted collection during quarantine';
    EXCEPTION WHEN check_violation THEN ASSERT SQLERRM = 'Study collection stopped'; END;
    PERFORM set_config('app.is_admin','true',true);
    PERFORM set_config('app.is_deletion_worker','true',true);
    UPDATE public.data_deletion_operations SET status='ERASING',started_at=now(),worker_lease_token=lease,
        worker_lease_expires_at=now()+interval '30 minutes' WHERE operation_id=op;
    BEGIN
        PERFORM public.chronicle_erase_durable_storage(op,lease);
        RAISE EXCEPTION 'Study erase accepted without durable recovery';
    EXCEPTION WHEN SQLSTATE 'CB017' THEN NULL; END;
    BEGIN
        PERFORM public.chronicle_delete_study_rows('mobile_withdrawal_requests',target);
        RAISE EXCEPTION 'Controls erased before durable storage proof';
    EXCEPTION WHEN SQLSTATE '55000' THEN NULL; END;
    UPDATE public.consent_recovery_outbox SET durable_at=clock_timestamp() WHERE event_id IN (op,withdrawal);
    BEGIN
        PERFORM public.chronicle_erase_durable_storage(op,gen_random_uuid());
        RAISE EXCEPTION 'Wrong study lease accepted';
    EXCEPTION WHEN no_data_found THEN NULL; END;
    IF converted THEN
        BEGIN
            ALTER TABLE chronicle_v17.upload_diagnostics RENAME TO unavailable_diagnostics;
            PERFORM public.chronicle_erase_durable_storage(op,lease);
            RAISE EXCEPTION 'Incomplete study archive accepted';
        EXCEPTION WHEN undefined_table THEN NULL; END;
        ASSERT (SELECT count(*)=18 FROM public.v17_record_identity WHERE stream_id=ANY(ids));
        ASSERT (SELECT sum(total_rows)=35 AND sum(unmapped_rows)=4 FROM chronicle_v17.unresolved);
    END IF;
    SET LOCAL ROLE chronicle_app;
    removed := public.chronicle_erase_durable_storage(op,lease);
    ASSERT (removed->>'streams')::bigint = cardinality(ids);
    ASSERT (removed->>'sensor_erasure_tombstones')::bigint = 1;
    ASSERT (removed->>'ios_battery_erasure_tombstones')::bigint = 1;
    ASSERT (removed->>'participant_alerts')::bigint = 1;
    ASSERT (public.chronicle_erase_durable_storage(op,lease)->>'streams')::bigint=0;
    ASSERT NOT EXISTS (SELECT FROM public.chronicle_discover_study_erasure_tables(target)
                       WHERE table_name='consent_recovery_outbox');
    BEGIN
        PERFORM public.chronicle_delete_study_rows('consent_recovery_outbox',target);
        RAISE EXCEPTION 'Study erasure removed recovery evidence';
    EXCEPTION WHEN insufficient_privilege THEN NULL; END;
    ASSERT public.chronicle_delete_study_rows('mobile_withdrawal_requests',target)>=1;
    ASSERT public.chronicle_delete_study_rows('mobile_withdrawal_requests',target)=0;
    RESET ROLE;
    ASSERT EXISTS (SELECT FROM public.ios_battery_erasure_tombstones WHERE device_id=kept_device);
    ASSERT NOT EXISTS (SELECT FROM public.ios_battery_erasure_tombstones JOIN public.devices USING (device_id)
                       WHERE study_id=target);
    ASSERT EXISTS (SELECT FROM public.sensor_erasure_tombstones WHERE device_id=kept_device AND capture_seq=3);
    ASSERT NOT EXISTS (SELECT FROM public.sensor_erasure_tombstones JOIN public.devices USING (device_id)
                       WHERE study_id=target);
    ASSERT public.chronicle_withdrawal_durable(withdrawal,credential);
    ASSERT EXISTS (SELECT FROM public.consent_recovery_outbox WHERE event_id=withdrawal AND study_id=target
        AND participant_id='same-id' AND (payload->>'is_already_withdrawn')::boolean=false);
    ASSERT EXISTS (SELECT FROM public.data_deletion_steps WHERE operation_id=op AND asset_id='storage:streams'
        AND deleted_rows=cardinality(ids) AND attempt_count=2 AND residual_rows=0);
    ASSERT NOT EXISTS (SELECT FROM public.participant_alerts WHERE study_id=target);
    ASSERT EXISTS (SELECT FROM public.participant_alerts WHERE study_id=other AND participant_id='same-id');
    ASSERT NOT EXISTS (SELECT FROM public.streams WHERE study_id=target);
    ASSERT NOT EXISTS (SELECT FROM public.client_record_ids WHERE stream_id=ANY(ids));
    ASSERT EXISTS (SELECT FROM public.client_record_ids WHERE stream_id=kept_stream AND client_id='same-client-id');
    ASSERT EXISTS (SELECT FROM public.uploads WHERE device_id=kept_device);
    IF converted THEN
        ASSERT (SELECT count(*)=22 AND sum(value::bigint)=34 FROM jsonb_each_text(removed->'chronicle_v17'));
        ASSERT (SELECT sum(total_rows)=1 AND sum(unmapped_rows)=1 FROM chronicle_v17.unresolved);
        ASSERT EXISTS (SELECT FROM chronicle_v17.battery_telemetry WHERE study_id=other AND sample_id='keep');
        FOREACH family IN ARRAY ARRAY['historical_sensor_samples','v17_sensor_evidence','v17_usage_identity',
            'v17_usage_evidence','v17_diagnostic_identity','v17_diagnostic_evidence','v17_screen_time_identity',
            'v17_screen_time_evidence','v17_record_evidence','v17_record_identity'] LOOP
            EXECUTE format('SELECT EXISTS (SELECT FROM public.%I WHERE stream_id=ANY($1))', family)
                INTO remaining USING ids;
            ASSERT NOT remaining, family;
        END LOOP;
    END IF;
END $$;
ROLLBACK TO study_erasure;
RELEASE SAVEPOINT study_erasure;
SELECT 'Study erasure, isolation and recovery proof passed' AS result;
