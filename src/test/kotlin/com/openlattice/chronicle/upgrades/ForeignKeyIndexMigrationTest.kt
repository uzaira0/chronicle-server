package com.openlattice.chronicle.upgrades

import com.openlattice.chronicle.contract.ChronicleContractTestSchema
import org.flywaydb.core.api.FlywayException
import org.flywaydb.core.api.configuration.FluentConfiguration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.testcontainers.containers.PostgreSQLContainer
import java.sql.Connection

/**
 * Every public foreign key has an index that leads with its columns after V17, on a fresh install (the owner migration
 * command) and on a database that was at V16. The test is the one the deployment's schema postcondition check applies
 * (scripts/verify-schema-postconditions.sh, check 6): a valid, ready, non-partial, non-expression index whose leading
 * key columns are the key's columns. V17 stops, and commits nothing, when an index under one of its names covers other
 * columns; dropping that index and rerunning applies it.
 */
class ForeignKeyIndexMigrationTest {
    /** The five keys V1 declares without such an index, by table, with the index V17 gives each (key columns in order). */
    private val v17Indexes = mapOf(
        "data_deletion_audit_outbox.data_deletion_audit_outbox_operation_id_study_id_fkey" to
            ("data_deletion_audit_outbox_operation_id_study_id_idx" to listOf("operation_id", "study_id")),
        "participant_form_sessions.participant_form_sessions_access_code_id_fkey" to
            ("participant_form_sessions_access_code_id_idx" to listOf("access_code_id")),
        "participant_form_submission_receipts.participant_form_submission_receipts_access_code_id_fkey" to
            ("participant_form_submission_receipts_access_code_id_idx" to listOf("access_code_id")),
        "study_deletion_schedule.study_deletion_schedule_operation_fk" to
            ("study_deletion_schedule_operation_id_study_id_idx" to listOf("operation_id", "study_id")),
        "study_participants.study_participants_candidate_id_fkey" to
            ("study_participants_candidate_id_idx" to listOf("candidate_id")),
    )

    @Test
    fun everyForeignKeyHasALeadingIndexOnAFreshInstall() {
        ChronicleContractTestSchema.legacyPostgresContainer("fk_index_fresh").use { postgres ->
            postgres.start()
            ChronicleContractTestSchema.waitForQueryReady(postgres)
            postgres.createConnection("").use(ChronicleContractTestSchema::bootstrapApplicationRoles)
            FlywayMigrationCommand.migrate(postgres.jdbcUrl, postgres.username, postgres.password)
            postgres.createConnection("").use { connection ->
                assertEquals(emptyList<String>(), unindexedForeignKeys(connection))
                assertEquals(v17Indexes.values.toMap(), indexColumns(connection, v17Indexes.values.map { it.first }))
            }
        }
    }

    @Test
    fun v17IndexesTheFiveKeysOfAV16Database() {
        ChronicleContractTestSchema.legacyPostgresContainer("fk_index_v16").use { postgres ->
            val configuration = v16(postgres)
            postgres.createConnection("").use { connection ->
                assertEquals(v17Indexes.keys.sorted(), unindexedForeignKeys(connection))
            }
            val result = configuration.load().migrate()
            postgres.createConnection("").use { connection ->
                assertEquals(emptyList<String>(), unindexedForeignKeys(connection))
                assertEquals(latestShippedVersion.toString(), schemaVersion(connection))
            }
            assertEquals(shippedMigrationsAfter(16), result.migrationsExecuted)
        }
    }

