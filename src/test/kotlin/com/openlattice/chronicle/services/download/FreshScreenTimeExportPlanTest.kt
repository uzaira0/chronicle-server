package com.openlattice.chronicle.services.download

import com.geekbeast.mappers.mappers.ObjectMappers
import com.openlattice.chronicle.constants.CustomMediaType
import com.openlattice.chronicle.controllers.StudyController
import com.openlattice.chronicle.controllers.TestSecurityUtils
import com.openlattice.chronicle.services.delete.ParticipantPurgeService
import com.openlattice.chronicle.converters.PostgresDownloadCsvHttpMessageConverter
import com.openlattice.chronicle.converters.PostgresDownloadWrapper
import com.openlattice.chronicle.generated.ResearchExportContracts
import com.openlattice.chronicle.parseExportCsv
import com.openlattice.chronicle.notifications.StudyNotificationSettings
import com.openlattice.chronicle.services.studies.StudyComplianceService
import com.openlattice.chronicle.sources.SourceDeviceType
import com.openlattice.chronicle.study.StudySettingType
import com.openlattice.chronicle.storage.PinnedPlatformConnection
import com.openlattice.chronicle.storage.ScreenTimeUsageCaptures
import com.openlattice.chronicle.storage.StorageResolver
import com.openlattice.chronicle.storage.StreamingReadTransaction
import com.openlattice.chronicle.storage.withTransaction
import com.openlattice.chronicle.study.ParticipantDataType
import com.openlattice.chronicle.testing.executeFixture
import com.openlattice.chronicle.testing.queryFixture
import com.openlattice.chronicle.testing.updateFixture
import com.zaxxer.hikari.HikariDataSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNotNull
import org.junit.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.springframework.mock.http.MockHttpOutputMessage
import java.sql.Connection
import java.sql.Statement
import java.time.OffsetDateTime
import java.util.UUID

/** Run with src/test/docker/storage/run-fresh.sh on the encrypted PG19 schema. */
class FreshScreenTimeExportPlanTest {
    private val study = UUID.randomUUID()
    private val type = ParticipantDataType.IosScreenTime
    private data class Scope(
        val from: OffsetDateTime, val to: OffsetDateTime, val people: Set<String>, val rows: Int, val captures: Int,
    )
    private val start = OffsetDateTime.parse("2026-12-22T00:00:00Z")
    private val day = Scope(start, start.plusDays(1), emptySet(), 1320, 27775)
    private val month = Scope(start.withDayOfMonth(1), start.withDayOfMonth(1).plusMonths(1),
        setOf("plan-2", "plan-3"), 2 * 31 * 24 * 7, day.captures + 2 * (31 * 24 + 2) * 4 * 7)

    @Test fun wholeStudyDownloadReadsCapturesOnce() {
        val port = System.getenv("STORAGE_FRESH_PORT")
        assumeNotNull(port)
        HikariDataSource().use { pool ->
            pool.jdbcUrl = "jdbc:postgresql://127.0.0.1:${port.toInt()}/chronicle_fresh"
            pool.username = "fresh_owner"
            pool.password = System.getenv("POSTGRES_PASSWORD")
            pool.maximumPoolSize = 1
            pool.connection.use { db ->
                db.withTransaction(rollbackOnSuccess = true) {
                    // The planner can have statistics for the other studies only.
                    db.createStatement().use {
                        it.execute("ANALYZE streams, devices, studies, study_participants, sources, code_values, time_zones, builds")
                        seed(it)
                    }
                    PinnedPlatformConnection.pinning(pool, db) {
                        for (scope in listOf(day, month)) {
                            db.createStatement().use { addCaptures(it, scope) }
                            for (cost in listOf("1.1", "4")) {
                                db.createStatement().use { it.execute("SET LOCAL random_page_cost = $cost") }
                                checkPlan(db, scope, type)
                            }
                            checkPlan(db, scope, ParticipantDataType.IosScreenTime15Min)
                            checkCsv(PinnedPlatformConnection.resolve(pool), scope)
                        }
                        checkReceipts(db)
                        checkPreview(PinnedPlatformConnection.resolve(pool))
                        checkParticipants(db)
                        compareWithOriginal(db)
                    }
                }
            }
        }
    }

