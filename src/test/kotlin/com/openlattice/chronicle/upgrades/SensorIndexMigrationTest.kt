package com.openlattice.chronicle.upgrades

import com.fasterxml.jackson.databind.JsonNode
import com.geekbeast.mappers.mappers.ObjectMappers
import com.geekbeast.postgres.PostgresArrays
import com.openlattice.chronicle.contract.ChronicleContractTestSchema
import com.openlattice.chronicle.services.delete.ChronicleDataAssetRegistry
import com.openlattice.chronicle.services.delete.ParticipantAssetOperation
import com.openlattice.chronicle.services.delete.bindErasureStudyId
import com.openlattice.chronicle.services.delete.participantErasureSql
import com.openlattice.chronicle.services.delete.studyRowCountSql
import com.openlattice.chronicle.services.download.DataDownloadService
import com.openlattice.chronicle.services.download.androidSensorDataSql
import com.openlattice.chronicle.storage.ChroniclePostgresTables.Companion.ANDROID_SENSOR_DATA
import org.flywaydb.core.api.FlywayException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.sql.Connection
import java.sql.PreparedStatement
import java.time.OffsetDateTime
import java.util.UUID

/**
 * Android sensor rows keep two indexes after V16: the sample-id primary key the upload receipt reads and the
 * (study_id, participant_id, sample_timestamp) index the migration command's framework bootstrap creates before
 * Flyway runs. The export, the participant erasure and purge, and the study row count still plan through that index
 * once the single-column study and device indexes are gone. V16 itself refuses to drop them while that index is
 * missing, so a database migrated by a route that skipped the framework bootstrap keeps its study-scoped index.
 */
class SensorIndexMigrationTest {
    private val study = UUID.nameUUIDFromBytes("sensor-index-study-1".toByteArray())
    private val from = OffsetDateTime.parse("2026-11-01T00:00:00Z")
    private val to = OffsetDateTime.parse("2026-11-02T00:00:00Z")

    @Test
    fun sensorReadsAndErasurePlanThroughTheStudyParticipantTimeIndex() {
        ChronicleContractTestSchema.legacyPostgresContainer("sensor_index_plans").use { postgres ->
            postgres.start()
            ChronicleContractTestSchema.waitForQueryReady(postgres)
            postgres.createConnection("").use(ChronicleContractTestSchema::bootstrapApplicationRoles)
            // The owner migration command: rhizome's framework tables and indexes, then Flyway.
            FlywayMigrationCommand.migrate(postgres.jdbcUrl, postgres.username, postgres.password)
            postgres.createConnection("").use { connection ->
                assertEquals(
                    listOf(listOf("sample_id"), listOf("study_id", "participant_id", "sample_timestamp")),
                    indexColumns(connection).values.sortedBy { it.size },
                )
                val composite = indexColumns(connection).entries
                    .single { it.value == listOf("study_id", "participant_id", "sample_timestamp") }.key
                insertSamples(connection)
                connection.createStatement().use {
                    it.execute("ANALYZE ${ANDROID_SENSOR_DATA.name}")
                    // Forbid the sequential scan a small table would choose, so the plan shows the index a large one uses.
                    it.execute("SET enable_seqscan = off")
                }
                val asset = ChronicleDataAssetRegistry.participantAssets.single { it.tableName == ANDROID_SENSOR_DATA.name }
                val plans = mapOf(
                    "export, one participant, one sensor" to plan(connection, androidSensorDataSql(true, true)) {
                        var index = DataDownloadService.bindDownloadScope(it, study, setOf("p-3"))
                        it.setObject(++index, from)
                        it.setObject(++index, to)
                        it.setArray(++index, PostgresArrays.createTextArray(it.connection, setOf("accelerometer")))
                    },
                    "export, whole study" to plan(connection, androidSensorDataSql(false, false)) {
                        var index = DataDownloadService.bindDownloadScope(it, study, emptySet())
                        it.setObject(++index, from)
                        it.setObject(++index, to)
                    },
                    "participant erasure" to plan(
                        connection,
                        participantErasureSql(asset, ParticipantAssetOperation.DELETE, null),
                    ) {
                        it.bindErasureStudyId(study)
                        it.setString(2, "p-3")
                    },
                    "collected-data purge" to plan(
                        connection,
                        participantErasureSql(asset, ParticipantAssetOperation.DELETE, to),
                    ) {
                        it.bindErasureStudyId(study)
                        it.setString(2, "p-3")
                        it.setObject(3, to)
                    },
                    "study row count" to plan(connection, studyRowCountSql(ANDROID_SENSOR_DATA.name)) {
                        it.bindErasureStudyId(study)
                    },
                )
                assertEquals(plans.mapValues { setOf(composite) }, plans)
            }
        }
    }

