-- Synthetic, isolated, fresh PG19 only. Roll back every fixture row.
SAVEPOINT alerts;
SET LOCAL plpgsql.check_asserts = on;
DO $$
DECLARE
    study uuid := gen_random_uuid();
    forbidden_status text;
    rejected_by text;
    other uuid := gen_random_uuid();
    candidate uuid := gen_random_uuid();
    phone uuid := gen_random_uuid();
    credential uuid := gen_random_uuid();
    device integer;
    sid bigint;
    diagnostic bigint;
    receipt bigint;
    build integer;
    question uuid;
    sensor bigint;
    lifecycle bigint;
    stamp timestamptz := date_trunc('milliseconds', now() - interval '1 hour');
    zone integer;
    study_number integer;
    sample_at timestamptz := ((now() AT TIME ZONE 'UTC' - interval '18 hours')::date - 1 + time '04:00') AT TIME ZONE 'UTC';
    event public.android_usage_events;
    code integer;
    policy jsonb := '{"settings_version":1,"first_contiguous_version":1,
        "epoch_android_usage_events":1,"epoch_android_device_lifecycle":1,
        "epoch_android_sensor_accelerometer":1,"epoch_android_battery":1,
        "NOT_ENROLLED":86400,"android_sensor_accelerometer":86400,
        "android_usage_events":86400,"android_device_lifecycle":86400,"android_battery":86400}';
