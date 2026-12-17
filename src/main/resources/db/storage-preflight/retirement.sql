-- V17 snapshot only. Fail closed on filtered data. Take SHARE or stronger locks
-- on all six sources in the same transaction before requesting a fenced result.
-- service_consumers records source references tracked by RetirementConsumersTest.
-- A snapshot cannot prove external clients stopped or historical rejections were reconciled.
WITH sources(source) AS (
    VALUES ('public.audit_buffer'::regclass), ('public.upload_buffer'::regclass),
           ('public.base_long_ids'::regclass), ('public.chronicle_usage_stats'::regclass),
           ('public.webhook_deliveries'::regclass), ('public.id_gen'::regclass)
), visibility AS (
    SELECT count(*) FILTER (WHERE pg_catalog.row_security_active(source)) AS restricted_sources,
           (SELECT rolsuper OR rolbypassrls FROM pg_catalog.pg_roles WHERE rolname = current_user) AS privileged,
           bool_and(c.relkind = 'r' AND c.relpersistence = 'p' AND NOT c.relispartition
                    AND NOT EXISTS (SELECT FROM pg_catalog.pg_inherits i
                                    WHERE i.inhparent = source OR i.inhrelid = source)) AS original_tables,
           current_setting('transaction_isolation') = 'read committed' AND bool_and(EXISTS (
               SELECT FROM pg_catalog.pg_locks l
               WHERE l.pid = pg_backend_pid() AND l.locktype = 'relation' AND l.relation = source
                 AND l.granted AND l.mode IN ('ShareLock','ShareRowExclusiveLock','ExclusiveLock','AccessExclusiveLock')
           )) AS writers_fenced
    FROM sources JOIN pg_catalog.pg_class c ON c.oid = source
), consumers AS (
    SELECT ARRAY[
        'audit_buffer:ChroniclePostgresTables,DeletionVerificationQueries,PostgresAuditingManager,PostgresEventTables,SqlIdentifierValidator',
        'upload_buffer:AppDataUploadService,BufferedUploadPurgeRepository,ChronicleDataAssetRegistry,ChroniclePostgresTables,DeletionTableLockOrder,DeletionVerificationQueries,MoveAndroidSensorDataToStorageTask,MoveToEventStorageTask,ParticipantPurgeCutoff,ParticipantPurgeService,SqlIdentifierValidator,StudyComplianceService,UploadType',
        'chronicle_usage_stats:ChronicleDataAssetRegistry,ParticipantPurgeService,PostgresDataTables,PostgresEventTables,SqlIdentifierValidator',
        'base_long_ids:ChroniclePostgresTables,HazelcastLongIdService,HazelcastMap,LongIdsMapstore,MapstoresPod',
        'id_gen:ChroniclePostgresTables,HazelcastIdGenerationService,HazelcastMap,HazelcastQueue,HazelcastQueuePod,IdGenerationMapstore,MapstoresPod'
    ]::text[] AS service_consumers,
    -- A PL/pgSQL body can reference the field without a catalog dependency.
    (SELECT count(*) FROM pg_catalog.pg_proc p
     WHERE strpos(lower(p.prosrc), 'webhook_deliveries') > 0 AND strpos(lower(p.prosrc), 'response_body') > 0) +
    (SELECT count(*) FROM pg_catalog.pg_depend d
     JOIN pg_catalog.pg_attribute a ON a.attrelid = d.refobjid AND a.attnum = d.refobjsubid
     WHERE d.refclassid = 'pg_catalog.pg_class'::regclass AND d.refobjid = 'public.webhook_deliveries'::regclass
       AND a.attname = 'response_body' AND d.deptype = 'n') AS response_dependencies
), counts AS (
    SELECT (SELECT count(*) FROM public.audit_buffer) AS audit_buffer_rows,
           uploads.*,
           (SELECT count(*) FROM public.base_long_ids) AS base_long_ids_rows,
           (SELECT count(*) FROM public.chronicle_usage_stats) AS usage_stats_rows,
           (SELECT count(response_body) FROM public.webhook_deliveries) AS nonnull_response_bodies,
           seeds.*
    FROM (
        SELECT count(*) AS upload_buffer_rows,
               count(*) FILTER (WHERE upload_type = 'AndroidSensorRejected') AS quarantined_upload_rows
        FROM public.upload_buffer
    ) AS uploads
    CROSS JOIN (
        SELECT count(*) AS id_gen_rows,
               count(DISTINCT partition_index) FILTER (
                   WHERE partition_index BETWEEN 0 AND 65535
                     AND msb = 0 AND lsb = '-9223372036854775808'::bigint
               ) AS original_seed_partitions
        FROM public.id_gen
    ) AS seeds
), profile AS (
    SELECT visibility.*, counts.*, consumers.*,
           privileged AND original_tables AND restricted_sources = 0 AND audit_buffer_rows = 0 AND upload_buffer_rows = 0
           AND base_long_ids_rows = 0 AND usage_stats_rows = 0 AND nonnull_response_bodies = 0
           AND (id_gen_rows = 0 OR (id_gen_rows = 65536 AND original_seed_partitions = 65536))
           AS data_ready
    FROM visibility CROSS JOIN consumers
    LEFT JOIN counts ON privileged AND original_tables AND restricted_sources = 0
)
SELECT profile.*, data_ready AND writers_fenced AND cardinality(service_consumers) = 0
       AND response_dependencies = 0 AS retirement_ready
FROM profile;