    /**
     * A database whose framework bootstrap did not create the composite (or created only a partial one, one whose last two
     * columns are INCLUDE columns, or one under a name V16 drops) stops at V15 with both single-column index names in
     * place; once the composite exists, V16 applies.
     */
    @Test
    fun v16RefusesToDropTheStudyIndexWithoutTheStudyParticipantTimeIndex() {
        ChronicleContractTestSchema.legacyPostgresContainer("sensor_index_precondition").use { postgres ->
            postgres.start()
            ChronicleContractTestSchema.waitForQueryReady(postgres)
            postgres.createConnection("").use(ChronicleContractTestSchema::applyFrameworkTablesWithoutIndexes)
            val old = setOf("android_sensor_data_study_id_idx", "android_sensor_data_random_device_id_idx")
            fun assertRefused(case: String) {
                val failure = assertThrows(case, FlywayException::class.java) { ChronicleContractTestSchema.migrate(postgres) }
                assertTrue("$case: ${failure.message}", failure.message.orEmpty()
                    .contains("android_sensor_data has no valid (study_id, participant_id, sample_timestamp) index"))
                postgres.createConnection("").use { connection ->
                    assertTrue("$case: ${indexColumns(connection).keys}", indexColumns(connection).keys.containsAll(old))
                    assertEquals(case, "15", schemaVersion(connection))
                }
            }
            assertRefused("no composite index")
            postgres.createConnection("").use { connection ->
                connection.createStatement().use {
                    it.execute(
                        "CREATE INDEX partial_sensor_idx ON ${ANDROID_SENSOR_DATA.name} " +
                            "(study_id, participant_id, sample_timestamp) WHERE participant_id <> ''",
                    )
                }
            }
            assertRefused("partial composite index")
            postgres.createConnection("").use { connection ->
                connection.createStatement().use {
                    it.execute("DROP INDEX partial_sensor_idx")
                    // indkey lists INCLUDE columns after the one key column; they are stored, not searchable.
                    it.execute(
                        "CREATE INDEX include_sensor_idx ON ${ANDROID_SENSOR_DATA.name} " +
                            "(study_id) INCLUDE (participant_id, sample_timestamp)",
                    )
                }
            }
            assertRefused("one key column with the other two included")
            postgres.createConnection("").use { connection ->
                connection.createStatement().use {
                    it.execute("DROP INDEX include_sensor_idx")
                    // The right columns under the name V16 drops: dropping it would leave no study-scoped index.
                    it.execute("DROP INDEX android_sensor_data_study_id_idx")
                    it.execute(
                        "CREATE INDEX android_sensor_data_study_id_idx ON ${ANDROID_SENSOR_DATA.name} " +
                            "(study_id, participant_id, sample_timestamp)",
                    )
                }
            }
            assertRefused("composite under a name V16 drops")
            postgres.createConnection("").use { connection ->
                connection.createStatement().use {
                    it.execute("DROP INDEX android_sensor_data_study_id_idx")
                    it.execute("CREATE INDEX android_sensor_data_study_id_idx ON ${ANDROID_SENSOR_DATA.name} (study_id)")
                    it.execute(
                        "CREATE INDEX operator_sensor_idx ON ${ANDROID_SENSOR_DATA.name} " +
                            "(study_id, participant_id, sample_timestamp, sample_id)",
                    )
                }
            }
            assertTrue(ChronicleContractTestSchema.migrate(postgres).success)
            postgres.createConnection("").use { connection ->
                assertEquals(setOf(listOf("sample_id"), listOf("study_id", "participant_id", "sample_timestamp", "sample_id")),
                    indexColumns(connection).values.toSet())
            }
        }
    }

    /**
     * The recovery the README and V16's hint give: an index under the framework's name that is invalid or on other
     * columns makes the bootstrap skip it, so the owner command stops at V15 again; dropping that index and rerunning
     * the owner command builds the composite, and V16 applies.
     */
    @Test
    fun v16AppliesAfterTheIndexUnderTheFrameworkNameIsReplaced() {
        val frameworkName = ANDROID_SENSOR_DATA.indexes.mapNotNull { it.name.orElse(null) }
            .single { it.endsWith("_participant_id_sample_timestamp_idx") }.take(63)
        assertEquals("android_sensor_data_study_id_participant_id_sample_timestamp_id", frameworkName)
        val occupants = mapOf(
            "an invalid composite" to listOf(
                "CREATE INDEX $frameworkName ON ${ANDROID_SENSOR_DATA.name} (study_id, participant_id, sample_timestamp)",
                "UPDATE pg_index SET indisvalid = false WHERE indexrelid = '$frameworkName'::regclass",
            ),
            "one key column with the other two included" to listOf(
                "CREATE INDEX $frameworkName ON ${ANDROID_SENSOR_DATA.name} (study_id) INCLUDE (participant_id, sample_timestamp)",
            ),
        )
        for ((case, statements) in occupants) {
            assertRecoveryAfterOccupiedFrameworkName(frameworkName, case, statements)
        }
    }