    // Three phones with six streams each.
    private fun seed(sql: Statement) {
        sql.executeFixture("""
            INSERT INTO studies (study_id, title) VALUES (?, 'Screen Time plan');
            WITH participants AS (
                INSERT INTO candidates (candidate_id) SELECT gen_random_uuid() FROM generate_series(1, 3)
                RETURNING candidate_id
            )
            INSERT INTO study_participants (study_id, participant_id, candidate_id, participation_status)
            SELECT ?, 'plan-' || row_number() OVER (), candidate_id, 'ENROLLED' FROM participants;
            INSERT INTO devices (study_id, participant_id, random_device_id, device_type, source_device)
            SELECT study_id, participant_id, gen_random_uuid(), 'Ios', '{}' FROM study_participants WHERE study_id = ?;
            INSERT INTO streams (study_id, study_key, participant_id, device_id, source_id)
            SELECT study_id, study_key, participant_id, device_id, source_id
            FROM devices JOIN studies USING (study_id) CROSS JOIN sources
            WHERE study_id = ? AND source_id BETWEEN 101 AND 106;
            INSERT INTO time_zones (name) VALUES ('Etc/UTC') ON CONFLICT DO NOTHING;
            INSERT INTO builds (platform, version, distribution, build_number) VALUES ('ios', '', '', '')
                ON CONFLICT DO NOTHING;
        """, study, study, study, study)
    }

    private fun addCaptures(sql: Statement, scope: Scope) {
        val apps = if (scope == day) 55 else 7
        val people = if (scope == day) "{plan-1}" else "{plan-2,plan-3}"
        // First phone: 505 hour snapshots split across 198 uploads. The other two phones
        // report every quarter for December plus one control hour beyond each range bound.
        val frames = if (scope == day) """
            SELECT n, ?::timestamptz + (n % 24) * interval '1 hour' AS hour_start,
                   ?::timestamptz + (n * 198 / 505) * interval '15 minutes' AS taken, n / 24 + 1 AS seconds
            FROM generate_series(0, 504) n
        """ else """
            SELECT n, ?::timestamptz + (n / 4 - 1) * interval '1 hour' AS hour_start,
                   ?::timestamptz + (n - 3) * interval '15 minutes' AS taken, 60 * (n % 4 + 1) AS seconds
            FROM generate_series(0, (31 * 24 + 2) * 4 - 1) n
        """
        sql.executeFixture("""
            RESET ROLE;
            INSERT INTO screen_time_items (stream_id, row_kind, app_name, bundle_identifier)
            SELECT stream_id, 1, 'App ' || n, 'org.example.' || n FROM streams CROSS JOIN generate_series(1, ?) n
            WHERE study_id = ? AND participant_id = ANY(?::text[]) AND source_id = 101;
        """, apps, study, people)

        val count = if (scope == day) day.captures else month.captures - day.captures
        assertEquals(count, sql.updateFixture("""
            WITH frames AS ($frames), receipts AS (
                INSERT INTO uploads (received_at, device_id, records_sent, records_stored, records_duplicate,
                    records_rejected, body_bytes, wire_bytes, family, outcome)
                SELECT taken, device_id, count(*) * ?, count(*) * ?, 0, 0, 0, 0, 3, 1
                FROM frames CROSS JOIN devices WHERE study_id = ? AND participant_id = ANY(?::text[])
                GROUP BY taken, device_id RETURNING upload_id, received_at, device_id
            )
            INSERT INTO ios_screen_time_captures (recorded_at, upload_id, record_id, stream_id, observation_start_at,
                observation_end_at, capture_sequence_generation, capture_sequence, zone_id, offset_seconds,
                build_id, screen_time_item_id, observation_start_offset_seconds, observation_end_offset_seconds,
                duration_seconds, recorded_ns, observation_start_ns, observation_end_ns, screen_time_updated_at,
                screen_time_updated_ns, screen_time_updated_offset_seconds)
            SELECT taken, upload_id,
                   (lpad(to_hex((extract(epoch FROM taken) * 1000)::bigint), 12, '0') ||
                    right(replace(uuidv7()::text, '-', ''), 20))::uuid,
                   stream_id, hour_start, hour_start + interval '1 hour', study_id,
                   row_number() OVER (PARTITION BY device_id ORDER BY n, screen_time_item_id),
                   zone_id, 0, build_id, screen_time_item_id, 0, 0, seconds, 0, 0, 0, taken, 0, 0
            FROM frames JOIN receipts ON received_at = taken
            JOIN streams USING (device_id) JOIN screen_time_items USING (stream_id)
            CROSS JOIN time_zones CROSS JOIN builds
            WHERE source_id = 101
              AND name = 'Etc/UTC' AND platform = 'ios' AND version = '' AND distribution = '' AND build_number = ''
        """, scope.from, if (scope == day) scope.to else scope.from, apps, apps, study, people))

        // Leave the small devices and streams tables without refreshed statistics, as in the slow plan.
        sql.executeFixture("""
            ANALYZE ios_screen_time_captures, screen_time_items, uploads;
            SELECT set_config('app.authorized_studies', ?, true);
            SET LOCAL app.is_admin = 'false';
            SET LOCAL ROLE chronicle_app;
        """, study)
        assertTrue(sql.queryFixture("SELECT row_security_active('public.ios_screen_time_captures'::regclass)") {
            it.next() && it.getBoolean(1)
        })
    }

