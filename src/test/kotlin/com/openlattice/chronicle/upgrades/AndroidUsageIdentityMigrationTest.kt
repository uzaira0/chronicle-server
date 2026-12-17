package com.openlattice.chronicle.upgrades

import com.geekbeast.mappers.mappers.ObjectMappers
import com.openlattice.chronicle.contract.ChronicleContractTestSchema
import com.openlattice.chronicle.contract.seedEnrolledParticipant
import com.openlattice.chronicle.postgres.ResultSetAdapters
import com.openlattice.chronicle.services.upload.UploadType
import com.openlattice.chronicle.services.upload.UsageEventColumn
import com.openlattice.chronicle.storage.ChroniclePostgresTables
import com.openlattice.chronicle.storage.PinnedPlatformConnection
import com.openlattice.chronicle.storage.UsageEventStorageWriter
import com.geekbeast.postgres.PostgresDatatype
import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import org.flywaydb.core.api.FlywayException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.postgresql.util.PSQLException
import org.slf4j.LoggerFactory
import org.testcontainers.containers.PostgreSQLContainer
import java.sql.Connection
import java.time.OffsetDateTime
import java.util.UUID

// The 2026.12.7 release manifest lists V11 as its last Flyway migration.
private const val PUBLISHED_SCHEMA = 11

class AndroidUsageIdentityMigrationTest {
    private val study = UUID.randomUUID()
    private val device = UUID.randomUUID()
    private val historicalId = UUID.randomUUID()
    private val bufferedId = UUID.randomUUID()
    private val historicalReceipt = "2026-10-30T12:30:00Z"
    private val bufferReceipt = "2026-10-30T12:31:00Z"

    @Test
    fun encryptedUpgradeFromPublished2026127RetainsRowsAndDrainsOldBuffers() {
        val schema = ChronicleContractTestSchema
        schema.legacyPostgresContainer("android_usage_identity_upgrade", preload = "pg_tde").use { database ->
            database.start()
            schema.waitForQueryReady(database)
            prepareEncryptedPublishedDatabase(database)
            database.createConnection("").use(::seedReleasedRows)
            val upgrade = schema.migrate(database)
            assertTrue(upgrade.success)
            assertEquals(shippedMigrationsAfter(PUBLISHED_SCHEMA), upgrade.migrationsExecuted)

            val configuration = HikariConfig().apply {
                jdbcUrl = database.jdbcUrl
                username = database.username
                password = database.password
            }
            HikariDataSource(configuration).use { storage ->
                drainReleasedBuffer(storage)
                storage.connection.use(::assertStoredRows)
            }
        }
    }

    @Test
    fun failedIdentityMigrationRestoresThePreviousUniquenessRules() {
        val schema = ChronicleContractTestSchema
        schema.legacyPostgresContainer("android_usage_identity_ddl_rollback").use { database ->
            database.start()
            schema.waitForQueryReady(database)
            database.createConnection("").use(schema::applyFrameworkBootstrap)
            FlywayMigrationService.baseConfiguration()
                .dataSource(database.jdbcUrl, database.username, database.password)
                .target(PUBLISHED_SCHEMA.toString()).load().migrate()
            database.createConnection("").use { connection ->
                connection.createStatement().use { statement ->
                    // V13 creates this function after replacing the uniqueness rules.
                    statement.execute("""
                        CREATE FUNCTION public.chronicle_keep_unknown_android_usage_receipt() RETURNS boolean
                        LANGUAGE sql AS 'SELECT false'
                    """.trimIndent())
                }
            }

            val failure = assertThrows(FlywayException::class.java) { schema.migrate(database) }
            assertTrue(failure.message.orEmpty().contains("chronicle_keep_unknown_android_usage_receipt"))

            database.createConnection("").use(::assertPreviousIdentityRules)
        }
    }

