package com.openlattice.chronicle.upgrades

import com.fasterxml.jackson.databind.JsonNode
import com.geekbeast.mappers.mappers.ObjectMappers
import com.openlattice.chronicle.contract.ChronicleContractTestSchema
import com.openlattice.chronicle.services.delete.restoreResource
import com.openlattice.chronicle.upgrades.V10CollectionInstall.Companion.IPHONE_PARTICIPANT
import java.sql.Connection
import java.sql.DriverManager
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.testcontainers.containers.PostgreSQLContainer

/**
 * A backup taken on release 2026.12.4 (schema V10) restored into a V11 server ends in the collection state an in-place
 * V11 upgrade reaches: acknowledgments with their platform, build and source ids, the version 3 DataCollection setting,
 * the ledger, the enrollment receipts, iOS battery rows in ios_battery, and the connectivity and health rows of
 * iPhone-only participants left in place and counted.
 *
 * The restore is the self-host one (selfhost/restore.sh): the continuity checkpoint is captured from the live database
 * with the shipped capture SQL, public is replaced by a real pg_dump of the V10 database replayed with psql in one
 * transaction, and the owner migration command ([FlywayMigrationCommand]) then migrates the restored schema through
 * V11 and reconciles the checkpoint. The in-place upgrade runs the same command over the same data.
 */
class PreV11BackupRestoreTest {
    private val mapper = ObjectMappers.getJsonMapper()
    private val v10 = V10CollectionInstall()
    private val laterIphoneAck = UUID.randomUUID()
    private val laterAndroidAck = UUID.randomUUID()
    private val laterIphoneCode = UUID.randomUUID()

    /**
     * The operator installs V11 and restores a V10 backup before V11 first starts, so the live database the checkpoint
     * is captured from is still V10: its acknowledgments, published setting and invitations are module-era rows.
     */
    @Test
    fun aV10BackupRestoredBeforeV11FirstStartsEndsAsAnInPlaceUpgrade() {
        withV10Database("pre_v11_restore_live_v10") { postgres ->
            val backup = dump(postgres)
            postgres.createConnection("").use(::decideAfterTheBackupOnV10)
            val inPlace = cloneDatabase(postgres, "pre_v11_restore_in_place")
            FlywayMigrationCommand.migrate(inPlace, postgres.username, postgres.password)

            restore(postgres, backup)

            val restored = collectionState(postgres.jdbcUrl, postgres)
            assertSameCollectionState(collectionState(inPlace, postgres), restored)
            assertCheckpointConsumed(postgres)
            // The decisions taken after the backup came back through the checkpoint under the iPhone's sources.
            val laterIphone = restored.getValue(ACKNOWLEDGMENTS).single { it["id"].asText() == laterIphoneAck.toString() }
            assertEquals(listOf("ios", "research", """["ios_battery","ios_screen_time"]"""),
                listOf(laterIphone["platform"].asText(), laterIphone["build"].asText(), laterIphone["acknowledged_modules"].toString()))
            val setting = restored.getValue(SETTINGS).single()["DataCollection"]
            assertEquals(listOf(3, 3), listOf(setting["version"].asInt(), setting["settingsVersion"].asInt()))
        }
    }

    /** The live database was upgraded in place first; the checkpoint carries V11 rows over the restored V10 data. */
    @Test
    fun aV10BackupRestoredIntoAnUpgradedV11ServerKeepsTheUpgradedState() {
        withV10Database("pre_v11_restore_live_v11") { postgres ->
            val backup = dump(postgres)
            FlywayMigrationCommand.migrate(postgres.jdbcUrl, postgres.username, postgres.password)
            postgres.createConnection("").use(::decideAfterTheUpgrade)
            val upgraded = collectionState(postgres.jdbcUrl, postgres)

            restore(postgres, backup)

            assertSameCollectionState(upgraded, collectionState(postgres.jdbcUrl, postgres))
            assertCheckpointConsumed(postgres)
        }
    }

    private fun withV10Database(name: String, test: (PostgreSQLContainer<*>) -> Unit) {
        ChronicleContractTestSchema.legacyPostgresContainer(name).use { postgres ->
            postgres.start()
            ChronicleContractTestSchema.waitForQueryReady(postgres)
            v10.install(postgres)
            test(postgres)
        }
    }