    private fun checkReceipts(db: Connection) {
        // Make the month in scope regardless of the date on which this fixture runs.
        db.createStatement().use { sql ->
            sql.executeFixture("""
                RESET ROLE;
                UPDATE uploads SET received_at = now() WHERE device_id IN (SELECT device_id FROM devices WHERE study_id = ?);
                ANALYZE uploads;
                SET LOCAL ROLE chronicle_app;
            """, study)
        }
        val settings = mapOf(study to mapOf(StudySettingType.Notifications to StudyNotificationSettings("", "fixture")))
        val query = StudyComplianceService.recentResearchUploadsSql(SourceDeviceType.Ios, settings, modern = true)
        db.prepareStatement("SELECT * FROM ($query) receipts WHERE participant_id = ANY(?)").use { ps ->
            ps.queryTimeout = 20
            ps.setArray(1, db.createArrayOf("text", month.people.toTypedArray()))
            ps.executeQuery().use { rows ->
                val people = buildList { while (rows.next()) add(rows.getString("participant_id")) }
                assertEquals(month.people.sorted(), people.sorted())
            }
        }
    }

    private fun checkPreview(source: HikariDataSource) {
        val resolver = mock<StorageResolver>()
        whenever(resolver.getPlatformStorage()).thenReturn(source)
        val service = ParticipantPurgeService(resolver, mock(), mock(), mock())
        TestSecurityUtils.setupSecurityContext()
        try {
            val counts = service.previewPurge(study, "plan-2").assetCounts
            assertEquals((month.captures - day.captures) / 2L, counts.getValue("ios-screen-time-usage"))
        } finally {
            TestSecurityUtils.clearSecurityContext()
        }
    }

    private fun checkPage(page: Int, rows: java.sql.ResultSet) {
        if (page < 3) {
            assertTrue(rows.next())
            assertEquals("plan-${page + 1}", rows.getString("participant_id"))
            val expected = if (page == 0) day.captures else (month.captures - day.captures) / 2
            assertEquals(expected, rows.getInt("committed_rows"))
        }
        assertTrue(!rows.next())
    }