    private fun assertPreviousIdentityRules(connection: Connection) {
        connection.createStatement().use { statement ->
            statement.executeQuery("""
                SELECT conname AS name FROM pg_constraint
                WHERE conrelid = 'public.chronicle_usage_events'::regclass
                  AND conname IN ('chronicle_usage_events_identity', 'chronicle_usage_events_capture_identity')
                UNION ALL
                SELECT indexname FROM pg_indexes
                WHERE schemaname = 'public' AND tablename = 'chronicle_usage_events'
                  AND indexname IN ('chronicle_usage_events_client_event_idx',
                      'chronicle_usage_events_modern_identity_idx', 'chronicle_usage_events_legacy_client_event_idx',
                      'chronicle_usage_events_legacy_receipt_idx')
                ORDER BY name
            """.trimIndent()).use { rows ->
                val names = buildList { while (rows.next()) add(rows.getString(1)) }
                assertEquals(listOf("chronicle_usage_events_client_event_idx", "chronicle_usage_events_identity"), names)
            }
        }
    }

    private fun prepareEncryptedPublishedDatabase(database: PostgreSQLContainer<*>) {
        database.createConnection("").use { connection ->
            connection.createStatement().use { statement ->
                statement.execute("CREATE EXTENSION pg_tde")
                statement.execute("SELECT pg_tde_add_database_key_provider_file('usage_fixture', '/tmp/usage-identity.per')")
                statement.execute("SELECT pg_tde_create_key_using_database_key_provider('usage_fixture_key', 'usage_fixture')")
                statement.execute("SELECT pg_tde_set_key_using_database_key_provider('usage_fixture_key', 'usage_fixture')")
                statement.execute("ALTER DATABASE android_usage_identity_upgrade SET default_table_access_method = tde_heap")
            }
        }
        database.createConnection("").use(ChronicleContractTestSchema::applyFrameworkBootstrap)
        val published = FlywayMigrationService.baseConfiguration()
            .dataSource(database.jdbcUrl, database.username, database.password)
            .target(PUBLISHED_SCHEMA.toString()).load().migrate()
        assertTrue(published.success)
        assertEquals(PUBLISHED_SCHEMA.toString(), published.targetSchemaVersion)
    }

    private fun drainReleasedBuffer(storage: HikariDataSource) {
        storage.connection.use { connection ->
            connection.autoCommit = false
            val releasedMover = assertThrows(PSQLException::class.java) {
                connection.createStatement().use { statement ->
                    statement.executeQuery(ChroniclePostgresTables.getMoveSql(128, UploadType.Android)).use {
                        assertTrue(it.next())
                    }
                    statement.execute(
                        "SELECT chronicle_fill_blank_usage_zones(ARRAY[]::text[], ARRAY[]::text[], now(), now())",
                    )
                }
            }
            assertEquals("42883", releasedMover.sqlState)
            connection.rollback()
            PinnedPlatformConnection.committing(storage, connection) {
                connection.createStatement().use { statement ->
                    statement.executeQuery(ChroniclePostgresTables.getMoveSql(128, UploadType.Android)).use { buffer ->
                        var inserted = 0
                        while (buffer.next()) ResultSetAdapters.forEachUsageEventChunk(buffer) { events ->
                            inserted += UsageEventStorageWriter.write(storage, events, logger) {}
                        }
                        assertEquals(1, inserted)
                    }
                }
            }
        }
    }

