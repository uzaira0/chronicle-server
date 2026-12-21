package com.openlattice.chronicle.upgrades

import java.nio.file.Path
import java.sql.Connection
import kotlin.io.path.readLines
import kotlin.io.path.readText

/** Rehearse the decisions against the service bootstrap, independently of the PG19 record fixture. */
internal object StorageColumnContract {
    private val fixture = Path.of("src/test/docker/storage")
    private val V18_ADDED_COLUMN = Regex("""ALTER TABLE public\.(\w+) ADD COLUMN IF NOT EXISTS (\w+)""")

    private fun catalog(connection: Connection) = buildMap {
        connection.createStatement().use { statement ->
            statement.executeQuery(
                """
                SELECT c.relname, a.attname, format_type(a.atttypid, a.atttypmod)
                FROM pg_class c JOIN pg_attribute a ON a.attrelid = c.oid
                WHERE c.relnamespace = 'public'::regnamespace AND c.relkind IN ('r', 'p')
                  AND c.relname <> 'flyway_schema_history' AND a.attnum > 0 AND NOT a.attisdropped
                """.trimIndent()
            ).use { rows ->
                while (rows.next()) {
                    put("${rows.getString(1)}.${rows.getString(2)}", rows.getString(3)
                        .replace("character varying", "varchar")
                        .replace("timestamp with time zone", "timestamptz"))
                }
            }
        }
    }

    fun verify(connection: Connection) {
        val rows = fixture.resolve("proposed-columns.tsv").readLines().drop(1).map { it.split('\t') }
        val original = rows.filter { it[0].isNotEmpty() }.associate { "${it[0]}.${it[1]}" to it[2] }
        // V18 (separated data types) adds columns to the test-only legacy layout; no real V17 server carries them,
        // because every server starts empty, so they are outside the V17 inventory the transition reviews.
        val separatedTypesColumns = V18_ADDED_COLUMN.findAll(
            Path.of("src/main/resources/db/migration/V18__separated_types.sql").readText(),
        ).map { "${it.groupValues[1]}.${it.groupValues[2]}" }.toSet()
        check(separatedTypesColumns.isNotEmpty())
        val catalogBefore = catalog(connection)
        val before = catalogBefore - separatedTypesColumns
        check(original == before) {
            "V17 inventory drift: changed or missing ${original.filter { before[it.key] != it.value }}, " +
                "unmapped ${before.keys - original.keys}"
        }
        checkDecisions(rows)
        check(connection.autoCommit)
        connection.autoCommit = false
        try {
            val controlsSql = Path.of("src/main/resources/db/storage-transition/controls.sql").readText()
            connection.createStatement().use { it.execute(controlsSql) }
            // Exercise the storage keys on the actual V17 tables too.
            val keys = Path.of("src/main/resources/db/storage/V1__storage.sql").readText()
                .substringBefore("CREATE TABLE public.sources")
            connection.createStatement().use { it.execute(keys) }
            // The catalog alone cannot detect stale PL/pgSQL references after a rename.
            checkAuditTrigger(connection)
            val after = catalog(connection)
            val controls = rows.filter { it[7] == "outside fixture" || it[7] == "control fixture" }
            val expected = controls.associate { "${it[3]}.${it[4]}" to it[5] }
            check(controls.size == 447 && expected.size == controls.size)
            for ((name, type) in expected) {
                check(after[name] == type) { "$name expected $type, got ${after[name]}" }
            }
        } finally {
            connection.rollback()
            connection.autoCommit = true
        }
        check(catalog(connection) == catalogBefore) { "Column rehearsal changed the original schema" }
    }

    private fun checkDecisions(rows: List<List<String>>) {
        check(rows.count { it[6] == "preserve-id" } == 34)
        for (row in rows) {
            val source = "${row[0]}.${row[1]}"
            when {
                row[0] in setOf("participant_stats", "time_use_diary_summarized") ->
                    check(row[6] == "keep" && row.take(3) == row.slice(3..5)) { source }
                row[0] in setOf("audit", "study_settings_audit", "participant_collection_acknowledgment",
                    "study_lifecycle_events") -> check(row[3] == row[0]) { source }
                row[4] == "record_id" || row[1] in setOf("sample_id", "producer_version") ||
                    source in setOf("battery_telemetry.device_type", "battery_telemetry.random_device_id",
                        "chronicle_usage_events.random_device_id", "ios_screen_time_usage.random_device_id") ->
                    check(row[6] == "preserve-id") { source }
            }
        }
    }

    private fun checkAuditTrigger(connection: Connection) {
        connection.createStatement().use { statement ->
            statement.execute(
                """
                INSERT INTO public.audit_buffer (acl_key, id, principal_type, principal_id, audit_event_type,
                    study_id, organization_id, description, data, event_id)
                VALUES ('00', gen_random_uuid()::text, 'user', 'fixture', 'read',
                    gen_random_uuid()::text, gen_random_uuid()::text, 'control rehearsal', '{"probe":1}',
                    '8e028312-b277-4327-8b5b-319a10872cdc')
                """.trimIndent()
            )
            statement.executeQuery(
                """
                SELECT details->>'probe' = '1' AND action = 'read'
                    AND length(public.chronicle_participant_block_token(study_id, 'fixture')) = 64
                FROM public.audit WHERE event_id = '8e028312-b277-4327-8b5b-319a10872cdc'
                """.trimIndent()
            ).use { check(it.next() && it.getBoolean(1)) }
        }
    }
}