    private fun checkParticipants(db: Connection) {
        val started = System.nanoTime()
        db.prepareStatement(StudyController.MODERN_IOS_UPLOAD_STATUS_SQL).use { ps ->
            ps.queryTimeout = 20
            ps.setObject(1, study)
            ps.setInt(2, 1)
            for (page in 0..3) {
                ps.setInt(3, page)
                ps.executeQuery().use { checkPage(page, it) }
            }
        }
        println("Screen Time four dashboard pages ${(System.nanoTime()-started) / 1_000_000} ms")
        db.prepareStatement(ScreenTimeUsageCaptures.MODERN_CAPTURE_DAYS_SQL).use { ps ->
            ps.queryTimeout = 20
            ps.setString(1, study.toString())
            ps.executeQuery().use { rows ->
                val participants = buildSet { while (rows.next()) add(rows.getString("participant_id")) }
                assertEquals(setOf("plan-1", "plan-2", "plan-3"), participants)
            }
        }
    }

    private fun checkPlan(db: Connection, scope: Scope, export: ParticipantDataType) {
        StreamingReadTransaction.configure(db)
        val query = DataDownloadService.collectionDataSql(export, scope.people.isNotEmpty(), modern = true)
        val result = db.prepareStatement("EXPLAIN (ANALYZE, BUFFERS, TIMING OFF, FORMAT JSON) $query").use { ps ->
            ps.queryTimeout = 20
            val first = DataDownloadService.bindDownloadScope(ps, study, scope.people) + 1
            ScreenTimeUsageCaptures.bindModernRange(ps, first, scope.from, scope.to)
            ps.executeQuery().use { rows ->
                assertTrue(rows.next())
                ObjectMappers.getJsonMapper().readTree(rows.getString(1)).single()
            }
        }
        val plan = result.required("Plan")
        val capture = plan.findParents("Relation Name").single { it["Relation Name"].asText() == "ios_screen_time_captures" }
        val loops = capture.required("Actual Loops").asInt()
        val visited = loops * (capture.required("Actual Rows").asDouble() + capture.path("Rows Removed by Filter").asDouble())
        println("Screen Time SQL $export ${scope.from} to ${scope.to} ${result["Execution Time"]} ms, ${capture["Node Type"]} loops=$loops " +
            "rows=$visited, temp blocks read=${plan["Temp Read Blocks"]} written=${plan["Temp Written Blocks"]}")
        assertEquals(if (export == type) scope.rows else scope.rows * 4, plan.required("Actual Rows").asInt())
        // A join on device_id alone compares each capture to every upload of its phone.
        for (node in plan.findParents("Actual Loops")) {
            val rejected = node.path("Rows Removed by Join Filter").asLong() * node["Actual Loops"].asLong()
            assertTrue("excess join comparisons=$rejected", rejected <= 10L * scope.captures)
        }
        // An index probe per stream is fine. Repeated full scans or a probe per upload or label are not.
        assertTrue("capture loops=$loops", loops in 1..18)
        assertTrue("capture rows visited=$visited", visited <= scope.captures + loops)
    }

