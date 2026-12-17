package com.openlattice.chronicle.upgrades

import com.openlattice.chronicle.contract.ChronicleContractTestSchema
import com.openlattice.chronicle.storage.PostgresColumns
import java.sql.Connection
import java.sql.SQLException
import java.time.OffsetDateTime
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * An install of the published 2026.12.3 release (the table without the record schema 2 columns, Flyway at V8,
 * application and web-domain rows stored) upgrades through V9: the columns and their CHECK constraints appear, the
 * stored rows keep their values with empty new columns, and the delta view keeps its schema-1 columns in place.
 */
class ScreenTimeHourTotalsMigrationTest {
    private val schemaTwoColumns = listOf(
        PostgresColumns.SCREEN_TIME_FIRST_PICKUP_AT, PostgresColumns.SCREEN_TIME_LONGEST_ACTIVITY_START,
        PostgresColumns.SCREEN_TIME_LONGEST_ACTIVITY_END, PostgresColumns.SCREEN_TIME_PICKUPS_WITHOUT_APP_COUNT,
        PostgresColumns.SCREEN_TIME_UPDATED_AT, PostgresColumns.SCREEN_TIME_DEVICE_MODEL,
    ).map { it.name }

    @Test
    fun aPublishedInstallGainsTheHourTotalColumnsAndKeepsItsRows() {
        ChronicleContractTestSchema.legacyPostgresContainer("screen_time_hour_totals_upgrade").use { postgres ->
            postgres.start()
            ChronicleContractTestSchema.waitForQueryReady(postgres)
            val study = UUID.randomUUID()
            val published = publishedInstall(postgres, study)

            val upgrade = published.migrate()
            assertTrue(upgrade.success)
            assertEquals(shippedMigrationsAfter(PUBLISHED_VERSION), upgrade.migrationsExecuted)

            postgres.createConnection("").use { connection ->
                assertEquals(schemaTwoColumns.toSet(), columns(connection).filter { it in schemaTwoColumns }.toSet())
                assertStoredRowKeepsItsValues(connection, study)
                assertViewKeepsSchemaOneColumns(connection, study)
                assertEquals("the new constraints hold for rows written after the upgrade", "23514", refusedSqlState(connection, study))
            }
        }
    }

    /**
     * The published release: its framework definition had none of the schema 2 columns, Flyway stopped at V8, and
     * one application row is stored. Returns the Flyway of the current release, not yet migrated past V8.
     */
    private fun publishedInstall(postgres: org.testcontainers.containers.PostgreSQLContainer<*>, study: UUID) =
        ChronicleContractTestSchema.flywayFor(postgres.jdbcUrl, postgres.username, postgres.password).also {
            postgres.createConnection("").use { connection ->
                ChronicleContractTestSchema.applyFrameworkBootstrap(connection)
                connection.createStatement().use { statement ->
                    schemaTwoColumns.forEach { statement.execute("ALTER TABLE ios_screen_time_usage DROP COLUMN $it") }
                }
            }
            FlywayMigrationService.baseConfiguration().target(PUBLISHED_VERSION.toString())
                .dataSource(postgres.jdbcUrl, postgres.username, postgres.password).load().migrate()
            postgres.createConnection("").use { connection ->
                assertEquals(emptyList<String>(), columns(connection).filter { it in schemaTwoColumns })
                insertSchemaOneRow(connection, study, capturedAt = HOUR.plusMinutes(30), seconds = 300)
            }
        }

    private fun assertStoredRowKeepsItsValues(connection: Connection, study: UUID) = connection.prepareStatement(
        "SELECT duration_seconds, ${schemaTwoColumns.joinToString()} FROM ios_screen_time_usage WHERE study_id = ?",
    ).use { statement ->
        statement.setObject(1, study)
        statement.executeQuery().use { rows ->
            assertTrue(rows.next())
            assertEquals(300, rows.getInt(1))
            schemaTwoColumns.forEachIndexed { index, column ->
                assertEquals("an upgraded row leaves $column empty", null, rows.getObject(index + 2))
            }
        }
    }

