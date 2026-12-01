package com.openlattice.chronicle.upgrades

import com.openlattice.chronicle.contract.ChronicleContractTestSchema
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ClockMigrationTest {
    @Test fun upgradingThePopulatedReleaseRetainsRawCapturesAndPendingUploads() {
        val schema = ChronicleContractTestSchema
        schema.prodPostgresContainer("clock_migration").use { database ->
            database.start()
            database.createConnection("").use(schema::applyFrameworkSchema)
            FlywayMigrationService.baseConfiguration()
                .dataSource(database.jdbcUrl, database.username, database.password).target("1").load().migrate()
            database.createConnection("").use { connection ->
                connection.createStatement().use { statement ->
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
            }
            assertTrue(schema.migrate(database).success)
            database.createConnection("").use { connection ->
                connection.createStatement().use { statement ->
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
        }
    }
}