    private fun checkCsv(source: HikariDataSource, scope: Scope) {
        val resolver = mock<StorageResolver>()
        whenever(resolver.getPlatformStorage()).thenReturn(source)
        whenever(resolver.getPlatformReadStorage()).thenReturn(source)
        val downloads = DataDownloadService(resolver)
        val output = MockHttpOutputMessage()
        val csv = PostgresDownloadCsvHttpMessageConverter()
        val before = System.nanoTime()
        val rows = downloads.getParticipantsCollectionData(study, scope.people, type, scope.from, scope.to) as PostgresDownloadWrapper
        csv.write(rows, rows.javaClass, CustomMediaType.TEXT_CSV, output)
        val elapsed = (System.nanoTime() - before) / 1_000_000
        val body = output.bodyAsBytes
        val records = parseExportCsv(body.decodeToString())
        println("Screen Time CSV including database read $elapsed ms, ${body.size} bytes, ${records.size} rows")
        assertEquals(scope.rows, records.size)
        val byApp = records.groupBy { it.getValue("participant_id") to it.getValue("bundle_identifier") }
        val labels = if (scope == day) 1..55 else 1..7
        val participants = scope.people.ifEmpty { setOf("plan-1") }
        assertEquals(participants.flatMap { person -> labels.map { person to "org.example.$it" } }.toSet(), byApp.keys)
        // 21 complete cycles of the 24 hours, then one further revision of midnight.
        val expected = if (scope == day) (0L..23L).associate { start.plusHours(it) to if (it == 0L) 22 else 21 }
            else (0L until 31 * 24L).associate { scope.from.plusHours(it) to 240 }
        byApp.values.forEach { app ->
            assertEquals(expected, app.associate {
                OffsetDateTime.parse(it.getValue("observation_start")) to it.getValue("duration_seconds").toInt()
            })
        }

        val began = System.nanoTime()
        val intervals = downloads.getParticipantsCollectionData(study, scope.people,
            ParticipantDataType.IosScreenTime15Min, scope.from, scope.to, typed = true)
        var count = 0
        for (row in intervals) {
            assertTrue(row["participant_id"].toString() in participants)
            if (scope == month) {
                assertEquals("observed", row["status"])
                assertEquals(60, (row["observed_change_seconds"] as Number).toInt())
            }
            count++
        }
        assertEquals(scope.rows * 4, count)
        println("Screen Time quarters $count in ${(System.nanoTime() - began) / 1_000_000} ms")
    }

    // The fixture has stable labels and monotonically increasing source dates. On these rows
    // the former view and two-stage ranking must agree with the new query on every typed field.
    private fun compareWithOriginal(db: Connection) {
        db.createStatement().use { it.execute("""
            RESET ROLE;
            ANALYZE streams, devices, studies, study_participants, sources, code_values;
            SET LOCAL ROLE chronicle_app;
        """.trimIndent()) }
        val projection = ResearchExportContracts.projection(type)
        val columns = (projection.fields + projection.typedOnlyFields).joinToString { it.name }
        val window = """
            study_id, participant_id, random_device_id, row_kind, NULLIF(app_name, bundle_identifier),
            bundle_identifier, web_domain, category_name, observation_start_at, observation_start_ns,
            observation_end_at, observation_end_ns
        """.trimIndent()
        val clock = "recorded_at DESC, recorded_ns DESC, capture_order DESC"
        val current = DataDownloadService.collectionDataSql(type, filterParticipants = false, modern = true, typed = true)
        val comparison = """
            WITH candidates AS (
                SELECT *, row_number() OVER (PARTITION BY $window, capture_sequence_generation
                    ORDER BY capture_sequence DESC NULLS LAST, $clock) AS generation_rank
                FROM public.export_ios_screen_time_usage
                WHERE study_id = ? AND (observation_start_at, observation_start_ns) >= (?, ?)
                    AND (observation_start_at, observation_start_ns) < (?, ?)
            ), original AS MATERIALIZED (
                SELECT $columns FROM (
                    SELECT *, row_number() OVER (PARTITION BY $window ORDER BY $clock) AS capture_rank
                    FROM candidates WHERE generation_rank = 1
                ) ranked WHERE capture_rank = 1
            ), revised AS MATERIALIZED ($current)
            SELECT (SELECT count(*) FROM original),
                   (SELECT count(*) FROM (TABLE original EXCEPT ALL TABLE revised) missing),
                   (SELECT count(*) FROM (TABLE revised EXCEPT ALL TABLE original) extra)
        """.trimIndent()
        db.prepareStatement(comparison).use { ps ->
            ps.queryTimeout = 20
            for (offset in listOf(1, 6)) {
                ps.setObject(offset, study)
                ScreenTimeUsageCaptures.bindModernRange(ps, offset + 1, month.from, month.to)
            }
            ps.executeQuery().use { rows ->
                assertTrue(rows.next())
                println("Screen Time monthly EXCEPT ALL rows=${rows.getInt(1)} missing=${rows.getInt(2)} extra=${rows.getInt(3)}")
                assertEquals(day.rows + month.rows, rows.getInt(1))
                assertEquals(0, rows.getInt(2))
                assertEquals(0, rows.getInt(3))
            }
        }
    }
}
