-- chronicle:destructive-approved Drops the single-column study and device indexes on sensor rows; the study count and whole-study export used the study index before V16, and the (study_id, participant_id, sample_timestamp) index can serve every study-scoped sensor read, export and erasure instead (plans and times in db/migration/README.md). On 1,000,000 encrypted rows they held 13.1 MB, and inserting with them wrote 38% more WAL (630.5 MB against 455.4 MB).
-- Use the migration session's timeout policy while the updater fences application writers.
SET LOCAL lock_timeout = 0;
SET LOCAL statement_timeout = 0;

-- The framework bootstrap creates the (study_id, participant_id, sample_timestamp) index before Flyway runs
-- (FlywayMigrationCommand registers ChroniclePostgresTables with initializeIndices). Stop here, with both old
-- indexes kept, on a database where it is missing, partial, built on expressions, not a btree, not yet valid, has
-- fewer than three key columns (INCLUDE columns are not search keys), or is one of the two indexes dropped below.
DO $$
BEGIN
    IF NOT EXISTS (
        SELECT 1
        FROM pg_index i
        JOIN pg_class ic ON ic.oid = i.indexrelid
        JOIN pg_am am ON am.oid = ic.relam
        WHERE i.indrelid = 'public.android_sensor_data'::regclass
          AND am.amname = 'btree'
          AND i.indisvalid AND i.indisready AND i.indislive
          AND i.indpred IS NULL AND i.indexprs IS NULL
          AND i.indnkeyatts >= 3
          AND ic.relname NOT IN ('android_sensor_data_study_id_idx', 'android_sensor_data_random_device_id_idx')
          AND (SELECT array_agg(a.attname::text ORDER BY k.ord)
               FROM unnest(i.indkey::smallint[]) WITH ORDINALITY AS k(attnum, ord)
               JOIN pg_attribute a ON a.attrelid = i.indrelid AND a.attnum = k.attnum
               WHERE k.ord <= 3) = ARRAY['study_id', 'participant_id', 'sample_timestamp']
    ) THEN
        RAISE EXCEPTION 'android_sensor_data has no valid (study_id, participant_id, sample_timestamp) index'
            USING HINT = 'Inspect android_sensor_data_study_id_participant_id_sample_timestamp_id (\d android_sensor_data). '
                || 'If it is invalid or has other columns, DROP INDEX CONCURRENTLY it and rerun the migration command, '
                || 'whose bootstrap creates it before Flyway runs; if it is missing, only rerun. Keep '
                || 'android_sensor_data_study_id_idx and android_sensor_data_random_device_id_idx: V16 drops them '
                || '(db/migration/README.md, Android sensor indexes).';
    END IF;
END
$$;

-- Both drops commit together or not at all; dropping an index rewrites no rows.
-- squawk-ignore require-concurrent-index-deletion
DROP INDEX public.android_sensor_data_study_id_idx;
-- squawk-ignore require-concurrent-index-deletion
DROP INDEX public.android_sensor_data_random_device_id_idx;