    /** Two decisions, a settings revision and an enrollment, recorded by the V10 server after the backup. */
    private fun decideAfterTheBackupOnV10(connection: Connection) {
        v10.seedAcknowledgment(connection, laterIphoneAck, v10.iphonePhone,
            acknowledged = listOf("usage_events", "battery_telemetry"), declined = emptyList(),
            unavailable = listOf("sensor_accelerometer"), decisionSeq = 2)
        v10.seedAcknowledgment(connection, laterAndroidAck, v10.androidPhone,
            acknowledged = listOf("usage_events"), declined = listOf("battery_telemetry", "interaction_events"),
            unavailable = emptyList(), decisionSeq = 2)
        v10.publishV2Setting(connection, settingsVersion = 3, usageEpoch = 3)
        v10.seedEnrollmentReceipt(connection, laterIphoneCode, v10.iphonePhone,
            enabled = """["usage_events", "battery_telemetry"]""", required = """["usage_events"]""")
    }

    /** The same kinds of records written by the V11 server after the in-place upgrade. */
    private fun decideAfterTheUpgrade(connection: Connection) {
        connection.prepareStatement("""
            INSERT INTO participant_collection_acknowledgment (id, platform, build, study_id, participant_id,
                source_random_device_id, acknowledged_modules, declined_modules, unavailable_modules, acknowledged_at,
                settings_version, disclosure_version, manifest_digest, evidence_access_code_id, evidence_api_key_id,
                collection_trigger, decision_seq)
            VALUES (?, 'ios', 'app_store', ?, ?, ?, '["ios_screen_time"]', '[]', '["ios_battery"]', now(), 3, 'v1',
                repeat('a', 64), ?, ?, 'ENROLLMENT', 2)
        """.trimIndent()).use {
            it.setObject(1, laterIphoneAck); it.setObject(2, v10.study); it.setString(3, IPHONE_PARTICIPANT)
            it.setString(4, v10.iphone.toString()); it.setObject(5, UUID.randomUUID()); it.setObject(6, v10.iphoneKey)
            assertEquals(1, it.executeUpdate())
        }
        connection.prepareStatement("""
            UPDATE studies SET settings = jsonb_set(jsonb_set(settings, '{DataCollection,settingsVersion}', '3'),
                '{DataCollection,android,sources,android_battery,enabled}', 'false')
            WHERE study_id = ?
        """.trimIndent()).use {
            it.setObject(1, v10.study)
            assertEquals(1, it.executeUpdate())
        }
        v10.seedEnrollmentReceipt(connection, laterIphoneCode, v10.iphonePhone,
            enabled = """["ios_battery", "ios_screen_time"]""", required = """["ios_screen_time"]""")
    }

    /** A plain-SQL pg_dump of the database, as the self-host backup takes it, kept inside the container. */
    private fun dump(postgres: PostgreSQLContainer<*>): String {
        val result = postgres.execInContainer("pg_dump", "-U", postgres.username, "-d", postgres.databaseName,
            "--exclude-schema=chronicle_restore_continuity", "-f", BACKUP_PATH)
        assertEquals(result.stderr, 0, result.exitCode)
        return BACKUP_PATH
    }

    /** selfhost/restore.sh: capture the checkpoint, replace public with the dump in one transaction, then migrate. */
    private fun restore(postgres: PostgreSQLContainer<*>, backup: String) {
        postgres.createConnection("").use { connection ->
            connection.autoCommit = false
            connection.createStatement().use { it.execute(restoreResource("restore-checkpoint-capture.sql")) }
            connection.commit()
            connection.autoCommit = true
            connection.createStatement().use {
                it.execute("DROP SCHEMA public CASCADE; CREATE SCHEMA public AUTHORIZATION pg_database_owner; GRANT USAGE ON SCHEMA public TO PUBLIC")
            }
        }
        val replay = postgres.execInContainer("psql", "-X", "-q", "-v", "ON_ERROR_STOP=1", "--single-transaction",
            "-U", postgres.username, "-d", postgres.databaseName, "-f", backup)
        assertEquals(replay.stderr, 0, replay.exitCode)
        FlywayMigrationCommand.migrate(postgres.jdbcUrl, postgres.username, postgres.password)
    }