    /** The view keeps every schema-1 column first, in order, and still projects the stored row. */
    private fun assertViewKeepsSchemaOneColumns(connection: Connection, study: UUID) {
        assertEquals(SCHEMA_ONE_VIEW_COLUMNS, viewColumns(connection).take(SCHEMA_ONE_VIEW_COLUMNS.size))
        connection.prepareStatement(
            "SELECT entity_key, usage_delta_seconds FROM screen_time_usage_deltas WHERE study_id = ?",
        ).use { statement ->
            statement.setObject(1, study)
            statement.executeQuery().use { rows ->
                assertTrue(rows.next())
                assertEquals("com.example.maps", rows.getString(1))
                assertEquals(300.0, rows.getDouble(2), 0.0)
            }
        }
    }

    /** SQLSTATE of inserting an application row that carries a device-hour value. */
    private fun refusedSqlState(connection: Connection, study: UUID): String = assertThrows(SQLException::class.java) {
        connection.prepareStatement(
            """
            INSERT INTO ios_screen_time_usage (study_id, participant_id, random_device_id, record_id, row_kind,
                captured_at, observation_start, observation_end, timezone, app_name, duration_seconds, first_pickup_at)
            VALUES (?, 'participant-1', ?, ?, 'application', ?, ?, ?, 'UTC', 'Maps', 60, ?)
            """.trimIndent(),
        ).use { statement ->
            statement.setObject(1, study)
            statement.setObject(2, DEVICE)
            statement.setObject(3, UUID.randomUUID())
            statement.setObject(4, HOUR.plusMinutes(45))
            statement.setObject(5, HOUR)
            statement.setObject(6, HOUR.plusHours(1))
            statement.setObject(7, HOUR.plusMinutes(1))
            statement.executeUpdate()
        }
    }.sqlState

    private fun insertSchemaOneRow(connection: Connection, study: UUID, capturedAt: OffsetDateTime, seconds: Int) {
        connection.prepareStatement(
            """
            INSERT INTO ios_screen_time_usage (study_id, participant_id, random_device_id, record_id, row_kind,
                captured_at, observation_start, observation_end, timezone, app_name, bundle_identifier, duration_seconds)
            VALUES (?, 'participant-1', ?, ?, 'application', ?, ?, ?, 'UTC', 'Maps', 'com.example.maps', ?)
            """.trimIndent(),
        ).use { statement ->
            statement.setObject(1, study)
            statement.setObject(2, DEVICE)
            statement.setObject(3, UUID.randomUUID())
            statement.setObject(4, capturedAt)
            statement.setObject(5, HOUR)
            statement.setObject(6, HOUR.plusHours(1))
            statement.setInt(7, seconds)
            statement.executeUpdate()
        }
    }

    private fun columns(connection: Connection): List<String> = names(connection, "ios_screen_time_usage")

    private fun viewColumns(connection: Connection): List<String> = names(connection, "screen_time_usage_deltas")

    private fun names(connection: Connection, relation: String): List<String> = connection.prepareStatement(
        "SELECT column_name FROM information_schema.columns WHERE table_schema = 'public' AND table_name = ? ORDER BY ordinal_position",
    ).use { statement ->
        statement.setString(1, relation)
        statement.executeQuery().use { rows -> generateSequence { if (rows.next()) rows.getString(1) else null }.toList() }
    }

    private companion object {
        val HOUR: OffsetDateTime = OffsetDateTime.parse("2026-06-24T10:00:00Z")
        val DEVICE: UUID = UUID.fromString("33333333-3333-4333-8333-333333333333")

        /** 2026.12.3 published the last V8 migration. */
        const val PUBLISHED_VERSION = 8

        /** screen_time_usage_deltas as V1–V8 published it; V9 may only append. */
        val SCHEMA_ONE_VIEW_COLUMNS = listOf(
            "study_id", "participant_id", "device_key", "row_kind", "entity_key", "app_label", "bundle_identifier",
            "web_domain", "source_category", "source_timezone", "record_id", "captured_at", "bucket_start_utc",
            "bucket_end_utc", "interval_start_utc", "interval_end_utc", "interval_seconds", "cumulative_usage_seconds",
            "usage_delta_seconds", "cumulative_notification_count", "notification_delta_count", "cumulative_pickup_count",
            "pickup_delta_count", "delta_status",
        )
    }
}
