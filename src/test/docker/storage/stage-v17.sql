-- Include instead of the staging SQL inside the disposable restore transaction.
\set ON_ERROR_STOP on
CREATE TEMP TABLE stage_columns (
    current_table text, current_column text, current_type text, proposed_table text,
    proposed_column text, proposed_type text, action text, expected_finding text
) ON COMMIT DROP;
\copy stage_columns FROM '/preflight/proposed-columns.tsv' WITH (FORMAT csv, HEADER MATCH, DELIMITER E'\t')

CREATE TEMP TABLE stage_before ON COMMIT DROP AS
SELECT c.oid AS original_oid, c.relname, c.relname IN (
           SELECT current_table FROM stage_columns WHERE action = 'preserve-id'
       ) AS moving,
       (SELECT string_agg(quote_ident(attname), ', ' ORDER BY attnum) FROM pg_attribute
         WHERE attrelid = c.oid AND attnum > 0 AND NOT attisdropped) AS original_columns,
       ARRAY(SELECT conname FROM pg_constraint WHERE conrelid = c.oid) AS constraints,
       ARRAY(SELECT indexrelid FROM pg_index WHERE indrelid = c.oid) AS indexes,
       NULL::bytea[] AS row_hashes
FROM pg_class c WHERE c.relnamespace = 'public'::regnamespace AND c.relkind = 'r';

-- Binary field order and multiplicity matter even when client identifiers are NULL.
DO $$
DECLARE
    src record;
BEGIN
    IF current_database() <> 'chronicle_migration_test' OR
       (SELECT count(*) FROM stage_before WHERE moving) <> 22 THEN
        RAISE EXCEPTION 'Expected the 22 reviewed V17 sources';
    END IF;
    IF EXISTS (
        SELECT FROM stage_before b JOIN stage_columns p ON p.current_table = b.relname
        WHERE b.moving AND NOT EXISTS (
            SELECT FROM pg_attribute a WHERE a.attrelid = b.original_oid AND NOT a.attisdropped
              AND a.attname = p.current_column AND a.atttypid = p.current_type::regtype
        )
    ) THEN
        RAISE EXCEPTION 'V17 source columns differ from the reviewed inventory';
    END IF;
    FOR src IN SELECT * FROM stage_before WHERE moving LOOP
        EXECUTE format('UPDATE stage_before SET row_hashes =
            ARRAY(SELECT sha256(record_send(t)) FROM public.%I t ORDER BY 1) WHERE original_oid = $1',
            src.relname) USING src.original_oid;
    END LOOP;
END
$$;

\i /transition/stage-v17.sql

DO $$
DECLARE
    src record;
    observed bytea[];
BEGIN
    IF EXISTS (
        SELECT FROM stage_before b LEFT JOIN pg_class c ON c.oid = b.original_oid
        WHERE c.relname IS DISTINCT FROM b.relname OR c.relnamespace IS DISTINCT FROM
              CASE WHEN b.moving THEN 'chronicle_v17'::regnamespace ELSE 'public'::regnamespace END
    ) OR to_regclass('chronicle_v17.screen_time_usage_deltas') IS NULL
      OR to_regclass('public.screen_time_usage_deltas') IS NOT NULL THEN
        RAISE EXCEPTION 'V17 table or view moved to the wrong schema';
    END IF;
    FOR src IN SELECT * FROM stage_before WHERE moving LOOP
        IF NOT EXISTS (
            SELECT FROM pg_class c JOIN pg_attribute a ON a.attrelid = c.oid
            JOIN pg_index i ON i.indrelid = c.oid AND i.indkey[0] = a.attnum
            WHERE c.oid = src.original_oid AND c.relrowsecurity AND c.relforcerowsecurity
              AND a.attname = 'legacy_row_id' AND a.atttypid = 'bigint'::regtype
              AND a.attidentity = 'a' AND a.attnotnull
              AND i.indisunique AND i.indisvalid AND i.indnkeyatts = 1 AND i.indpred IS NULL
              AND src.constraints <@ ARRAY(SELECT conname FROM pg_constraint WHERE conrelid = c.oid)
              AND src.indexes <@ ARRAY(SELECT indexrelid FROM pg_index WHERE indrelid = c.oid AND indisvalid)
        ) THEN
            RAISE EXCEPTION 'Missing V17 constraints, indexes, RLS or archive identity on %', src.relname;
        END IF;
        EXECUTE format('SELECT ARRAY(SELECT sha256(record_send(ROW(%s)))
                       FROM chronicle_v17.%I WHERE legacy_row_id > 0 ORDER BY 1)',
                       src.original_columns, src.relname) INTO observed;
        IF observed IS DISTINCT FROM src.row_hashes THEN
            RAISE EXCEPTION 'V17 values or multiplicities changed on %', src.relname;
        END IF;
    END LOOP;
END
$$;

SET LOCAL ROLE chronicle_app;
DO $$
BEGIN
    BEGIN
        PERFORM 1 FROM chronicle_v17.chronicle_usage_events LIMIT 1;
        RAISE EXCEPTION 'Application can query archived records';
    EXCEPTION WHEN insufficient_privilege THEN NULL;
    END;
    BEGIN
        PERFORM 1 FROM chronicle_v17.screen_time_usage_deltas LIMIT 1;
        RAISE EXCEPTION 'Application can query the archived Screen Time projection';
    EXCEPTION WHEN insufficient_privilege THEN NULL;
    END;
END
$$;
RESET ROLE;