    private fun cloneDatabase(postgres: PostgreSQLContainer<*>, name: String): String {
        val server = postgres.jdbcUrl.substringBeforeLast('/')
        DriverManager.getConnection("$server/postgres", postgres.username, postgres.password).use { connection ->
            connection.createStatement().use { it.execute("CREATE DATABASE $name TEMPLATE ${postgres.databaseName}") }
        }
        return "$server/$name"
    }

    private fun assertCheckpointConsumed(postgres: PostgreSQLContainer<*>) {
        postgres.createConnection("").use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery("SELECT to_regnamespace('chronicle_restore_continuity') IS NOT NULL").use {
                    it.next(); assertFalse(it.getBoolean(1))
                }
            }
        }
    }

    private fun assertSameCollectionState(expected: Map<String, List<JsonNode>>, actual: Map<String, List<JsonNode>>) {
        assertEquals(expected.keys, actual.keys)
        expected.forEach { (part, rows) -> assertEquals(part, rows, actual.getValue(part)) }
    }

    /**
     * Everything the collection sources change: whole rows of the decision trail, receipts and data tables; the study's
     * setting; the ledger, issued_at included (a restored revision keeps the time it was issued); and the V11 count of
     * connectivity and health rows of iPhone-only participants.
     */
    private fun collectionState(jdbcUrl: String, postgres: PostgreSQLContainer<*>): Map<String, List<JsonNode>> =
        DriverManager.getConnection(jdbcUrl, postgres.username, postgres.password).use { connection ->
            fun rows(sql: String): List<JsonNode> = connection.createStatement().use { statement ->
                statement.executeQuery(sql).use { result ->
                    buildList { while (result.next()) add(mapper.readTree(result.getString(1))) }
                }
            }
            linkedMapOf(
                ACKNOWLEDGMENTS to rows("SELECT to_jsonb(row)::text FROM participant_collection_acknowledgment row ORDER BY id"),
                SETTINGS to rows("""
                    SELECT jsonb_build_object('study_id', study_id, 'DataCollection', settings -> 'DataCollection',
                        'modules', modules)::text FROM studies ORDER BY study_id
                """.trimIndent()),
                "data_collection_settings_revisions" to rows(
                    "SELECT to_jsonb(row)::text FROM data_collection_settings_revisions row ORDER BY study_id, settings_version"),
                "participant_form_access_codes" to rows("SELECT to_jsonb(row)::text FROM participant_form_access_codes row ORDER BY access_code_id"),
                "battery_telemetry" to rows("SELECT to_jsonb(row)::text FROM battery_telemetry row ORDER BY study_id, participant_id, sample_id"),
                "ios_battery" to rows("SELECT to_jsonb(row)::text FROM ios_battery row ORDER BY study_id, participant_id, record_id"),
                "connectivity_state_events" to rows(
                    "SELECT to_jsonb(row)::text FROM connectivity_state_events row ORDER BY study_id, participant_id, event_id"),
                "health_metrics" to rows("SELECT to_jsonb(row)::text FROM health_metrics row ORDER BY study_id, participant_id, event_id"),
                "iPhone-only rows left in place" to rows("""
                    SELECT jsonb_build_object(
                        'connectivity_state_events', (SELECT count(*) FROM connectivity_state_events event
                            WHERE (SELECT bool_and(device.device_type = 'Ios') FROM devices device
                                   WHERE device.study_id = event.study_id AND device.participant_id = event.participant_id)),
                        'health_metrics', (SELECT count(*) FROM health_metrics metric
                            WHERE (SELECT bool_and(device.device_type = 'Ios') FROM devices device
                                   WHERE device.study_id = metric.study_id AND device.participant_id = metric.participant_id))
                    )::text
                """.trimIndent()),
            ).also { state ->
                // Both sides hold the records the comparison is about, so equal states are not two empty ones.
                assertEquals(2, state.getValue("ios_battery").size)
                assertEquals("""{"health_metrics":1,"connectivity_state_events":1}""",
                    state.getValue("iPhone-only rows left in place").single().toString())
            }
        }

    private companion object {
        const val ACKNOWLEDGMENTS = "participant_collection_acknowledgment"
        const val SETTINGS = "studies.DataCollection"
        /** Inside the PostgreSQL container's own file system, removed with the container. */
        const val BACKUP_PATH = "/tmp/v10-backup.sql"
    }
}
