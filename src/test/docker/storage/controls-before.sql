-- Run under psql -1 on the disposable encrypted restore, before staging V17.
SET LOCAL row_security = off;
DO $$
BEGIN
    IF current_database() <> 'chronicle_migration_test' OR to_regnamespace('chronicle_v17') IS NOT NULL THEN
        RAISE EXCEPTION 'Expected the disposable V17 restore before staging';
    END IF;
    IF NOT EXISTS (SELECT FROM public.participant_stats
                   WHERE study_id = '00000000-0000-4000-8000-000000000001' AND participant_id = 'fixture'
                     AND android_last_ping = '2026-01-01 04:00+00' AND ios_last_ping = '2026-01-01 03:00+00')
       OR NOT EXISTS (SELECT FROM public.time_use_diary_summarized
                      WHERE submission_id = '00000000-0000-4000-8000-000000000031'
                        AND summary_data = '[{"variable":"primary_media_mins","value":45},
                                             {"variable":"familyId","value":"007"}]'::jsonb) THEN
        RAISE EXCEPTION 'Restored participant pings or diary summary missing';
    END IF;
END $$;

CREATE TEMP TABLE control_columns (
    current_table text, current_column text, current_type text, proposed_table text,
    proposed_column text, proposed_type text, action text, expected_finding text
) ON COMMIT DROP;
\copy control_columns FROM '/preflight/proposed-columns.tsv' WITH (FORMAT csv, HEADER MATCH, DELIMITER E'\t')
DELETE FROM control_columns WHERE expected_finding NOT IN ('control fixture', 'outside fixture');

CREATE SCHEMA control_check;
REVOKE ALL ON SCHEMA control_check FROM PUBLIC;
-- Hash the binary row in target column order. Cast the eight audit fields as the
-- transition does (not jsonb, which would discard whitespace and duplicate keys).
CREATE TABLE control_check.baseline USING tde_heap AS
SELECT c.oid AS original_oid, c.relowner, c.relrowsecurity, c.relforcerowsecurity, m.proposed_table,
       string_agg(CASE WHEN current_column IS NOT NULL
                       THEN format('%I::%s', current_column, proposed_type::regtype)
                       WHEN proposed_column = 'receipt_provenance' THEN '1::smallint'
                       ELSE format('NULL::%s', proposed_type::regtype) END,
                  ', ' ORDER BY proposed_column) FILTER (WHERE proposed_column NOT IN ('study_key','device_id')) AS old_fields,
       string_agg(quote_ident(proposed_column), ', ' ORDER BY proposed_column)
           FILTER (WHERE proposed_column NOT IN ('study_key','device_id')) AS new_fields,
       array_agg(proposed_column ORDER BY proposed_column) AS names,
       array_agg(proposed_type::regtype ORDER BY proposed_column) AS types,
       NULL::bytea[] AS row_hashes
FROM control_columns m
JOIN pg_class c ON c.relnamespace = 'public'::regnamespace AND c.relkind = 'r'
    AND c.relname = (SELECT min(current_table) FROM control_columns t WHERE t.proposed_table = m.proposed_table)
GROUP BY c.oid, c.relowner, c.relrowsecurity, c.relforcerowsecurity, m.proposed_table;

DO $$
DECLARE
    src record;
BEGIN
    IF (SELECT count(*) FROM control_check.baseline) <> 49
       OR (SELECT sum(cardinality(names)) FROM control_check.baseline) <> 447
       OR (SELECT count(*) FROM control_columns WHERE current_column IS NOT NULL) <> 434
       OR EXISTS (
           SELECT FROM control_columns m WHERE current_column IS NOT NULL AND NOT EXISTS (
               SELECT FROM pg_attribute WHERE attrelid = format('public.%I', m.current_table)::regclass
                 AND attname = m.current_column AND NOT attisdropped AND atttypid = m.current_type::regtype
           )
       ) THEN
        RAISE EXCEPTION 'V17 control inventory drift';
    END IF;
    FOR src IN TABLE control_check.baseline LOOP
        EXECUTE format('UPDATE control_check.baseline SET row_hashes =
            ARRAY(SELECT sha256(record_send(ROW(%s))) FROM %s ORDER BY 1) WHERE original_oid = $1',
            src.old_fields, src.original_oid::regclass) USING src.original_oid;
    END LOOP;
END $$;

-- No leased erasure or mutation. The verifier rejects retained tables before
-- checking a lease. A regular study table must instead reach the lease check.
CREATE FUNCTION control_check.verify_exclusions() RETURNS void
LANGUAGE plpgsql SET app.is_admin = 'true' SET app.is_deletion_worker = 'true' AS $$
DECLARE
    retained text;
    study constant uuid := '00000000-0000-4000-8000-000000000001';
    exclusions text := split_part(split_part(
        pg_get_functiondef('public.chronicle_discover_study_erasure_tables(uuid)'::regprocedure),
        'columns.table_name NOT IN (', 2), ')', 1);
BEGIN
    FOREACH retained IN ARRAY ARRAY['audit','audit_buffer','study_settings_audit',
                                    'participant_collection_acknowledgment','study_lifecycle_events'] LOOP
        IF strpos(exclusions, quote_literal(retained)) = 0 OR to_regclass('public.' || retained) IS NULL THEN
            RAISE EXCEPTION 'Missing discovery exclusion or retained table %', retained;
        END IF;
        BEGIN
            PERFORM public.chronicle_count_study_rows_for_erasure(retained, study);
            RAISE EXCEPTION 'Verifier accepted retained table %', retained;
        EXCEPTION WHEN insufficient_privilege THEN
            IF SQLERRM <> 'Untrusted or retained study table' THEN RAISE; END IF;
        END;
    END LOOP;
    BEGIN
        PERFORM public.chronicle_count_study_rows_for_erasure('participant_stats', study);
        RAISE EXCEPTION 'Unexpected leased study operation';
    EXCEPTION WHEN SQLSTATE '55000' THEN
        IF SQLERRM <> 'Study verification has no active leased operation' THEN RAISE; END IF;
    END;
END $$;
SELECT control_check.verify_exclusions();