    private fun assertRecoveryAfterOccupiedFrameworkName(frameworkName: String, case: String, statements: List<String>) {
        ChronicleContractTestSchema.legacyPostgresContainer("sensor_index_recovery").use { postgres ->
            postgres.start()
            ChronicleContractTestSchema.waitForQueryReady(postgres)
            postgres.createConnection("").use(ChronicleContractTestSchema::applyFrameworkTablesWithoutIndexes)
            postgres.createConnection("").use { connection ->
                connection.createStatement().use { statement -> statements.forEach(statement::execute) }
            }
            val owner = { FlywayMigrationCommand.migrate(postgres.jdbcUrl, postgres.username, postgres.password) }
            val refusal = assertThrows(case, Exception::class.java) { owner() }
            val messages = generateSequence<Throwable>(refusal) { it.cause }.joinToString("\n") { it.message.orEmpty() }
            assertTrue("$case: $messages", messages.contains("has no valid (study_id, participant_id, sample_timestamp) index"))
            // The hint names the index to inspect and the two V16 drops itself. The pools keep pgjdbc's
            // logServerErrorDetail off, so no JDBC message carries it; the owner command's own failure does, and
            // that message is the first line of the uncaught failure in the migrate container's log, which
            // `./chronicle update` prints when the migration fails.
            val operatorLine = refusal.message.orEmpty()
            assertTrue("$case: $operatorLine", operatorLine.contains("Hint: Inspect $frameworkName") &&
                operatorLine.contains("Keep android_sensor_data_study_id_idx and android_sensor_data_random_device_id_idx"))
            postgres.createConnection("").use { connection ->
                assertEquals(case, "15", schemaVersion(connection))
                assertTrue(case, indexColumns(connection).keys.containsAll(
                    setOf("android_sensor_data_study_id_idx", "android_sensor_data_random_device_id_idx")))
                connection.createStatement().use { it.execute("DROP INDEX CONCURRENTLY $frameworkName") }
            }
            owner()
            postgres.createConnection("").use { connection ->
                assertEquals(case, latestShippedVersion.toString(), schemaVersion(connection))
                val indexes = indexColumns(connection)
                assertEquals(case, listOf("study_id", "participant_id", "sample_timestamp"), indexes[frameworkName])
                assertEquals(case, setOf(listOf("sample_id"), listOf("study_id", "participant_id", "sample_timestamp")),
                    indexes.values.toSet())
            }
        }
    }

    private fun schemaVersion(connection: Connection): String = connection.createStatement().use { statement ->
        statement.executeQuery(
            "SELECT version FROM flyway_schema_history WHERE success ORDER BY installed_rank DESC LIMIT 1",
        ).use { rows ->
            check(rows.next()) { "no applied migration" }
            rows.getString(1)
        }
    }

    /** Each index on the sensor table, by name, with its key columns in order. */
    private fun indexColumns(connection: Connection): Map<String, List<String>> =
        connection.createStatement().use { statement ->
            statement.executeQuery(
                """
                SELECT index.relname, array_agg(attribute.attname ORDER BY key.ordinality)
                FROM pg_index i
                JOIN pg_class index ON index.oid = i.indexrelid
                CROSS JOIN LATERAL unnest(i.indkey) WITH ORDINALITY AS key(attnum, ordinality)
                JOIN pg_attribute attribute ON attribute.attrelid = i.indrelid AND attribute.attnum = key.attnum
                WHERE i.indrelid = 'public.${ANDROID_SENSOR_DATA.name}'::regclass
                GROUP BY index.relname
                """.trimIndent(),
            ).use { rows ->
                buildMap {
                    while (rows.next()) {
                        put(rows.getString(1), (rows.getArray(2).array as Array<*>).map { it as String })
                    }
                }
            }
        }

    /** 4 studies x 25 participants x 3 sensors, 20,000 samples five per second, as the phone records them. */
    private fun insertSamples(connection: Connection) = connection.createStatement().use { statement ->
        statement.execute(
            """
            INSERT INTO ${ANDROID_SENSOR_DATA.name} (study_id, participant_id, sample_id, sensor_type, sample_timestamp,
                timezone, random_device_id, x, y, z, "values", accuracy)
            SELECT CASE WHEN i % 4 = 0 THEN '$study'::uuid ELSE md5('study' || i % 4)::uuid END,
                'p-' || (i / 4) % 25, md5('sample' || i)::uuid, (ARRAY['accelerometer','gyroscope','light'])[1 + i % 3],
                '2026-11-01T00:00:00Z'::timestamptz + (i / 100) * interval '200 milliseconds', 'America/Chicago',
                md5('device' || (i / 4) % 25 || i % 4)::uuid, 0.5, -0.25, 9.81, '[0.5,-0.25,9.81]'::jsonb, 3
            FROM generate_series(1, 20000) i
            """.trimIndent(),
        )
    }

    /** The names of the indexes the planner reads for [sql] with [bind]'s parameters. */
    private fun plan(connection: Connection, sql: String, bind: (PreparedStatement) -> Unit): Set<String> =
        connection.prepareStatement("EXPLAIN (FORMAT JSON) $sql").use { statement ->
            bind(statement)
            statement.executeQuery().use { rows ->
                check(rows.next()) { "EXPLAIN returned no plan" }
                indexNames(ObjectMappers.getJsonMapper().readTree(rows.getString(1)))
            }
        }

    private fun indexNames(node: JsonNode): Set<String> = buildSet {
        node.get("Index Name")?.let { add(it.asText()) }
        if (node.isContainerNode) node.forEach { addAll(indexNames(it)) }
    }
}
