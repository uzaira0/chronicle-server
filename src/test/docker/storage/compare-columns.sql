-- The design is an inventory, never authorization to drop or rewrite a column.
CREATE UNIQUE INDEX one_addition ON proposal (proposed_table, proposed_column) WHERE action = 'add';
DO $$
BEGIN
    IF (SELECT count(*) FROM proposal) <> 822
       OR (SELECT count(*) FROM proposal WHERE action = 'add') <> 14
       OR EXISTS (SELECT FROM proposal
                  WHERE (action = 'add') <> (current_table IS NULL)
                     OR (current_table IS NULL) <> (current_column IS NULL)) THEN
        RAISE EXCEPTION 'Expected 808 original columns and fourteen additions';
    END IF;
END $$;

-- Check the physical inputs of transformations too. Their output still needs consumer tests.
CREATE TEMP VIEW column_review AS
WITH physical AS (
    SELECT c.relname AS target, a.attname AS field,
           replace(format_type(a.atttypid, a.atttypmod), 'timestamp with time zone', 'timestamptz') AS actual_type
    FROM pg_class c JOIN pg_attribute a ON a.attrelid = c.oid
    WHERE c.relnamespace = 'public'::regnamespace AND c.relkind IN ('r','p')
      AND a.attnum > 0 AND NOT a.attisdropped
), targets AS (
    SELECT p.*,
           CASE WHEN proposed_table = 'android_sensor_bursts' AND proposed_column = 'source_id' THEN 'streams'
                WHEN proposed_column IS NULL AND current_column IN ('study_id','participant_id') THEN 'streams'
                WHEN proposed_column IS NULL AND current_column = 'random_device_id' THEN 'devices'
                ELSE proposed_table END AS target_table,
           CASE WHEN proposed_column = 'burst_start / payload' THEN 'burst_start, payload'
                ELSE coalesce(proposed_column, current_column) END AS target_fields,
           CASE WHEN proposed_column = 'burst_start / payload' THEN 'timestamptz, bytea'
                WHEN proposed_column = 'payload' THEN 'bytea'
                ELSE coalesce(proposed_type, current_type) END AS expected_types
    FROM proposal p
)
SELECT t.*, observed.types AS actual_types,
       CASE WHEN action IN ('retire-empty','retire-seeds','redirect','drain') THEN 'retirement gate'
            WHEN action = 'preserve-id' AND current_column IN ('device_type', 'sample_id') AND proposed_column IS NULL THEN 'identity bridge'
            WHEN proposed_table IN ('studies','study_participants','devices') THEN 'control fixture'
            WHEN NOT EXISTS (SELECT FROM physical WHERE target = proposed_table) THEN 'outside fixture'
            WHEN observed.types IS DISTINCT FROM expected_types THEN 'check fields'
            WHEN action = 'preserve-id' THEN 'identity bridge'
            WHEN target_table <> proposed_table THEN 'join inputs'
            WHEN action IN ('encode','intern') OR proposed_column IS NULL OR proposed_column <> target_fields OR proposed_type <> expected_types
              OR strpos(target_fields, ',') > 0 THEN 'projection inputs'
            ELSE 'name and type match' END AS finding
FROM targets t
CROSS JOIN LATERAL (
    SELECT string_agg(coalesce(a.actual_type, 'absent'), ', ' ORDER BY part.ord) AS types
    FROM unnest(string_to_array(t.target_fields, ', ')) WITH ORDINALITY AS part(field, ord)
    LEFT JOIN physical a ON a.target = t.target_table AND a.field = part.field
) observed;

COPY (SELECT * FROM column_review ORDER BY current_table, current_column, proposed_table, proposed_column)
TO STDOUT WITH (FORMAT csv, HEADER, DELIMITER E'\t');

DO $$
BEGIN
    IF (SELECT count(*) FROM column_review) <> 822
       OR (SELECT count(*) FROM column_review WHERE finding = 'retirement gate') <> 38
       OR EXISTS (
           SELECT FROM column_review WHERE finding = 'retirement gate'
           AND NOT CASE action
               WHEN 'drain' THEN current_table = 'upload_buffer'
               WHEN 'redirect' THEN current_table = 'audit_buffer'
               WHEN 'retire-seeds' THEN current_table = 'id_gen'
               ELSE current_table IN ('base_long_ids', 'chronicle_usage_stats')
                    OR (current_table, current_column) = ('webhook_deliveries', 'response_body')
           END
       )
       OR EXISTS (SELECT FROM column_review WHERE finding = 'check fields' OR finding <> expected_finding)
       OR EXISTS (
           SELECT FROM column_review r WHERE (finding = 'join inputs' OR (finding = 'identity bridge' AND target_table = 'devices'))
           AND NOT EXISTS (
               SELECT FROM pg_constraint WHERE contype = 'f'
                 AND conrelid = to_regclass('public.' || r.proposed_table)
                 AND confrelid = 'public.streams'::regclass
           )
       ) THEN
        RAISE EXCEPTION 'Storage catalog drift. Inspect the COLUMN_REPORT output.';
    END IF;
END $$;
