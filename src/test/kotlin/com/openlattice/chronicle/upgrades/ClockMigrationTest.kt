package com.openlattice.chronicle.upgrades

import com.openlattice.chronicle.contract.ChronicleContractTestSchema
import com.openlattice.chronicle.contract.seedEnrolledParticipant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.sql.Connection
import java.sql.Statement
import java.util.UUID

class ClockMigrationTest {
    @Test fun upgradingThePopulatedReleaseRetainsRawCapturesAndPendingUploads() {
        val schema = ChronicleContractTestSchema
        schema.legacyPostgresContainer("clock_migration").use { database ->
            database.start()
            database.createConnection("").use(schema::applyFrameworkBootstrap)
            FlywayMigrationService.baseConfiguration()
                .dataSource(database.jdbcUrl, database.username, database.password).target("1").load().migrate()
            database.createConnection("").use { connection -> connection.createStatement().use(::insertReleaseRows) }
            assertTrue(schema.migrate(database).success)
            database.createConnection("").use { connection -> connection.createStatement().use(::assertRowsSurvived) }
        }
    }

    /** Usage rows Android build 92 uploaded with a blank zone take the nearest recorded zone, else the study zone. */
    @Test fun blankUsageZonesTakeTheParticipantsNearestRecordedZoneElseTheStudyZone() {
        val schema = ChronicleContractTestSchema
        schema.legacyPostgresContainer("blank_zone_migration").use { database ->
            database.start()
            database.createConnection("").use(schema::applyFrameworkBootstrap)
            FlywayMigrationService.baseConfiguration()
                .dataSource(database.jdbcUrl, database.username, database.password).target("7").load().migrate()
            database.createConnection("").use { connection -> connection.createStatement().use(::insertBlankZoneRows) }
            assertTrue(schema.migrate(database).success)
            database.createConnection("").use { connection ->
                assertEquals(BLANK_ZONE_ROWS.map { (row, filled) -> row.copy(zone = filled) },
                    connection.createStatement().use(::storedZoneRows))
            }
        }
    }

    @Test fun upgradingV7DropsTheDisputeColumnsWithExistingReferences() = upgradeV7(populated = true)

    @Test fun upgradingV7DropsTheDisputeColumnsOnAnEmptyInstall() = upgradeV7(populated = false)

    private fun upgradeV7(populated: Boolean) {
        val schema = ChronicleContractTestSchema
        val study = UUID.randomUUID()
        val dispute = UUID.randomUUID()
        schema.legacyPostgresContainer("remove_clock_dispute").use { database ->
            database.start()
            database.createConnection("").use(schema::applyFrameworkBootstrap)
            FlywayMigrationService.baseConfiguration()
                .dataSource(database.jdbcUrl, database.username, database.password).target("7").load().migrate()
            if (populated) database.createConnection("").use { seedDisputeReferences(it, study, dispute) }
            assertTrue(schema.migrate(database).success)
            database.createConnection("").use { connection ->
                connection.createStatement().use { assertDisputeColumnsRemoved(it, study, populated) }
                if (populated) assertDisputeAuditSurvived(connection, study, dispute)
            }
        }
    }

    private fun seedDisputeReferences(connection: Connection, study: UUID, dispute: UUID) {
        connection.prepareStatement("INSERT INTO studies (study_id, title, capture_clock_dispute_event_id) VALUES (?, 'clock', ?)").use {
            it.setObject(1, study)
            it.setObject(2, dispute)
            assertEquals(1, it.executeUpdate())
        }
        seedEnrolledParticipant(connection, study, "clock-participant")
        connection.prepareStatement("UPDATE study_participants SET capture_clock_dispute_event_id = ? WHERE study_id = ?").use {
            it.setObject(1, dispute)
            it.setObject(2, study)
            assertEquals(1, it.executeUpdate())
        }
        connection.prepareStatement("""
            INSERT INTO audit (event_id, description, acl_key, id, principal_type,
                principal_id, audit_event_type, study_id, organization_id, data)
            VALUES (?, 'Fixture clock dispute', 'fixture', gen_random_uuid()::text, 'USER',
                'fixture', 'ARCHIVE_STUDY', ?, gen_random_uuid()::text, ?)
        """.trimIndent()).use {
            it.setObject(1, dispute)
            it.setString(2, study.toString())
            it.setString(3, DISPUTE_AUDIT_DATA)
            assertEquals(1, it.executeUpdate())
        }
    }

    private fun assertDisputeAuditSurvived(connection: Connection, study: UUID, dispute: UUID) {
        connection.prepareStatement("SELECT data FROM audit WHERE event_id = ? AND study_id = ?").use {
            it.setObject(1, dispute)
            it.setString(2, study.toString())
            it.executeQuery().use { rows ->
                assertTrue(rows.next())
                assertEquals(DISPUTE_AUDIT_DATA, rows.getString(1))
            }
        }
    }

    private fun assertDisputeColumnsRemoved(statement: Statement, study: UUID, populated: Boolean) {
        statement.executeQuery(
            "SELECT count(*) FROM information_schema.columns WHERE table_schema = 'public' " +
                "AND column_name = 'capture_clock_dispute_event_id'",
        ).use { rows ->
            check(rows.next())
            assertEquals(0, rows.getInt(1))
        }
        statement.executeQuery("SELECT count(*) FROM study_participants WHERE study_id = '$study'").use { rows ->
            check(rows.next())
            assertEquals(if (populated) 1 else 0, rows.getInt(1))
        }
    }

