-- Run under psql -1 immediately after the target storage and dictionary SQL.
SET LOCAL row_security = off;
DO $$
DECLARE
    src record;
    observed bytea[];
    identity_seq regclass;
    largest_key bigint;
    next_key bigint;
BEGIN
    IF current_database() <> 'chronicle_migration_test' OR to_regnamespace('chronicle_v17') IS NULL
       OR (SELECT count(*) FROM control_check.baseline) <> 49 THEN
        RAISE EXCEPTION 'Expected the staged disposable V17 restore and its control snapshot';
    END IF;
    FOR src IN TABLE control_check.baseline LOOP
        IF NOT EXISTS (
            SELECT FROM pg_class c
            WHERE c.oid = src.original_oid AND c.relname = src.proposed_table
              AND c.relnamespace = 'public'::regnamespace AND c.relowner = src.relowner
              AND c.relrowsecurity = src.relrowsecurity AND c.relforcerowsecurity = src.relforcerowsecurity
              AND public.pg_tde_is_encrypted(c.oid)
        ) OR EXISTS (
            SELECT FROM unnest(src.names, src.types) AS expected(col, typ)
            WHERE NOT EXISTS (
                SELECT FROM pg_attribute a WHERE a.attrelid = src.original_oid AND NOT a.attisdropped
                  AND a.attname = expected.col AND a.atttypid = expected.typ
            )
        ) THEN
            RAISE EXCEPTION 'Restored relation, ownership, protection or column mismatch on %', src.proposed_table;
        END IF;
        EXECUTE format('SELECT ARRAY(SELECT sha256(record_send(ROW(%s))) FROM public.%I ORDER BY 1)',
                       src.new_fields, src.proposed_table) INTO observed;
        IF observed IS DISTINCT FROM src.row_hashes THEN
            RAISE EXCEPTION 'Control values or row multiplicities changed on %', src.proposed_table;
        END IF;
    END LOOP;

    -- Check the next generated key without consuming a sequence value.
    FOR src IN SELECT * FROM (VALUES ('studies','study_key'), ('devices','device_id')) AS keys(tbl, col) LOOP
        identity_seq := pg_get_serial_sequence('public.' || src.tbl, src.col)::regclass;
        IF identity_seq IS NULL OR NOT EXISTS (
            SELECT FROM pg_attribute a JOIN pg_class c ON c.oid = a.attrelid
            JOIN pg_class s ON s.oid = identity_seq AND s.relowner = c.relowner
            JOIN pg_sequence q ON q.seqrelid = s.oid
            WHERE c.oid = ('public.' || src.tbl)::regclass AND a.attname = src.col AND a.attidentity = 'a'
              AND q.seqincrement = 1 AND NOT q.seqcycle AND q.seqcache = 1
        ) THEN
            RAISE EXCEPTION 'Missing or unexpected identity sequence for %.%', src.tbl, src.col;
        END IF;
        EXECUTE format('SELECT max(%I) FROM public.%I', src.col, src.tbl) INTO largest_key;
        EXECUTE format('SELECT last_value + is_called::integer FROM %s', identity_seq) INTO next_key;
        IF largest_key IS NULL OR next_key <= largest_key OR next_key > 2147483647 THEN
            RAISE EXCEPTION 'Identity sequence cannot safely append to %', src.tbl;
        END IF;
    END LOOP;
END $$;
SELECT control_check.verify_exclusions();
DROP FUNCTION control_check.verify_exclusions();
DROP TABLE control_check.baseline;
DROP SCHEMA control_check;