BEGIN
    ASSERT current_database()='chronicle_fresh';
    INSERT INTO public.studies(study_id,title) VALUES (study,'Alert study'),(other,'Other study');
    INSERT INTO public.candidates(candidate_id) VALUES (candidate);
    INSERT INTO public.study_participants(study_id,participant_id,candidate_id,participation_status)
        VALUES (study,'same',candidate,'ENROLLED'),(other,'same',candidate,'ENROLLED');
    FOREACH forbidden_status IN ARRAY ARRAY['ERASED','UNKNOWN'] LOOP
        BEGIN
            UPDATE public.study_participants SET participation_status=forbidden_status WHERE study_id=study;
            RAISE EXCEPTION 'Stored read-only status %', forbidden_status;
        EXCEPTION WHEN check_violation THEN
            GET STACKED DIAGNOSTICS rejected_by = CONSTRAINT_NAME;
            ASSERT rejected_by = 'study_participants_participation_status_check';
        END;
    END LOOP;
    INSERT INTO public.devices(study_id,participant_id,random_device_id,device_type,source_device,activated_at)
        VALUES (study,'same',phone,'Android','{}',now()) RETURNING device_id INTO device;
    INSERT INTO public.api_keys(key_id,study_id,key_hash,key_prefix,scope,created_by,expires_at,
                                participant_id,random_device_id,last_used_at)
        VALUES (credential,study,repeat('f',64),'test','WRITE','fixture',now()+interval '1 day','same',phone,now());
    INSERT INTO public.participant_collection_acknowledgment
        (id,study_id,participant_id,source_random_device_id,acknowledged_modules,acknowledged_at,
         settings_version,received_at,evidence_access_code_id,evidence_api_key_id,decision_seq,platform,build,receipt_provenance)
        VALUES (gen_random_uuid(),study,'same',phone::text,
                '["android_usage_events","android_device_lifecycle","android_sensor_accelerometer"]',
                now(),1,now()-interval '5 days',gen_random_uuid(),credential,1,'android','open',1);
    PERFORM set_config('app.is_admin','true',true);
    SET LOCAL ROLE chronicle_app;
    PERFORM public.chronicle_refresh_alerts(study,policy);
    ASSERT NOT EXISTS (SELECT FROM public.participant_alerts WHERE study_id=study);
    -- Whole requests the server refused. The backend records them for each device and route, the hourly
    -- refresh keeps them, and the same device's next accepted request on the route resolves them.
    -- Undo the fixture rows afterwards.
    BEGIN
        ASSERT public.chronicle_record_upload_refusal(study,'same','UPLOAD_REQUEST_REFUSED',
            '{"device":"00000000-0000-4000-8000-00000000000a","route":"android","code":"BODY_UNREADABLE","app_build":"android/107","error_id":"ERR-1"}');
        ASSERT public.chronicle_record_upload_refusal(study,'same','UPLOAD_REQUEST_REFUSED',
            '{"device":"00000000-0000-4000-8000-00000000000a","route":"android","code":"BODY_UNREADABLE","app_build":"android/108","error_id":"ERR-2"}');
        ASSERT public.chronicle_record_upload_refusal(study,'same','UPLOAD_REQUEST_REFUSED',
            '{"device":"00000000-0000-4000-8000-00000000000a","route":"android/battery","code":"BAD_REQUEST","error_id":"ERR-3"}');
        -- The participant's second device on the same route is its own entry.
        ASSERT public.chronicle_record_upload_refusal(study,'same','UPLOAD_REQUEST_REFUSED',
            '{"device":"00000000-0000-4000-8000-00000000000b","route":"android","code":"BODY_UNREADABLE","error_id":"ERR-4"}');
        ASSERT public.chronicle_record_upload_refusal(study,'same','SERVER_UPDATE_REQUIRED',
            '{"device":"00000000-0000-4000-8000-00000000000a","app_build":"android/108","min_server_release":"2027.1.4","server_release":"2026.12.19"}');
        ASSERT NOT public.chronicle_record_upload_refusal(study,'absent','SERVER_UPDATE_REQUIRED',
            '{"device":"00000000-0000-4000-8000-00000000000a","app_build":"android/108"}');
        ASSERT (SELECT jsonb_array_length(details)=3 AND details->0->>'route'='android'
                       AND details->0->>'device'='00000000-0000-4000-8000-00000000000a'
                       AND details->0->>'occurrence_count'='2' AND details->0->>'error_id'='ERR-2'
                       AND details->0->>'app_build'='android/108' AND details->0 ? 'first' AND details->0 ? 'last'
                       AND (details->0->>'first')::timestamptz <= (details->0->>'last')::timestamptz
                       AND details->1->>'route'='android/battery' AND details->1->>'occurrence_count'='1'
                       AND details->2->>'device'='00000000-0000-4000-8000-00000000000b'
                       AND details->2->>'occurrence_count'='1' AND details->2->>'error_id'='ERR-4'
                FROM public.participant_alerts
                WHERE study_id=study AND kind='UPLOAD_REQUEST_REFUSED' AND cleared_at IS NULL);
        ASSERT NOT EXISTS (SELECT FROM public.participant_alerts WHERE study_id=other
                           AND kind IN ('SERVER_UPDATE_REQUIRED','UPLOAD_REQUEST_REFUSED'));
        PERFORM public.chronicle_refresh_alerts(study,policy);
        ASSERT (SELECT count(*)=2 FROM public.participant_alerts WHERE study_id=study AND cleared_at IS NULL
                AND kind IN ('SERVER_UPDATE_REQUIRED','UPLOAD_REQUEST_REFUSED'));
        ASSERT NOT EXISTS (SELECT FROM public.chronicle_notifiable_alerts WHERE study_id=study);
        -- Another device's accepted upload resolves nothing of this one.
        ASSERT NOT public.chronicle_resolve_upload_refusal(study,'same','UPLOAD_REQUEST_REFUSED',
            '00000000-0000-4000-8000-00000000000c','android');
        ASSERT public.chronicle_resolve_upload_refusal(study,'same','UPLOAD_REQUEST_REFUSED',
            '00000000-0000-4000-8000-00000000000a','android');
        ASSERT NOT public.chronicle_resolve_upload_refusal(study,'same','UPLOAD_REQUEST_REFUSED',
            '00000000-0000-4000-8000-00000000000a','android');
        ASSERT (SELECT jsonb_array_length(details)=2 AND details->0->>'route'='android/battery'
                       AND details->1->>'device'='00000000-0000-4000-8000-00000000000b'
                FROM public.participant_alerts
                WHERE study_id=study AND kind='UPLOAD_REQUEST_REFUSED' AND cleared_at IS NULL);
        ASSERT public.chronicle_resolve_upload_refusal(study,'same','UPLOAD_REQUEST_REFUSED',
            '00000000-0000-4000-8000-00000000000a','android/battery');
        ASSERT public.chronicle_resolve_upload_refusal(study,'same','UPLOAD_REQUEST_REFUSED',
            '00000000-0000-4000-8000-00000000000b','android');
        ASSERT public.chronicle_resolve_upload_refusal(study,'same','SERVER_UPDATE_REQUIRED',
            '00000000-0000-4000-8000-00000000000a',NULL);
        ASSERT NOT EXISTS (SELECT FROM public.participant_alerts WHERE study_id=study AND cleared_at IS NULL);
        -- A later refusal opens a new alert beside the closed one.
        ASSERT public.chronicle_record_upload_refusal(study,'same','SERVER_UPDATE_REQUIRED',
            '{"device":"00000000-0000-4000-8000-00000000000a","app_build":"android/109","min_server_release":"2027.2.1","server_release":"2026.12.19"}');
        ASSERT (SELECT count(*)=2 AND count(*) FILTER (WHERE cleared_at IS NULL)=1 FROM public.participant_alerts
                WHERE study_id=study AND kind='SERVER_UPDATE_REQUIRED');
        FOREACH forbidden_status IN ARRAY ARRAY[
            '{"device":"00000000-0000-4000-8000-00000000000a","route":"android/battery","note":"x"}',
            '{"device":"00000000-0000-4000-8000-00000000000a","route":"android/battery","code":7}', '[]',
            '{"device":"00000000-0000-4000-8000-00000000000a","route":"android/battery","code":""}',
            '{"route":"android/battery","code":"BAD_REQUEST"}',
            '{"device":"participant phone","route":"android/battery"}'] LOOP
            BEGIN
                PERFORM public.chronicle_record_upload_refusal(study,'same','UPLOAD_REQUEST_REFUSED',forbidden_status::jsonb);
                RAISE EXCEPTION 'Stored a refusal with request-made fields %', forbidden_status;
            EXCEPTION WHEN invalid_parameter_value THEN NULL;
            END;
        END LOOP;
        BEGIN
            PERFORM public.chronicle_record_upload_refusal(study,'same','NO_DATA',
                '{"device":"00000000-0000-4000-8000-00000000000a","route":"android/battery"}');
            RAISE EXCEPTION 'Stored a refusal under another alert kind';
        EXCEPTION WHEN invalid_parameter_value THEN NULL;
        END;
        BEGIN
            PERFORM public.chronicle_record_upload_refusal(study,'same','SERVER_UPDATE_REQUIRED',
                '{"device":"00000000-0000-4000-8000-00000000000a","route":"android/battery"}');
            RAISE EXCEPTION 'Stored a route on a server-update refusal';
        EXCEPTION WHEN invalid_parameter_value THEN NULL;
        END;
        PERFORM set_config('app.is_admin','false',true);
        BEGIN
            PERFORM public.chronicle_record_upload_refusal(study,'same','SERVER_UPDATE_REQUIRED',
                '{"device":"00000000-0000-4000-8000-00000000000a","app_build":"android/1"}');
            RAISE EXCEPTION 'Recorded a refusal outside the system context';
        EXCEPTION WHEN insufficient_privilege THEN NULL;
        END;
        BEGIN
            PERFORM public.chronicle_resolve_upload_refusal(study,'same','SERVER_UPDATE_REQUIRED',
                '00000000-0000-4000-8000-00000000000a',NULL);
            RAISE EXCEPTION 'Resolved a refusal outside the system context';
        EXCEPTION WHEN insufficient_privilege THEN NULL;
        END;
        RAISE EXCEPTION USING ERRCODE = 'CHR01', MESSAGE = 'undo the refusal fixture';
    EXCEPTION WHEN SQLSTATE 'CHR01' THEN
        PERFORM set_config('app.is_admin','true',true);
    END;
    ASSERT NOT EXISTS (SELECT FROM public.participant_alerts WHERE study_id=study);
    RESET ROLE;
    UPDATE public.study_participants SET updated_at=now()-interval '2 days' WHERE study_id=other;
    PERFORM public.chronicle_refresh_alerts(other,policy);
    PERFORM public.chronicle_refresh_alerts(other,policy);
    ASSERT (SELECT count(*)=1 AND bool_and(kind='NOT_ENROLLED' AND source_id IS NULL)
            FROM public.participant_alerts WHERE study_id=other AND cleared_at IS NULL);
    UPDATE public.devices SET activated_at=now()-interval '5 days' WHERE device_id=device;
    PERFORM public.chronicle_refresh_alerts(study,policy || '{"android_usage_events":9223372036854775807,
        "android_device_lifecycle":9223372036854775807,"android_sensor_accelerometer":9223372036854775807}');
    ASSERT NOT EXISTS (SELECT FROM public.participant_alerts WHERE study_id=study);
    INSERT INTO public.streams(study_id,study_key,participant_id,device_id,source_id)
        SELECT study,study_key,'same',device,1 FROM public.studies WHERE study_id=study RETURNING stream_id INTO sid;
    INSERT INTO public.builds(platform,distribution,version,build_number)
        VALUES ('android','open','fixture','1') RETURNING build_id INTO build;
    INSERT INTO public.uploads(received_at,device_id,records_sent,records_stored,records_duplicate,
                               records_rejected,body_bytes,wire_bytes,family,outcome)
        VALUES (now()-interval '1 hour',device,1,1,0,0,100,90,23,1) RETURNING upload_id INTO receipt;
    event := ROW(timestamptz '1970-01-01 00:00:00.001999+00',receipt,'00000000-0001-7000-8000-000000000000',
                 sid,now()-interval '1 hour',-14400,-10800,0x10001,build,999,23,2,2,NULL,false,'android',NULL,'Example',
                 'America/Santiago','Unrecognized');
    -- android_usage_events holds App Usage rows alone (19 Dec 2026): Chronicle's snapshots and the screen, lock
    -- and power events have their own uploads and tables, so whatever is stored here counts as App Usage.
    FOREACH code IN ARRAY ARRAY[0x10001,0x10002,0x10003,0x10004,0x10010,0x10011,0x10020,0x10021,0x10030,
                                15,16,17,18,26,27,28,29] LOOP
        ASSERT public.chronicle_usage_source('other',code) = 'android_usage_events';
        ASSERT public.chronicle_usage_source('android',code) = 'android_usage_events';
    END LOOP;

    -- Low Memory alone is event-driven. Without App Usage there is no heartbeat.
    PERFORM public.chronicle_refresh_alerts(study,policy - 'android_usage_events' - 'android_battery');
    ASSERT NOT EXISTS (SELECT FROM public.participant_alerts WHERE study_id=study
                       AND source_id=3 AND kind='NO_DATA' AND cleared_at IS NULL);
    FOREACH code IN ARRAY ARRAY[0x10003,0x10010,0x10020] LOOP
        event.event_type := code;
        event.record_id := ('00000000-0001-7000-8000-' || lpad(to_hex(code),12,'0'))::uuid;
        INSERT INTO public.android_usage_events SELECT event.*;
    END LOOP;
    ASSERT (SELECT last_usage_at=now()-interval '1 hour' AND last_lifecycle_at IS NULL AND last_battery_at IS NULL
            AND last_device_settings_at IS NULL AND last_connectivity_at IS NULL
            FROM public.stream_status WHERE stream_id=sid);
    ASSERT (SELECT array_agg(source_id ORDER BY source_id)=ARRAY[1]::smallint[]
            FROM public.chronicle_source_activity WHERE device_id=device AND last_stored_at IS NOT NULL);
    PERFORM public.chronicle_refresh_alerts(study,policy);
    ASSERT EXISTS (SELECT FROM public.participant_alerts WHERE study_id=study
                   AND source_id=3 AND kind='NO_DATA' AND cleared_at IS NULL);
    DELETE FROM public.android_usage_events WHERE upload_id=receipt;

    -- A study with Device State enabled and Battery Telemetry off sees a screen event (a System Events row on
    -- the Device State stream) with no battery sample. App Usage must remain independently silent.
    INSERT INTO public.time_zones(name) VALUES ('America/Santiago') RETURNING zone_id INTO zone;
    INSERT INTO public.streams(study_id,study_key,participant_id,device_id,source_id)
        SELECT study,study_key,'same',device,3 FROM public.studies WHERE study_id=study RETURNING stream_id INTO lifecycle;
    INSERT INTO public.android_system_events(recorded_at,upload_id,record_id,stream_id,zone_id,offset_seconds,
        build_id,event_type,recorded_ns,zone_provenance,usage_identity_version,is_uncertain_reread,
        app_package_name,interaction_type)
        VALUES (stamp,receipt,(lpad(to_hex((extract(epoch FROM stamp)*1000)::bigint),12,'0')
                || '70008000000000000000')::uuid,lifecycle,zone,-14400,build,15,0,2,2,false,'android','Screen Interactive');
    INSERT INTO public.uploads(received_at,device_id,records_sent,records_stored,records_duplicate,
                               records_rejected,body_bytes,wire_bytes,family,outcome)
        VALUES (now(),device,1,0,1,0,100,90,28,1) RETURNING upload_id INTO receipt;
    SET LOCAL ROLE chronicle_app;
    PERFORM public.chronicle_refresh_alerts(study,policy - 'android_battery');
    PERFORM public.chronicle_refresh_alerts(study,policy - 'android_battery');
    ASSERT (SELECT array_agg(source_id ORDER BY source_id)=ARRAY[1,9]::smallint[]
            FROM public.participant_alerts WHERE study_id=study AND kind='NO_DATA' AND cleared_at IS NULL);
    ASSERT (SELECT last_data_at=now()-interval '1 hour' AND last_contact_at=now()
            FROM public.participant_activity WHERE study_id=study AND participant_id='same');
    ASSERT (SELECT last_data_at IS NULL AND last_contact_at IS NULL
            FROM public.participant_activity WHERE study_id=other AND participant_id='same');
    -- Other independent quality alerts may be open on the same source.
    SELECT alert_id INTO STRICT question FROM public.participant_alerts
        WHERE study_id=study AND source_id=1 AND kind='NO_DATA' AND cleared_at IS NULL;
    ASSERT uuid_extract_version(question)=7;
    PERFORM set_config('app.is_admin','false',true);
    PERFORM set_config('app.authorized_studies',other::text,true);
    ASSERT NOT EXISTS (SELECT FROM public.participant_alerts WHERE study_id=study);
    ASSERT NOT public.chronicle_acknowledge_alert(study,question,'wrong');
    ASSERT NOT public.chronicle_clear_alert(study,question);
    BEGIN
        PERFORM public.chronicle_refresh_alerts(study,policy);
        RAISE EXCEPTION 'Non-admin refreshed alerts';
    EXCEPTION WHEN insufficient_privilege THEN NULL; END;
    PERFORM set_config('app.authorized_studies',study::text,true);
    ASSERT NOT public.chronicle_clear_alert(other,question);
    ASSERT public.chronicle_acknowledge_alert(study,question,'reader');
    ASSERT NOT public.chronicle_acknowledge_alert(study,question,'reader2');
    ASSERT NOT EXISTS (SELECT FROM public.chronicle_notifiable_alerts WHERE alert_id=question);
    RESET ROLE;
    PERFORM set_config('app.is_admin','true',true);
    PERFORM public.chronicle_refresh_alerts(study,policy);
    ASSERT (SELECT acknowledged_by='reader' AND cleared_at IS NULL FROM public.participant_alerts WHERE alert_id=question);
    INSERT INTO public.uploads(received_at,device_id,records_sent,records_stored,records_duplicate,
                               records_rejected,body_bytes,wire_bytes,family,outcome)
        VALUES (now(),device,1,1,0,0,100,90,23,1) RETURNING upload_id INTO receipt;
    event.record_id := '00000000-0001-7000-8000-000000000001';
    -- A resumed activity updates only the App Usage timestamp.
    event.event_type := 1;
    event.upload_id := receipt;
    INSERT INTO public.android_usage_events SELECT event.*;
    PERFORM public.chronicle_refresh_alerts(study,policy);
    ASSERT (SELECT last_lifecycle_at IS NULL AND last_usage_at=now()
            AND last_battery_at IS NULL FROM public.stream_status WHERE stream_id=sid);
    ASSERT (SELECT cleared_at IS NOT NULL FROM public.participant_alerts WHERE alert_id=question);
    ASSERT (SELECT count(*)=1 FROM public.participant_alerts WHERE study_id=study AND cleared_at IS NULL);
    DELETE FROM public.android_usage_events WHERE upload_id=receipt;
    ASSERT (SELECT last_data_at=now()-interval '1 hour' FROM public.participant_activity WHERE study_id=study);
    PERFORM public.chronicle_refresh_alerts(study,policy);
    SELECT alert_id INTO STRICT question FROM public.participant_alerts
        WHERE study_id=study AND source_id=1 AND kind='NO_DATA' AND cleared_at IS NULL;
    ASSERT public.chronicle_clear_alert(study,question);
    -- An unavailable source must not raise a silence alert. A sequence gap
    -- invalidates prior acceptance until the phone explicitly confirms it again.
    INSERT INTO public.participant_collection_acknowledgment
        (id,study_id,participant_id,source_random_device_id,acknowledged_modules,unavailable_modules,acknowledged_at,
         settings_version,received_at,evidence_access_code_id,evidence_api_key_id,decision_seq,platform,build,receipt_provenance,collection_trigger)
        VALUES (gen_random_uuid(),study,'same',phone::text,'[]','["android_battery"]',now(),
                1,now()-interval '5 days',gen_random_uuid(),credential,3,'android','open',1,'SETTINGS_CHANGE');
    PERFORM public.chronicle_refresh_alerts(study,policy);
    ASSERT NOT EXISTS (SELECT FROM public.participant_alerts WHERE study_id=study AND cleared_at IS NULL);
    INSERT INTO public.participant_collection_acknowledgment
        (id,study_id,participant_id,source_random_device_id,acknowledged_modules,acknowledged_at,
         settings_version,received_at,evidence_access_code_id,evidence_api_key_id,decision_seq,platform,build,receipt_provenance,collection_trigger)
        VALUES (gen_random_uuid(),study,'same',phone::text,'["android_sensor_accelerometer"]',now(),
                1,now()-interval '5 days',gen_random_uuid(),credential,4,'android','open',1,'SETTINGS_CHANGE');
    PERFORM public.chronicle_refresh_alerts(study,policy);
    ASSERT (SELECT array_agg(source_id)=ARRAY[9]::smallint[] FROM public.participant_alerts
            WHERE study_id=study AND cleared_at IS NULL);
    -- A required gap closes collection even when the optional source was accepted afterward.
    PERFORM public.chronicle_refresh_alerts(study,policy || '{"required_android_usage_events":1}');
    ASSERT NOT EXISTS (SELECT FROM public.participant_alerts WHERE study_id=study AND cleared_at IS NULL);
    -- An intervening disable breaks even explicit older acceptance.
    PERFORM public.chronicle_refresh_alerts(study,policy || '{"settings_version":3,"epoch_android_sensor_accelerometer":3}');
    ASSERT NOT EXISTS (SELECT FROM public.participant_alerts WHERE study_id=study AND cleared_at IS NULL);
    PERFORM public.chronicle_refresh_alerts(study,policy || '{"expected_android_sensor_accelerometer":10}');
    ASSERT EXISTS (SELECT FROM public.participant_alerts WHERE study_id=study AND kind='LOW_VOLUME'
                   AND details->>'observed'='0' AND cleared_at IS NULL);
    PERFORM public.chronicle_refresh_alerts(study,policy || jsonb_build_object('expected_android_sensor_accelerometer',10,
        'policy_since_android_sensor_accelerometer',ceil(extract(epoch FROM now()))));
    ASSERT NOT EXISTS (SELECT FROM public.participant_alerts WHERE study_id=study AND kind='LOW_VOLUME' AND cleared_at IS NULL);
    SELECT study_key INTO STRICT study_number FROM public.studies WHERE study_id=study;
    PERFORM public.chronicle_sensor_partitions_prepare(study_number,now());
    INSERT INTO public.time_zones(name) VALUES ('Etc/UTC') RETURNING zone_id INTO zone;
    INSERT INTO public.streams(study_id,study_key,participant_id,device_id,source_id)
        VALUES (study,study_number,'same',device,9) RETURNING stream_id INTO sensor;
    INSERT INTO public.uploads(received_at,device_id,records_sent,records_stored,records_duplicate,
                               records_rejected,body_bytes,wire_bytes,family,outcome)
        VALUES (now(),device,3,3,0,0,100,90,1,1) RETURNING upload_id INTO receipt;
    INSERT INTO public.android_sensor_bursts
        SELECT now(),t,t+interval '1 second',receipt,sensor,seq,zone,0,build,study_number,100,1,1,flags,'x'::bytea
        FROM (VALUES (sample_at,1,1),(sample_at+interval '20 minutes',2,2),(now()+interval '15 minutes',3,0)) b(t,seq,flags);
    policy := policy || '{"expected_android_sensor_accelerometer":10,"cadence_android_sensor_accelerometer":300}';
    INSERT INTO public.upload_loss_counts(loss_count,counter_sequence,device_id,count_day,source_id,reason)
        VALUES (2,2,device,current_date-4,9,1),(4,4,device,current_date-4,9,2),(5,5,device,current_date,9,5);
    PERFORM public.chronicle_refresh_alerts(study,policy);
    ASSERT (SELECT array_agg(kind ORDER BY kind COLLATE "C")=ARRAY[
        'CLOCK_SKEW','CONSTANT_VALUES','GAP','LOW_VOLUME','NON_FINITE_VALUES','PHONE_LOSSES','REJECTED_RECORDS']
        FROM public.participant_alerts WHERE study_id=study AND cleared_at IS NULL);
    ASSERT (SELECT jsonb_array_length(details)=1 AND details#>>'{0,total}'='4'
            FROM public.participant_alerts WHERE study_id=study AND kind='PHONE_LOSSES');
    PERFORM public.chronicle_refresh_alerts(study,policy || '{"gap_factor":5,"volume_percent":20,"clock_skew_seconds":900}');
    ASSERT NOT EXISTS (SELECT FROM public.participant_alerts WHERE study_id=study
                       AND kind IN ('LOW_VOLUME','CLOCK_SKEW','GAP') AND cleared_at IS NULL);
    -- A history interval with no loss counter is uncovered, never a counted loss.
    INSERT INTO public.streams(study_id,study_key,participant_id,device_id,source_id)
        VALUES (study,study_number,'same',device,5) RETURNING stream_id INTO diagnostic;
    INSERT INTO public.uploads(received_at,device_id,records_sent,records_stored,records_duplicate,
                               records_rejected,body_bytes,wire_bytes,family,outcome)
        VALUES (now(),device,1,1,0,0,100,90,24,1) RETURNING upload_id INTO receipt;
    INSERT INTO public.upload_diagnostics (recorded_at,upload_id,record_id,stream_id,first_occurred_at,
        last_occurred_at,build_id,diagnostic_day,occurrence_count,recorded_ns,module_family,issue_code,
        first_occurred_ns,last_occurred_ns,http_status,capture_hold_reason,error_type) VALUES
        (now(),receipt,'00000000-0001-7000-8000-000000000000',diagnostic,
         '1970-01-01 00:00:00.001999+00',now(),build,current_date-5,1,0,1,30,0,0,NULL,NULL,NULL);
    PERFORM public.chronicle_refresh_alerts(study,policy);
    ASSERT EXISTS (SELECT FROM public.participant_alerts WHERE study_id=study AND source_id=1
                   AND kind='USAGE_HISTORY_EXPIRED' AND cleared_at IS NULL);
    ASSERT NOT EXISTS (SELECT FROM public.participant_alerts WHERE study_id=study AND source_id=1
                       AND kind='PHONE_LOSSES' AND cleared_at IS NULL);
    ASSERT NOT EXISTS (SELECT FROM public.stream_status WHERE stream_id=diagnostic);
    ASSERT EXISTS (SELECT FROM public.participant_alerts WHERE study_id=other AND cleared_at IS NULL);
    -- A required decline stops the whole device. Only a proven reset can lift it.
    INSERT INTO public.participant_collection_acknowledgment
        (id,study_id,participant_id,source_random_device_id,acknowledged_modules,declined_modules,acknowledged_at,
         settings_version,received_at,evidence_access_code_id,evidence_api_key_id,decision_seq,platform,build,
         receipt_provenance,collection_trigger)
        VALUES (gen_random_uuid(),study,'same',phone::text,'["android_usage_events"]','["android_battery"]',now(),
                1,now()-interval '5 days',gen_random_uuid(),credential,5,'android','open',1,'SETTINGS_CHANGE');
    PERFORM public.chronicle_refresh_alerts(study,policy || '{"required_android_battery":1}');
    ASSERT NOT EXISTS (SELECT FROM public.chronicle_notifiable_alerts WHERE study_id=study);
    PERFORM public.chronicle_refresh_alerts(study,policy || '{"required_android_battery":1,
        "settings_version":3,"epoch_android_battery":3}');
    ASSERT EXISTS (SELECT FROM public.chronicle_notifiable_alerts WHERE study_id=study);
    -- No grace clock before a participant accepts. A device's clock and
    -- install date do not establish the acceptance's receipt time.
    INSERT INTO public.participant_collection_acknowledgment
        (id,study_id,participant_id,source_random_device_id,acknowledged_modules,acknowledged_at,
         settings_version,received_at,evidence_access_code_id,evidence_api_key_id,decision_seq,platform,build,
         receipt_provenance,collection_trigger)
        VALUES (gen_random_uuid(),study,'same',phone::text,'["android_battery"]',now()-interval '5 days',
                1,now(),gen_random_uuid(),credential,6,'android','open',1,'SETTINGS_CHANGE'),
               (gen_random_uuid(),study,'same',phone::text,'["android_usage_events"]',now()-interval '5 days',
                NULL,now()-interval '5 days',gen_random_uuid(),credential,7,'android','open',1,'SETTINGS_CHANGE');
    PERFORM public.chronicle_refresh_alerts(study,policy);
    ASSERT NOT EXISTS (SELECT FROM public.chronicle_notifiable_alerts WHERE study_id=study);
    -- A completed pause cannot count towards silence or scheduled coverage.
    INSERT INTO public.participant_collection_acknowledgment
        (id,study_id,participant_id,source_random_device_id,acknowledged_modules,acknowledged_at,
         settings_version,received_at,evidence_access_code_id,evidence_api_key_id,decision_seq,platform,build,
         receipt_provenance,collection_trigger)
        VALUES (gen_random_uuid(),study,'same',phone::text,'["android_usage_events"]',now()-interval '5 days',
                1,now()-interval '5 days',gen_random_uuid(),credential,8,'android','open',1,'SETTINGS_CHANGE');
    PERFORM public.chronicle_refresh_alerts(study,policy);
    ASSERT EXISTS (SELECT FROM public.chronicle_notifiable_alerts WHERE study_id=study);
    UPDATE public.study_participants SET closed_capture_windows=tstzmultirange(
        tstzrange(now()-interval '5 days',now()-interval '1 hour')) WHERE study_id=study;
    PERFORM public.chronicle_refresh_alerts(study,policy);
    ASSERT NOT EXISTS (SELECT FROM public.chronicle_notifiable_alerts WHERE study_id=study);
    ASSERT NOT EXISTS (SELECT FROM public.participant_alerts WHERE study_id=study AND kind IN ('GAP','LOW_VOLUME')
                       AND cleared_at IS NULL);
    PERFORM public.chronicle_refresh_alerts(study,policy || '{"android_usage_events":1800}');
    ASSERT EXISTS (SELECT FROM public.chronicle_notifiable_alerts WHERE study_id=study);
    INSERT INTO public.participant_purge_cutoffs(study_id,participant_block_token,cutoff_at)
        VALUES (study,public.chronicle_participant_block_token(study,'same'),now()-interval '5 minutes');
    PERFORM public.chronicle_refresh_alerts(study,policy || '{"android_usage_events":1800}');
    ASSERT NOT EXISTS (SELECT FROM public.chronicle_notifiable_alerts WHERE study_id=study);
    UPDATE public.study_participants SET participation_status='NOT_ENROLLED' WHERE study_id=study;
    ASSERT NOT EXISTS (SELECT FROM public.participant_alerts WHERE study_id=study AND cleared_at IS NULL);
END $$;
ROLLBACK TO alerts;
RELEASE SAVEPOINT alerts;
SELECT 'PG19 participant alerts passed' AS result;
