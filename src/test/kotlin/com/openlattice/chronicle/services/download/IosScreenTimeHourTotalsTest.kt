package com.openlattice.chronicle.services.download

import com.openlattice.chronicle.contract.ChronicleContractTestSchema
import com.openlattice.chronicle.services.surveys.SurveysService
import com.openlattice.chronicle.storage.ChroniclePostgresTables
import com.openlattice.chronicle.study.ParticipantDataType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.BeforeClass
import org.junit.ClassRule
import org.junit.Test
import java.sql.DriverManager
import java.sql.SQLException
import java.time.OffsetDateTime
import java.util.UUID

/**
 * Record schema 2 of iOS Screen Time against the migrated schema: the device-hour and category-hour rows, their
 * CHECK constraints, their deltas in `screen_time_usage_deltas`, and the export columns.
 */
class IosScreenTimeHourTotalsTest {
    companion object {
        @ClassRule
        @JvmField
        val postgres = ChronicleContractTestSchema.legacyPostgresContainer("ios_screen_time_hour_totals")

        @BeforeClass
        @JvmStatic
        fun setUp() {
            ChronicleContractTestSchema.applyFrameworkSchemaAndMigrations(postgres)
        }

        private val HOUR = OffsetDateTime.parse("2026-06-24T10:00:00Z")
        private val DEVICE = UUID.fromString("22222222-2222-4222-8222-222222222222")
        private const val PARTICIPANT = "participant-1"
    }

    private val studyId = UUID.randomUUID()

    private data class Row(
        val kind: String,
        val capturedAt: OffsetDateTime,
        val seconds: Int,
        val app: String? = null,
        val bundle: String? = null,
        val category: String? = null,
        val firstPickupAt: OffsetDateTime? = null,
        val longestStart: OffsetDateTime? = null,
        val longestEnd: OffsetDateTime? = null,
        val pickupsWithoutApp: Int? = null,
        val updatedAt: OffsetDateTime? = null,
        val model: String? = null,
        val notifications: Int? = null,
        val pickups: Int? = null,
    )