    @Test
    fun v17StopsWhenAnIndexUnderItsNameCoversOtherColumnsAndAppliesOnceItIsDropped() {
        ChronicleContractTestSchema.legacyPostgresContainer("fk_index_occupied").use { postgres ->
            val configuration = v16(postgres)
            postgres.createConnection("").use { connection ->
                connection.createStatement().use {
                    it.execute("CREATE INDEX study_participants_candidate_id_idx ON public.study_participants (study_id)")
                }
            }
            val refusal = assertThrows(FlywayException::class.java) { configuration.load().migrate() }
            assertTrue(refusal.message, refusal.message.orEmpty().contains(
                "foreign keys missing or without a usable index after V17: " +
                    "study_participants.study_participants_candidate_id_fkey",
            ))
            postgres.createConnection("").use { connection ->
                assertEquals("16", schemaVersion(connection))
                // The transaction rolled back: none of the other four indexes exists either.
                assertEquals(mapOf("study_participants_candidate_id_idx" to listOf("study_id")),
                    indexColumns(connection, v17Indexes.values.map { it.first }))
                connection.createStatement().use { it.execute("DROP INDEX CONCURRENTLY study_participants_candidate_id_idx") }
            }
            assertTrue(configuration.load().migrate().success)
            postgres.createConnection("").use { connection ->
                assertEquals(emptyList<String>(), unindexedForeignKeys(connection))
                assertEquals(v17Indexes.values.toMap(), indexColumns(connection, v17Indexes.values.map { it.first }))
            }
        }
    }

    /** Starts [postgres] with the framework bootstrap and migrates it to V16; returns the production Flyway configuration. */
    private fun v16(postgres: PostgreSQLContainer<*>): FluentConfiguration {
        postgres.start()
        ChronicleContractTestSchema.waitForQueryReady(postgres)
        postgres.createConnection("").use(ChronicleContractTestSchema::applyFrameworkBootstrap)
        val configuration = FlywayMigrationService.baseConfiguration()
            .dataSource(postgres.jdbcUrl, postgres.username, postgres.password)
        configuration.target("16").load().migrate()
        postgres.createConnection("").use { connection -> assertEquals("16", schemaVersion(connection)) }
        return configuration.target("latest")
    }

    /** The schema postcondition check's query (check 6), as `table.constraint`, sorted. */
    private fun unindexedForeignKeys(connection: Connection): List<String> = connection.createStatement().use { statement ->
        statement.executeQuery(
            """
            SELECT c.conrelid::regclass::text || '.' || c.conname
            FROM pg_constraint c JOIN pg_namespace n ON n.oid = c.connamespace
            WHERE c.contype = 'f' AND n.nspname = 'public' AND NOT EXISTS (
                SELECT 1 FROM pg_index i
                WHERE i.indrelid = c.conrelid AND i.indisvalid AND i.indisready AND i.indpred IS NULL
                  AND i.indexprs IS NULL AND i.indnkeyatts >= cardinality(c.conkey)
                  AND (i.indkey::smallint[])[0:cardinality(c.conkey) - 1] @> c.conkey)
            ORDER BY 1
            """.trimIndent(),
        ).use { rows -> buildList { while (rows.next()) add(rows.getString(1)) } }
    }

    /** The key columns, in order, of each of [names] that exists. */
    private fun indexColumns(connection: Connection, names: List<String>): Map<String, List<String>> =
        connection.prepareStatement(
            """
            SELECT index.relname, array_agg(attribute.attname::text ORDER BY key.ordinality)
            FROM pg_index i
            JOIN pg_class index ON index.oid = i.indexrelid
            CROSS JOIN LATERAL unnest(i.indkey::smallint[]) WITH ORDINALITY AS key(attnum, ordinality)
            JOIN pg_attribute attribute ON attribute.attrelid = i.indrelid AND attribute.attnum = key.attnum
            WHERE index.relname = ANY(?) AND key.ordinality <= i.indnkeyatts
            GROUP BY index.relname
            """.trimIndent(),
        ).use { statement ->
            statement.setArray(1, connection.createArrayOf("text", names.toTypedArray()))
            statement.executeQuery().use { rows ->
                buildMap {
                    while (rows.next()) {
                        put(rows.getString(1), (rows.getArray(2).array as Array<*>).map { it as String })
                    }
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
}
