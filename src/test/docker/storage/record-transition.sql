-- Run under psql -1 after record-seed.sql. Keep the 18 successful mappings.
SET LOCAL plpgsql.check_asserts = on;
CREATE FUNCTION pg_temp.expect_record_refusal(src text, rid bigint, scenario text) RETURNS void
LANGUAGE plpgsql AS $$
BEGIN
    ASSERT NOT EXISTS (SELECT FROM chronicle_v17.mapped_records
                       WHERE source = src AND legacy_row_id = rid), scenario || ' counted as mapped';
    BEGIN
        PERFORM public.chronicle_migrate_record(src, rid);
        RAISE EXCEPTION 'Migration accepted % for %', scenario, src;
    EXCEPTION WHEN no_data_found OR check_violation THEN NULL;
    END;
END $$;

DO $$
DECLARE
    study constant uuid := '00000000-0000-4000-8000-000000000001';
    battery constant text := 'battery_telemetry';
    bid bigint;
    missing bigint;
    refused integer := 0;
    f record;
    assigned uuid;
    matches boolean;
    saved public.v17_record_evidence;
BEGIN
    IF current_database() <> 'chronicle_migration_test' THEN
        RAISE EXCEPTION 'Expected the disposable V17 restore';
    END IF;
    ASSERT public.pg_tde_is_encrypted('public.v17_record_evidence'::regclass);
    ASSERT NOT EXISTS (
        SELECT FROM pg_roles r WHERE rolname IN ('chronicle','chronicle_app','chronicle_admin','chronicle_maintenance')
          AND (has_function_privilege(r.oid, 'public.chronicle_migrate_record(text,bigint)', 'EXECUTE')
            OR has_table_privilege(r.oid, 'public.v17_record_evidence', 'SELECT,INSERT,UPDATE,DELETE')
            OR has_table_privilege(r.oid, 'public.v17_record_identity', 'SELECT,INSERT,UPDATE,DELETE')
            OR has_table_privilege(r.oid, 'chronicle_v17.mapped_records', 'SELECT'))
    );
    SELECT legacy_row_id INTO STRICT bid FROM public.v17_record_evidence WHERE source = battery;
    FOR missing IN SELECT legacy_row_id FROM chronicle_v17.battery_telemetry WHERE legacy_row_id <> bid LOOP
        PERFORM pg_temp.expect_record_refusal(battery, missing, 'missing battery evidence');
        refused := refused + 1;
    END LOOP;
    ASSERT refused = 2;
    BEGIN
        UPDATE public.v17_record_evidence SET clocks = '{}' WHERE source = battery;
        PERFORM pg_temp.expect_record_refusal(battery, bid, 'missing capture clock');
        RAISE SQLSTATE 'Z0017';
    EXCEPTION WHEN SQLSTATE 'Z0017' THEN NULL; END;
    BEGIN
        UPDATE chronicle_v17.battery_telemetry SET timezone = 'unavailable' WHERE legacy_row_id = bid;
        UPDATE public.v17_record_evidence p SET source_sha256 = sha256(record_send(v))
        FROM chronicle_v17.battery_telemetry v WHERE p.source = battery AND v.legacy_row_id = bid;
        PERFORM pg_temp.expect_record_refusal(battery, bid, 'unavailable zone');
        RAISE SQLSTATE 'Z0017';
    EXCEPTION WHEN SQLSTATE 'Z0017' THEN NULL; END;

    -- Refresh the digest so an unknown code cannot fail solely because of stale evidence.
    BEGIN
        UPDATE chronicle_v17.battery_telemetry SET charging_state = 'UNLISTED' WHERE legacy_row_id = bid;
        UPDATE public.v17_record_evidence p SET source_sha256 = sha256(record_send(v))
        FROM chronicle_v17.battery_telemetry v
        WHERE p.source = battery AND p.legacy_row_id = bid AND v.legacy_row_id = bid;
        PERFORM pg_temp.expect_record_refusal(battery, bid, 'unknown charging state');
        RAISE SQLSTATE 'Z0017';
    EXCEPTION WHEN SQLSTATE 'Z0017' THEN NULL; END;
    ASSERT NOT EXISTS (SELECT FROM chronicle_v17.mapped_records);

    FOR f IN SELECT source, destination, legacy_row_id, stream_id
             FROM chronicle_v17.record_families JOIN public.v17_record_evidence USING (source)
             ORDER BY source LOOP
        assigned := public.chronicle_migrate_record(f.source, f.legacy_row_id);
        ASSERT assigned IS NOT NULL AND public.chronicle_migrate_record(f.source, f.legacy_row_id) = assigned,
               'Replay identity changed for ' || f.source;
        ASSERT EXISTS (SELECT FROM chronicle_v17.mapped_records
                       WHERE source = f.source AND legacy_row_id = f.legacy_row_id), f.source;
        EXECUTE format('SELECT count(*) = 1 AND bool_and(t.record_id = $2 AND p.record_id = $2
                           AND p.target_sha256 = sha256(record_send(t)) AND p.original_id IS NOT NULL)
                        FROM public.%I t JOIN public.v17_record_identity p USING (stream_id)
                        WHERE t.stream_id = $1', f.destination)
            INTO matches USING f.stream_id, assigned;
        ASSERT matches, 'Duplicate or unbound target for ' || f.source;
        EXECUTE format('SELECT count(*) = 1 AND bool_and(record_send(x) = record_send(v))
                        FROM chronicle_v17.%I x LEFT JOIN chronicle_v17.%I v USING (legacy_row_id)
                        WHERE x.legacy_row_id = $1', 'export_' || f.source, f.source)
            INTO matches USING f.legacy_row_id;
        ASSERT matches, 'V17 export changed for ' || f.source;
    END LOOP;
    ASSERT (SELECT count(*) = 18 AND count(DISTINCT source) = 18 FROM chronicle_v17.mapped_records);
    ASSERT (SELECT count(*) = 1 FROM chronicle_v17.export_battery_telemetry);
    ASSERT NOT EXISTS (SELECT FROM pg_roles
        WHERE rolname IN ('chronicle', 'chronicle_admin', 'chronicle_app', 'chronicle_maintenance')
          AND has_table_privilege(oid, 'chronicle_v17.reconciled_battery_telemetry', 'SELECT'));
    ASSERT (SELECT count(*) = 3 AND bool_and(record_send(x) IS NOT DISTINCT FROM record_send(v))
            FROM chronicle_v17.reconciled_battery_telemetry x
            FULL JOIN chronicle_v17.battery_telemetry v USING (legacy_row_id));
    ASSERT (SELECT offset_seconds = 20700 AND recorded_ns = 321 FROM public.android_battery_readings);
    SELECT record_id INTO STRICT assigned FROM public.v17_record_identity WHERE source = battery;
    DELETE FROM public.v17_record_evidence WHERE source = battery RETURNING * INTO STRICT saved;
    ASSERT (SELECT count(*) = 2 FROM chronicle_v17.reconciled_battery_telemetry);
    INSERT INTO public.v17_record_evidence SELECT saved.*;
    ASSERT public.chronicle_migrate_record(battery, bid) = assigned;
    ASSERT (SELECT count(*) = 1 FROM public.android_battery_readings);

    -- Each marker exception restores just that mutation after checking the view and replay.
    BEGIN
        UPDATE public.uploads SET body_bytes = body_bytes + 1
        WHERE upload_id = (SELECT upload_id FROM public.v17_record_evidence WHERE source = battery);
        PERFORM pg_temp.expect_record_refusal(battery, bid, 'changed upload receipt');
        RAISE SQLSTATE 'Z0017';
    EXCEPTION WHEN SQLSTATE 'Z0017' THEN NULL; END;
    BEGIN
        UPDATE public.android_battery_readings SET battery_level = battery_level + 1
        WHERE stream_id = (SELECT stream_id FROM public.v17_record_evidence WHERE source = battery);
        PERFORM pg_temp.expect_record_refusal(battery, bid, 'changed target');
        ASSERT (SELECT count(*) = 2 FROM chronicle_v17.reconciled_battery_telemetry);
        DELETE FROM public.v17_record_identity WHERE source = battery AND legacy_row_id = bid;
        DELETE FROM public.v17_record_evidence WHERE source = battery AND legacy_row_id = bid;
        ASSERT NOT EXISTS (SELECT FROM chronicle_v17.reconciled_battery_telemetry WHERE legacy_row_id = bid),
               'Losing both bindings hid a changed Android target';
        RAISE SQLSTATE 'Z0017';
    EXCEPTION WHEN SQLSTATE 'Z0017' THEN NULL; END;
    BEGIN
        UPDATE chronicle_v17.battery_telemetry SET level_percent = level_percent + 1 WHERE legacy_row_id = bid;
        PERFORM pg_temp.expect_record_refusal(battery, bid, 'archive drift');
        RAISE SQLSTATE 'Z0017';
    EXCEPTION WHEN SQLSTATE 'Z0017' THEN NULL; END;
    BEGIN
        UPDATE public.study_participants SET processing_blocked_at = now(), processing_block_reason = 'fixture',
            processing_blocked_by = 'fixture' WHERE study_id = study AND participant_id = 'fixture';
        ASSERT FOUND;
        FOR missing IN SELECT legacy_row_id FROM chronicle_v17.battery_telemetry LOOP
            BEGIN
                PERFORM FROM chronicle_v17.reconciled_battery_telemetry WHERE legacy_row_id = missing;
                RAISE EXCEPTION 'Battery comparison accepted a blocked participant for row %', missing;
            EXCEPTION WHEN check_violation THEN ASSERT SQLERRM = 'V17 collection unavailable'; END;
        END LOOP;
        RAISE SQLSTATE 'Z0017';
    EXCEPTION WHEN SQLSTATE 'Z0017' THEN NULL; END;
    BEGIN
        INSERT INTO public.participant_purge_cutoffs (study_id, participant_block_token, cutoff_at)
        SELECT study, public.chronicle_participant_block_token(study, 'fixture'), sample_timestamp + interval '1 microsecond'
        FROM chronicle_v17.battery_telemetry WHERE legacy_row_id = bid
        ON CONFLICT (study_id, participant_block_token) DO UPDATE SET cutoff_at = excluded.cutoff_at;
        PERFORM pg_temp.expect_record_refusal(battery, bid, 'advanced purge cutoff');
        ASSERT NOT EXISTS (SELECT FROM chronicle_v17.reconciled_battery_telemetry);
        RAISE SQLSTATE 'Z0017';
    EXCEPTION WHEN SQLSTATE 'Z0017' THEN NULL; END;
    ASSERT (SELECT count(*) = 18 FROM chronicle_v17.mapped_records);
END $$;