    private fun connection() = DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password)

    private fun insert(row: Row) = connection().use { connection ->
        connection.prepareStatement(
            """
            INSERT INTO ios_screen_time_usage (study_id, participant_id, random_device_id, record_id, row_kind,
                captured_at, observation_start, observation_end, timezone, app_name, bundle_identifier, category_name,
                duration_seconds, notification_count, pickup_count, first_pickup_at, longest_activity_start,
                longest_activity_end, pickups_without_app_count, screen_time_updated_at, device_model)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'UTC', ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """.trimIndent(),
        ).use { ps ->
            var index = 0
            ps.setObject(++index, studyId)
            ps.setString(++index, PARTICIPANT)
            ps.setObject(++index, DEVICE)
            ps.setObject(++index, UUID.randomUUID())
            ps.setString(++index, row.kind)
            ps.setObject(++index, row.capturedAt)
            ps.setObject(++index, HOUR)
            ps.setObject(++index, HOUR.plusHours(1))
            ps.setString(++index, row.app)
            ps.setString(++index, row.bundle)
            ps.setString(++index, row.category)
            ps.setInt(++index, row.seconds)
            ps.setObject(++index, row.notifications)
            ps.setObject(++index, row.pickups)
            ps.setObject(++index, row.firstPickupAt)
            ps.setObject(++index, row.longestStart)
            ps.setObject(++index, row.longestEnd)
            ps.setObject(++index, row.pickupsWithoutApp)
            ps.setObject(++index, row.updatedAt)
            ps.setString(++index, row.model)
            ps.executeUpdate()
        }
    }

    private fun deviceHour(capturedAt: OffsetDateTime, seconds: Int, pickupsWithoutApp: Int) = Row(
        kind = "deviceHour", capturedAt = capturedAt, seconds = seconds,
        firstPickupAt = HOUR.plusMinutes(2), longestStart = HOUR.plusMinutes(5), longestEnd = HOUR.plusMinutes(12),
        pickupsWithoutApp = pickupsWithoutApp, updatedAt = capturedAt.minusMinutes(1), model = "iPhone",
    )

    private fun violation(row: Row): String = assertThrows(SQLException::class.java) { insert(row) }.sqlState

    @Test
    fun `the table refuses device-only values on other rows, negative counts and an inverted longest activity`() {
        val app = Row("application", HOUR.plusMinutes(30), 60, app = "Maps")
        assertEquals("23514", violation(app.copy(firstPickupAt = HOUR)))
        assertEquals("23514", violation(app.copy(pickupsWithoutApp = 0)))
        assertEquals("23514", violation(app.copy(longestStart = HOUR, longestEnd = HOUR.plusMinutes(1))))
        val device = deviceHour(HOUR.plusMinutes(30), 600, 1)
        assertEquals("23514", violation(device.copy(pickupsWithoutApp = -1)))
        assertEquals("23514", violation(device.copy(longestEnd = device.longestStart)))
        assertEquals("23514", violation(device.copy(longestEnd = HOUR)))
        assertEquals("23514", violation(device.copy(longestEnd = null)))
        insert(device)
        insert(app.copy(updatedAt = HOUR.plusMinutes(29), model = "iPad"))
    }

    private data class Delta(
        val kind: String,
        val entity: String,
        val usage: Double?,
        val pickupsWithoutApp: Int?,
        val pickupsWithoutAppDelta: Int?,
        val firstPickupAt: OffsetDateTime?,
        val longestStart: OffsetDateTime?,
        val longestEnd: OffsetDateTime?,
        val model: String?,
        val updatedAt: OffsetDateTime?,
    )

    private fun deltas(): List<Delta> = connection().use { connection ->
        connection.prepareStatement(
            """
            SELECT row_kind, entity_key, usage_delta_seconds, cumulative_pickups_without_app_count,
                   pickups_without_app_delta_count, first_pickup_at, longest_activity_start, longest_activity_end,
                   device_model, screen_time_updated_at
            FROM screen_time_usage_deltas WHERE study_id = ? ORDER BY row_kind, entity_key, interval_end_utc
            """.trimIndent(),
        ).use { ps ->
            ps.setObject(1, studyId)
            ps.executeQuery().use { rs ->
                generateSequence {
                    if (!rs.next()) return@generateSequence null
                    Delta(
                        rs.getString("row_kind"),
                        rs.getString("entity_key"),
                        (rs.getObject("usage_delta_seconds") as? Number)?.toDouble(),
                        rs.getObject("cumulative_pickups_without_app_count") as? Int,
                        rs.getObject("pickups_without_app_delta_count") as? Int,
                        rs.getObject("first_pickup_at", OffsetDateTime::class.java),
                        rs.getObject("longest_activity_start", OffsetDateTime::class.java),
                        rs.getObject("longest_activity_end", OffsetDateTime::class.java),
                        rs.getString("device_model"),
                        rs.getObject("screen_time_updated_at", OffsetDateTime::class.java),
                    )
                }.toList()
            }
        }
    }

    @Test
    fun `device and category hours get entity keys and deltas`() {
        insert(deviceHour(HOUR.plusMinutes(20), 600, 1))
        insert(deviceHour(HOUR.plusMinutes(40), 900, 3))
        insert(Row("categoryHour", HOUR.plusMinutes(20), 300, category = "Social", model = "iPhone"))
        insert(Row("categoryHour", HOUR.plusMinutes(40), 420, category = "Social", model = "iPhone"))
        insert(Row("categoryHour", HOUR.plusMinutes(40), 60, category = "Games", model = "iPhone"))
        insert(Row("application", HOUR.plusMinutes(40), 0, app = "Mail", bundle = "com.apple.mobilemail", notifications = 4, pickups = 1))

        val projected = deltas()
        assertEquals(
            listOf(
                "application" to "com.apple.mobilemail",
                "categoryHour" to "Games", "categoryHour" to "Social", "categoryHour" to "Social",
                "deviceHour" to "(device)", "deviceHour" to "(device)",
            ),
            projected.map { it.kind to it.entity },
        )
        assertEquals(listOf(0.0, 60.0, 300.0, 120.0, 600.0, 300.0), projected.map { it.usage })
        val device = projected.filter { it.kind == "deviceHour" }
        assertEquals(listOf(1, 3), device.map { it.pickupsWithoutApp })
        assertEquals(listOf(1, 2), device.map { it.pickupsWithoutAppDelta })
        device.forEach {
            assertEquals(HOUR.plusMinutes(2).toInstant(), it.firstPickupAt!!.toInstant())
            assertEquals(HOUR.plusMinutes(5).toInstant(), it.longestStart!!.toInstant())
            assertEquals(HOUR.plusMinutes(12).toInstant(), it.longestEnd!!.toInstant())
            assertEquals("iPhone", it.model)
        }
        assertEquals(HOUR.plusMinutes(39).toInstant(), device.last().updatedAt!!.toInstant())
        projected.filter { it.kind != "deviceHour" }.forEach {
            assertEquals(null, it.pickupsWithoutApp)
            assertEquals(null, it.pickupsWithoutAppDelta)
            assertEquals(null, it.firstPickupAt)
        }
    }

    @Test
    fun `the export carries the hour totals and every new column`() {
        insert(deviceHour(HOUR.plusMinutes(40), 900, 3))
        insert(Row("categoryHour", HOUR.plusMinutes(40), 420, category = "Social", model = "iPhone"))
        val sql = DataDownloadService.collectionDataSql(ParticipantDataType.IosScreenTime, filterParticipants = true)
        val exported = connection().use { connection ->
            connection.prepareStatement(sql).use { ps ->
                var index = DataDownloadService.bindDownloadScope(ps, studyId, setOf(PARTICIPANT))
                ps.setObject(++index, HOUR.minusDays(1))
                ps.setObject(++index, HOUR.plusDays(1))
                ps.executeQuery().use { rs ->
                    val columns = (1..rs.metaData.columnCount).map { rs.metaData.getColumnName(it) }
                    // The PG19 export adds the Screen Time selection columns (selection rows exist only there) before uploaded_at.
                    val legacy = ChroniclePostgresTables.IOS_SCREEN_TIME_USAGE.columns.map { it.name }
                    assertEquals(legacy - "uploaded_at" + listOf("selected_app_count", "selected_category_count",
                        "selected_web_domain_count", "selection_changed_at", "uploaded_at"), columns)
                    generateSequence {
                        if (rs.next()) rs.getString("row_kind") to listOf(
                            rs.getInt("duration_seconds"), rs.getObject("pickups_without_app_count"), rs.getString("device_model"),
                            rs.getString("category_name"),
                        ) else null
                    }.toMap()
                }
            }
        }
        assertEquals(
            mapOf(
                "deviceHour" to listOf(900, 3, "iPhone", null),
                "categoryHour" to listOf(420, null, "iPhone", "Social"),
            ),
            exported,
        )
        listOf(
            "first_pickup_at", "longest_activity_start", "longest_activity_end", "pickups_without_app_count",
            "screen_time_updated_at", "device_model",
        ).forEach { column ->
            assertEquals(column, true, ChroniclePostgresTables.IOS_SCREEN_TIME_USAGE.columns.any { it.name == column })
        }
    }

    /**
     * App versions before record schema 2 sent the bundle id as `app_name` when Apple gave no display name; later
     * versions send no `app_name` then. The phone re-reads the last day on every run, so after an update the same app
     * hour arrives under both labels. Both captures measure one cumulative total: the export keeps one row (the newest
     * capture) and the deltas continue one series instead of starting a second one from zero.
     */
    @Test
    fun `an app name equal to its bundle id is the same window entry as no app name`() {
        insert(Row("application", HOUR.plusMinutes(20), 300, app = "com.example.app", bundle = "com.example.app"))
        insert(Row("application", HOUR.plusMinutes(40), 500, bundle = "com.example.app"))

        assertEquals(listOf(300.0, 200.0), deltas().map { it.usage })
        val sql = DataDownloadService.collectionDataSql(ParticipantDataType.IosScreenTime, filterParticipants = true)
        val exported = connection().use { connection ->
            connection.prepareStatement(sql).use { ps ->
                var index = DataDownloadService.bindDownloadScope(ps, studyId, setOf(PARTICIPANT))
                ps.setObject(++index, HOUR.minusDays(1))
                ps.setObject(++index, HOUR.plusDays(1))
                ps.executeQuery().use { rs ->
                    generateSequence { if (rs.next()) rs.getString("app_name") to rs.getInt("duration_seconds") else null }.toList()
                }
            }
        }
        assertEquals(listOf(null to 500), exported)
    }

    @Test
    fun `survey app totals ignore device and category hours`() {
        insert(deviceHour(HOUR.plusMinutes(40), 900, 3))
        insert(Row("categoryHour", HOUR.plusMinutes(40), 420, category = "Social"))
        insert(Row("application", HOUR.plusMinutes(40), 300, app = "Instagram", category = "Social"))
        val totals = connection().use { connection ->
            connection.prepareStatement(SurveysService.GET_DEVICE_USAGE_IOS_SQL).use { statement ->
                statement.setObject(1, studyId)
                statement.setString(2, PARTICIPANT)
                statement.setObject(3, HOUR)
                statement.setObject(4, HOUR.plusHours(1))
                statement.executeQuery().use { rows ->
                    generateSequence {
                        if (rows.next()) rows.getString("category") to rows.getInt(SurveysService.TOTAL_USAGE_FIELD) else null
                    }.toList()
                }
            }
        }
        assertEquals(listOf("Social" to 300), totals)
    }
}
