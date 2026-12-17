package com.openlattice.chronicle.upgrades

import com.openlattice.chronicle.contract.ChronicleContractTestSchema
import org.flywaydb.core.api.FlywayException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.testcontainers.containers.PostgreSQLContainer
import java.sql.Connection

/**
 * V17 installs pg_stat_statements in the public schema of the migrated database, as the deployment's schema
 * postcondition check 7 reads it, with the server preloading the library as both Compose files do. The runtime roles
 * cannot reset the statistics even though the schema's default privileges hand them every new function. An extension
 * already in public is kept; one in another schema stops V17 until it is moved.
 */
class QueryStatisticsMigrationTest {
    @Test
    fun aFreshInstallRecordsStatementStatisticsInTheApplicationDatabase() {
        ChronicleContractTestSchema.legacyPostgresContainer("query_stats_fresh", preload = "pg_stat_statements").use { postgres ->
            postgres.start()
            ChronicleContractTestSchema.waitForQueryReady(postgres)
            postgres.createConnection("").use(ChronicleContractTestSchema::bootstrapApplicationRoles)
            FlywayMigrationCommand.migrate(postgres.jdbcUrl, postgres.username, postgres.password)
            postgres.createConnection("").use { connection ->
                assertEquals("public", extensionSchema(connection))
                assertStatementStatisticsReadable(connection)
                assertEquals(mapOf("chronicle_app" to false, "chronicle_admin" to false, "chronicle" to false),
                    runtimeRolesMayReset(connection))
            }
        }
    }

    private fun assertStatementStatisticsReadable(connection: Connection) {
        connection.createStatement().use { statement ->
            statement.executeQuery("SELECT count(*) FROM public.pg_stat_statements").use { assertTrue(it.next()) }
        }
    }

    @Test
    fun anExtensionAlreadyInPublicIsKeptAndItsResetRevoked() {
        ChronicleContractTestSchema.legacyPostgresContainer("query_stats_existing", preload = "pg_stat_statements").use { postgres ->
            v16(postgres)
            postgres.createConnection("").use { connection ->
                connection.createStatement().use { it.execute("CREATE EXTENSION pg_stat_statements WITH SCHEMA public") }
                assertEquals(mapOf("chronicle_app" to true, "chronicle_admin" to true, "chronicle" to false),
                    runtimeRolesMayReset(connection))
            }
            assertTrue(migrateAll(postgres).success)
            postgres.createConnection("").use { connection ->
                assertEquals("public", extensionSchema(connection))
                assertEquals(mapOf("chronicle_app" to false, "chronicle_admin" to false, "chronicle" to false),
                    runtimeRolesMayReset(connection))
            }
        }
    }

    @Test
    fun anExtensionInAnotherSchemaStopsV17UntilItIsMoved() {
        ChronicleContractTestSchema.legacyPostgresContainer("query_stats_elsewhere", preload = "pg_stat_statements").use { postgres ->
            v16(postgres)
            postgres.createConnection("").use { connection ->
                connection.createStatement().use {
                    it.execute("CREATE SCHEMA monitoring")
                    it.execute("CREATE EXTENSION pg_stat_statements WITH SCHEMA monitoring")
                }
            }
            val refusal = assertThrows(FlywayException::class.java) { migrateAll(postgres) }
            assertTrue(refusal.message, refusal.message.orEmpty().contains("pg_stat_statements is installed outside the public schema"))
            postgres.createConnection("").use { connection ->
                assertEquals("16", schemaVersion(connection))
                assertEquals("monitoring", extensionSchema(connection))
                connection.createStatement().use { it.execute("ALTER EXTENSION pg_stat_statements SET SCHEMA public") }
            }
            assertTrue(migrateAll(postgres).success)
            postgres.createConnection("").use { connection ->
                assertEquals("public", extensionSchema(connection))
                assertEquals(latestShippedVersion.toString(), schemaVersion(connection))
            }
        }
    }

    /** Starts [postgres] with the framework and role bootstrap and migrates it to V16. */
    private fun v16(postgres: PostgreSQLContainer<*>) {
        postgres.start()
        ChronicleContractTestSchema.waitForQueryReady(postgres)
        postgres.createConnection("").use(ChronicleContractTestSchema::applyFrameworkBootstrap)
        FlywayMigrationService.baseConfiguration().dataSource(postgres.jdbcUrl, postgres.username, postgres.password)
            .target("16").load().migrate()
        postgres.createConnection("").use { connection -> assertEquals("16", schemaVersion(connection)) }
    }

    private fun migrateAll(postgres: PostgreSQLContainer<*>) = FlywayMigrationService.baseConfiguration()
        .dataSource(postgres.jdbcUrl, postgres.username, postgres.password).load().migrate()

    private fun extensionSchema(connection: Connection): String? = connection.createStatement().use { statement ->
        statement.executeQuery(
            "SELECT n.nspname FROM pg_extension e JOIN pg_namespace n ON n.oid = e.extnamespace " +
                "WHERE e.extname = 'pg_stat_statements'",
        ).use { rows -> if (rows.next()) rows.getString(1) else null }
    }

    /** Whether each runtime role may execute the extension's reset function. */
    private fun runtimeRolesMayReset(connection: Connection): Map<String, Boolean> =
        listOf("chronicle_app", "chronicle_admin", "chronicle").associateWith { role ->
            connection.prepareStatement(
                "SELECT has_function_privilege(?, p.oid, 'EXECUTE') FROM pg_proc p " +
                    "WHERE p.proname = 'pg_stat_statements_reset'",
            ).use { statement ->
                statement.setString(1, role)
                statement.executeQuery().use { rows ->
                    check(rows.next()) { "pg_stat_statements_reset is missing" }
                    rows.getBoolean(1)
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