    private fun insertBlankZoneRows(statement: Statement) {
        statement.executeUpdate("""INSERT INTO studies (study_id, title, settings) VALUES
            ('$ZONED_STUDY', 'zoned', '{"TimeUseDiary": {"timeZone": "America/Bogota"}}'),
            ('$PLAIN_STUDY', 'plain', '{}')""")
        for ((row, _) in BLANK_ZONE_ROWS) statement.executeUpdate(usageRow(row))
    }

    private fun storedZoneRows(statement: Statement): List<ZoneRow> =
        statement.executeQuery("""SELECT study_id, participant_id, event_timestamp, timezone
            FROM chronicle_usage_events WHERE participant_id LIKE 'zone-%'
            ORDER BY participant_id, event_timestamp""").use { rows ->
            buildList {
                while (rows.next()) add(ZoneRow(rows.getString(1), rows.getString(2),
                    rows.getObject(3, java.time.OffsetDateTime::class.java).toInstant().toString(), rows.getString(4)))
            }
        }

    private data class ZoneRow(val study: String, val participant: String, val at: String, val zone: String)

    private fun usageRow(row: ZoneRow) = """INSERT INTO chronicle_usage_events
        (study_id, participant_id, app_package_name, interaction_type, event_type, event_timestamp, timezone,
         username, application_label, client_event_id) VALUES
        ('${row.study}', '${row.participant}', 'org.example', 'Move to Foreground', 1, '${row.at}', '${row.zone}', '',
         'Example', gen_random_uuid())"""

    private companion object {
        const val DISPUTE_AUDIT_DATA = """{"captureClockDisputed":true}"""
        const val ZONED_STUDY = "00000000-0000-4000-8000-0000000000a1"
        const val PLAIN_STUDY = "00000000-0000-4000-8000-0000000000a2"

        /** Each stored row and the zone it holds after the migration, in (participant, time) order. */
        val BLANK_ZONE_ROWS = listOf(
            ZoneRow(ZONED_STUDY, "zone-a", "2026-11-29T14:00:00Z", "America/Santiago") to "America/Santiago",
            ZoneRow(ZONED_STUDY, "zone-a", "2026-11-29T15:00:00Z", "") to "America/Santiago",
            ZoneRow(ZONED_STUDY, "zone-a", "2026-11-29T23:00:00Z", "") to "Pacific/Auckland",
            ZoneRow(ZONED_STUDY, "zone-a", "2026-11-30T00:00:00Z", "Pacific/Auckland") to "Pacific/Auckland",
            ZoneRow(ZONED_STUDY, "zone-b", "2026-11-29T15:00:00Z", "") to "America/Bogota",
            ZoneRow(ZONED_STUDY, "zone-c", "2026-11-29T15:00:00Z", "Asia/Tokyo") to "Asia/Tokyo",
            ZoneRow(PLAIN_STUDY, "zone-d", "2026-11-29T15:00:00Z", "") to "UTC",
        )
    }

    private fun insertReleaseRows(statement: Statement) {
        statement.executeUpdate("""INSERT INTO chronicle_usage_events
            (study_id, participant_id, app_package_name, interaction_type, event_type, event_timestamp, timezone,
             username, application_label, client_event_id) VALUES
            ('00000000-0000-4000-8000-000000000001', 'migration', 'org.example', 'Move to Foreground', 1,
             '2027-04-03T23:30:00-04:00', 'America/Santiago', '', 'Example', gen_random_uuid())""")
        statement.executeUpdate("""INSERT INTO ios_screen_time_usage
            (study_id, participant_id, random_device_id, record_id, row_kind, captured_at, observation_start,
             observation_end, timezone, app_name, duration_seconds)
            VALUES (gen_random_uuid(), 'migration', gen_random_uuid(), gen_random_uuid(), 'application',
             '2027-04-03T23:30:00-03:00', '2027-04-03T23:00:00-03:00', '2027-04-03T23:00:00-04:00',
             'America/Santiago', 'Example', 60)""")
        statement.executeUpdate("""INSERT INTO upload_buffer
            (study_id, participant_id, data, uploaded_at, upload_type, random_device_id)
            VALUES (gen_random_uuid(), 'migration', '[]', '2027-04-03T23:30:00-03:00', 'Android', gen_random_uuid())""")
    }

    private fun assertRowsSurvived(statement: Statement) {
        val checks = listOf(
            "SELECT count(*) FROM chronicle_usage_events WHERE participant_id = 'migration' AND event_timestamp = '2027-04-04T03:30Z'",
            "SELECT count(*) FROM ios_screen_time_usage WHERE participant_id = 'migration' AND capture_order > 0 AND duration_seconds = 60",
            "SELECT count(*) FROM upload_buffer WHERE participant_id = 'migration' AND enqueue_order > 0 AND uploaded_at = '2027-04-04T02:30Z'",
        )
        for (sql in checks) statement.executeQuery(sql).use { rows ->
            assertTrue(rows.next())
            assertEquals(sql, 1L, rows.getLong(1))
        }
        statement.executeQuery("""SELECT table_name, column_name FROM information_schema.columns
            WHERE table_schema = 'public' AND data_type = 'timestamp without time zone'
            AND table_name IN ('chronicle_usage_events', 'ios_screen_time_usage', 'upload_buffer',
                'android_sensor_data', 'android_health_metrics', 'time_use_diary_submissions')""").use { rows ->
            val naive = buildList { while (rows.next()) add(rows.getString(1) + "." + rows.getString(2)) }
            assertEquals(emptyList<String>(), naive)
        }
    }
}
