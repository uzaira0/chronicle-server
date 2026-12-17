-- Synthetic evidence for seed-v17.sql. Keep only the original mapping for combined checks.
SET LOCAL plpgsql.check_asserts = on;
DO $$
DECLARE
    study constant uuid := '00000000-0000-4000-8000-000000000001';
    phone constant uuid := '00000000-0000-4000-8000-000000000002';
    token text := public.chronicle_participant_block_token(study,'fixture');
    erased constant uuid := 'aaaaaaaa-0000-4000-8000-000000000099';
    seed chronicle_v17.upload_diagnostics;
    proof public.v17_diagnostic_evidence;
    device integer;
    assigned uuid;
    moved uuid;
BEGIN
    ASSERT NOT EXISTS (
        SELECT FROM pg_roles r WHERE r.rolname IN ('chronicle','chronicle_admin','chronicle_app','chronicle_maintenance')
        AND (has_function_privilege(r.oid,'public.chronicle_migrate_diagnostic(bigint)','EXECUTE')
          OR has_table_privilege(r.oid,'public.v17_diagnostic_evidence','SELECT,INSERT,UPDATE,DELETE')
          OR has_table_privilege(r.oid,'public.v17_diagnostic_identity','SELECT,INSERT,UPDATE,DELETE')
          OR has_table_privilege(r.oid,'public.v17_diagnostic_export','SELECT')
          OR has_table_privilege(r.oid,'chronicle_v17.mapped_diagnostics','SELECT'))
    );
    SELECT * INTO STRICT seed FROM chronicle_v17.upload_diagnostics WHERE study_id = study
        AND participant_id = 'fixture' AND random_device_id = phone AND event_id = 'legacy diagnostic / 1';
    proof.legacy_row_id := seed.legacy_row_id;
    proof.source_sha256 := sha256(record_send(seed));
    proof.recorded_at := seed.first_occurred_at + interval '2 seconds';
    INSERT INTO public.streams (study_id,study_key,participant_id,device_id,source_id)
        SELECT study_id,study_key,participant_id,device_id,5 FROM public.devices JOIN public.studies USING (study_id)
        WHERE study_id = study AND participant_id = 'fixture' AND random_device_id = phone
        RETURNING stream_id,device_id INTO STRICT proof.stream_id,device;
    INSERT INTO public.builds AS b VALUES (DEFAULT,'android','direct','diagnostic-fixture','102')
        RETURNING build_id,sha256(record_send(b)) INTO proof.build_id,proof.build_sha256;
    INSERT INTO public.uploads AS u (received_at,device_id,records_sent,records_stored,records_duplicate,
        records_rejected,body_bytes,wire_bytes,family,outcome)
        VALUES (seed.uploaded_at,device,1,1,0,0,300,200,24,1)
        RETURNING upload_id,sha256(record_send(u)) INTO proof.upload_id,proof.receipt_sha256;
    BEGIN
        PERFORM public.chronicle_migrate_diagnostic(seed.legacy_row_id);
        RAISE EXCEPTION 'Missing diagnostic evidence accepted';
    EXCEPTION WHEN no_data_found THEN NULL; END;
    INSERT INTO public.v17_diagnostic_evidence SELECT proof.*;
    BEGIN
        UPDATE public.uploads SET body_bytes = 301 WHERE upload_id = proof.upload_id;
        PERFORM public.chronicle_migrate_diagnostic(seed.legacy_row_id);
        RAISE EXCEPTION 'Changed diagnostic receipt accepted';
    EXCEPTION WHEN no_data_found THEN NULL; END;
    BEGIN
        UPDATE chronicle_v17.upload_diagnostics SET event_id = upper(erased::text)
            WHERE legacy_row_id = seed.legacy_row_id;
        UPDATE public.v17_diagnostic_evidence p SET source_sha256 = sha256(record_send(v))
            FROM chronicle_v17.upload_diagnostics v WHERE p.legacy_row_id = v.legacy_row_id
              AND v.legacy_row_id = seed.legacy_row_id;
        INSERT INTO public.upload_diagnostic_erasures VALUES (study,token,erased);
        PERFORM public.chronicle_migrate_diagnostic(seed.legacy_row_id);
        RAISE EXCEPTION 'Erased UUID accepted';
    EXCEPTION WHEN no_data_found THEN NULL; END;
    BEGIN
        INSERT INTO public.participant_purge_cutoffs (study_id,participant_block_token,cutoff_at)
            VALUES (study,token,seed.first_occurred_at + interval '1 microsecond')
            ON CONFLICT (study_id,participant_block_token) DO UPDATE SET cutoff_at = excluded.cutoff_at;
        PERFORM public.chronicle_migrate_diagnostic(seed.legacy_row_id);
        RAISE EXCEPTION 'Diagnostic first occurrence bypassed purge cutoff';
    EXCEPTION WHEN check_violation THEN ASSERT SQLERRM = 'V17 diagnostic predates participant purge'; END;
    assigned := public.chronicle_migrate_diagnostic(seed.legacy_row_id);
    ASSERT public.chronicle_migrate_diagnostic(seed.legacy_row_id) = assigned;
    ASSERT EXISTS (SELECT FROM public.v17_diagnostic_export x WHERE record_send(x) = record_send(seed));
    BEGIN
        UPDATE public.uploads SET body_bytes = 302 WHERE upload_id = proof.upload_id;
        UPDATE public.v17_diagnostic_evidence p SET receipt_sha256 = sha256(record_send(u))
        FROM public.uploads u WHERE p.upload_id = u.upload_id AND u.upload_id = proof.upload_id;
        ASSERT NOT EXISTS (SELECT FROM chronicle_v17.mapped_diagnostics WHERE legacy_row_id = seed.legacy_row_id);
        PERFORM public.chronicle_migrate_diagnostic(seed.legacy_row_id);
        RAISE EXCEPTION 'Replaced diagnostic receipt accepted';
    EXCEPTION WHEN no_data_found THEN NULL; END;
    BEGIN
        UPDATE public.upload_diagnostics SET error_type = 'Corrupted' WHERE stream_id = proof.stream_id AND record_id = assigned;
        ASSERT NOT EXISTS (SELECT FROM chronicle_v17.mapped_diagnostics WHERE legacy_row_id = seed.legacy_row_id);
        PERFORM public.chronicle_migrate_diagnostic(seed.legacy_row_id);
        RAISE EXCEPTION 'Corrupt diagnostic target accepted';
    EXCEPTION WHEN no_data_found THEN NULL; END;
    BEGIN
        UPDATE chronicle_v17.upload_diagnostics SET first_occurred_at = first_occurred_at - interval '1 minute',
            last_occurred_at = last_occurred_at + interval '1 minute', occurrence_count = 65540,
            http_status = 503, error_type = 'Nested$Error' WHERE legacy_row_id = seed.legacy_row_id;
        UPDATE public.v17_diagnostic_evidence p SET source_sha256 = sha256(record_send(v))
            FROM chronicle_v17.upload_diagnostics v WHERE p.legacy_row_id = v.legacy_row_id
              AND v.legacy_row_id = seed.legacy_row_id;
        moved := public.chronicle_migrate_diagnostic(seed.legacy_row_id);
        ASSERT moved <> assigned AND public.chronicle_migrate_diagnostic(seed.legacy_row_id) = moved;
        ASSERT EXISTS (SELECT FROM chronicle_v17.mapped_diagnostics WHERE legacy_row_id = seed.legacy_row_id);
        ASSERT (SELECT count(*) = 1 FROM public.upload_diagnostics WHERE stream_id = proof.stream_id);
        -- A narrower report cannot undo the observed bounds or decrease the count.
        UPDATE chronicle_v17.upload_diagnostics SET first_occurred_at = seed.first_occurred_at,
            last_occurred_at = seed.last_occurred_at, occurrence_count = 1, http_status = NULL, error_type = NULL
            WHERE legacy_row_id = seed.legacy_row_id;
        UPDATE public.v17_diagnostic_evidence p SET source_sha256 = sha256(record_send(v))
            FROM chronicle_v17.upload_diagnostics v WHERE p.legacy_row_id = v.legacy_row_id
              AND v.legacy_row_id = seed.legacy_row_id;
        ASSERT public.chronicle_migrate_diagnostic(seed.legacy_row_id) = moved;
        ASSERT EXISTS (SELECT FROM public.v17_diagnostic_export WHERE legacy_row_id = seed.legacy_row_id
            AND occurrence_count = 65540 AND first_occurred_at = seed.first_occurred_at - interval '1 minute'
            AND last_occurred_at = seed.last_occurred_at + interval '1 minute' AND http_status IS NULL AND error_type IS NULL);
        ASSERT NOT EXISTS (SELECT FROM chronicle_v17.mapped_diagnostics WHERE legacy_row_id = seed.legacy_row_id);
        RAISE SQLSTATE 'Z0017';
    EXCEPTION WHEN SQLSTATE 'Z0017' THEN NULL; END;
    BEGIN
        DELETE FROM chronicle_v17.upload_diagnostics WHERE legacy_row_id = seed.legacy_row_id;
        ASSERT NOT EXISTS (SELECT FROM public.upload_diagnostics WHERE stream_id = proof.stream_id AND record_id = assigned);
        ASSERT NOT EXISTS (SELECT FROM public.v17_diagnostic_evidence WHERE legacy_row_id = seed.legacy_row_id);
        RAISE SQLSTATE 'Z0017';
    EXCEPTION WHEN SQLSTATE 'Z0017' THEN NULL; END;
    BEGIN
        DELETE FROM public.upload_diagnostics WHERE stream_id = proof.stream_id AND record_id = assigned;
        ASSERT EXISTS (SELECT FROM chronicle_v17.diagnostic_text_erasures WHERE study_id = study
            AND participant_block_token = token AND event_sha256 = sha256(convert_to(seed.event_id,'UTF8')));
        ASSERT NOT EXISTS (SELECT FROM public.v17_diagnostic_identity WHERE legacy_row_id = seed.legacy_row_id);
        INSERT INTO public.v17_diagnostic_evidence SELECT proof.*;
        PERFORM public.chronicle_migrate_diagnostic(seed.legacy_row_id);
        RAISE EXCEPTION 'Erased text diagnostic replayed';
    EXCEPTION WHEN no_data_found THEN NULL; END;
    ASSERT EXISTS (SELECT FROM chronicle_v17.mapped_diagnostics WHERE legacy_row_id = seed.legacy_row_id);
END
$$;
SELECT 'Diagnostic identity, merge, export and erasure passed' AS result;