    private fun seedReleasedRows(connection: Connection) {
        connection.prepareStatement(
            """
            INSERT INTO studies (study_id, title, capture_clock_dispute_event_id)
            VALUES (?, 'Android usage identity upgrade', gen_random_uuid())
            """.trimIndent(),
        ).use {
            it.setObject(1, study)
            it.executeUpdate()
        }
        seedEnrolledParticipant(connection, study, "usage-upgrade")
        connection.prepareStatement(
            """
                INSERT INTO chronicle_usage_events (study_id, participant_id, app_package_name, interaction_type,
                    event_type, event_timestamp, timezone, username, application_label, uploaded_at, client_event_id)
                VALUES (?, 'usage-upgrade', 'org.example.historical', 'Activity Resumed', 1, '2026-10-30T12:15:00Z',
                    'America/Santiago', '', 'Previous release', ?, ?)
            """.trimIndent(),
        ).use {
            it.setString(1, study.toString())
            it.setObject(2, OffsetDateTime.parse(historicalReceipt))
            it.setString(3, historicalId.toString())
            it.executeUpdate()
        }
        // The released writer put column indexes 3–10 and 12 in the buffer; 1, 2 and 11 come from the buffer row.
        val packed = listOf(
            UsageEventColumn("app_package_name", PostgresDatatype.TEXT, 3, "org.example.historical"),
            UsageEventColumn("activity_class", PostgresDatatype.TEXT, 4, null),
            UsageEventColumn("interaction_type", PostgresDatatype.TEXT, 5, "Activity Resumed"),
            UsageEventColumn("event_type", PostgresDatatype.INTEGER, 6, 1),
            UsageEventColumn("event_timestamp", PostgresDatatype.TIMESTAMPTZ, 7, "2026-10-30T12:15:00Z"),
            UsageEventColumn("timezone", PostgresDatatype.TEXT, 8, "America/Santiago"),
            UsageEventColumn("username", PostgresDatatype.TEXT, 9, ""),
            UsageEventColumn("application_label", PostgresDatatype.TEXT, 10, "Previous release"),
            UsageEventColumn("client_event_id", PostgresDatatype.TEXT, 12, historicalId.toString()),
        ).associateBy { it.name }
        val laterPacked = packed + ("event_timestamp" to packed.getValue("event_timestamp").copy(value = "2026-10-30T12:16:00Z")) +
            ("client_event_id" to packed.getValue("client_event_id").copy(value = bufferedId.toString()))
        val sameReceipt = packed +
            ("client_event_id" to packed.getValue("client_event_id").copy(value = UUID.randomUUID().toString()))
        connection.prepareStatement("""
            INSERT INTO upload_buffer (study_id, participant_id, random_device_id, upload_type, uploaded_at, data)
            VALUES (?, 'usage-upgrade', ?, 'Android', ?, ?::jsonb)
        """.trimIndent()).use {
            it.setObject(1, study)
            it.setObject(2, device)
            for ((receipt, events) in listOf(bufferReceipt to listOf(packed, laterPacked), historicalReceipt to listOf(sameReceipt))) {
                it.setObject(3, OffsetDateTime.parse(receipt))
                it.setString(4, ObjectMappers.getJsonMapper().writeValueAsString(events))
                assertEquals(1, it.executeUpdate())
            }
        }
    }

    private fun assertStoredRows(connection: Connection) {
        connection.createStatement().use { statement ->
            statement.executeQuery("SELECT pg_tde_is_encrypted('chronicle_usage_events'::regclass)").use {
                assertTrue(it.next() && it.getBoolean(1))
            }
            statement.executeQuery("""
                SELECT convalidated FROM pg_constraint
                WHERE conrelid = 'public.chronicle_usage_events'::regclass
                  AND conname = 'chronicle_usage_events_capture_identity'
            """.trimIndent()).use {
                assertTrue(it.next() && it.getBoolean(1))
            }
        }
        connection.prepareStatement("SELECT count(*) FROM upload_buffer WHERE study_id = ?").use { statement ->
            statement.setObject(1, study)
            statement.executeQuery().use {
                assertTrue(it.next())
                assertEquals(0, it.getInt(1))
            }
        }
        connection.prepareStatement(
            """
                SELECT client_event_id, uploaded_at, random_device_id, usage_identity_version, uncertain_reread
                FROM chronicle_usage_events WHERE study_id = ? ORDER BY uploaded_at
            """.trimIndent(),
        ).use { statement ->
            statement.setString(1, study.toString())
            statement.executeQuery().use {
                assertTrue(it.next())
                assertEquals(historicalId.toString(), it.getString(1))
                assertEquals(OffsetDateTime.parse(historicalReceipt), it.getObject(2, OffsetDateTime::class.java))
                assertNull(it.getObject(3))
                assertNull(it.getObject(4))
                assertNull(it.getObject(5))
                assertTrue(it.next())
                assertEquals(bufferedId.toString(), it.getString(1))
                assertEquals(OffsetDateTime.parse(bufferReceipt), it.getObject(2, OffsetDateTime::class.java))
                assertEquals(device, it.getObject(3))
                assertNull(it.getObject(4))
                assertNull(it.getObject(5))
                assertTrue(!it.next())
            }
        }
    }

    private companion object {
        val logger = LoggerFactory.getLogger(AndroidUsageIdentityMigrationTest::class.java)
    }
}
