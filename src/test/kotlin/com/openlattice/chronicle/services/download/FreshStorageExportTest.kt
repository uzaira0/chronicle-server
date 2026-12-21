package com.openlattice.chronicle.services.download

import com.openlattice.chronicle.testing.updateFixture
import com.geekbeast.configuration.postgres.PostgresFlavor
import com.geekbeast.mappers.mappers.ObjectMappers
import com.openlattice.chronicle.android.ChronicleUsageEvent
import com.openlattice.chronicle.collection.AndroidInAppSection
import com.openlattice.chronicle.collection.AndroidSharedDeviceUseAnswer
import com.openlattice.chronicle.constants.CustomMediaType
import com.openlattice.chronicle.converters.PostgresDownloadCsvHttpMessageConverter
import com.openlattice.chronicle.converters.PostgresDownloadJsonHttpMessageConverter
import com.openlattice.chronicle.converters.PostgresDownloadWrapper
import com.openlattice.chronicle.services.studies.CollectionUploadRequest
import com.openlattice.chronicle.services.surveys.AppUsageAnswerRow
import com.openlattice.chronicle.services.surveys.AppUsageSurveyStore
import com.openlattice.chronicle.services.surveys.ListedApp
import com.openlattice.chronicle.services.upload.StorageIngest
import com.openlattice.chronicle.services.upload.UploadRowRejectedException
import com.openlattice.chronicle.services.upload.androidInAppSection
import com.openlattice.chronicle.services.upload.androidSharedDeviceUse
import com.openlattice.chronicle.services.upload.usageEvents
import com.openlattice.chronicle.services.webhooks.WebhookService
import com.openlattice.chronicle.services.webhooks.withStoredSubmission
import com.openlattice.chronicle.study.ParticipantDataType
import com.openlattice.chronicle.study.SharedDeviceUseAnswer
import com.openlattice.chronicle.storage.PinnedPlatformConnection
import com.openlattice.chronicle.storage.ResolvedStorage
import com.openlattice.chronicle.storage.StorageResolver
import com.zaxxer.hikari.HikariDataSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNotNull
import org.junit.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.springframework.http.MediaType
import org.springframework.mock.http.MockHttpOutputMessage
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.sql.Connection
import java.sql.Statement
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID

/** run-fresh.sh supplies the visible study from fresh.sql. Set STORAGE_EXPORT_DIR to capture browser inputs. */
class FreshStorageExportTest {
    private val study = UUID.fromString("00000000-0000-4000-8000-000000000001")
    private val phone = UUID.fromString("00000000-0000-4000-8000-000000000002")
    private val start = OffsetDateTime.parse("2026-01-01T01:00:00Z")
    private val session = start.plusSeconds(299)

    @Test fun exportPreprocessingInputs() {
        val port = System.getenv("STORAGE_FRESH_PORT")
        assumeNotNull(port)
        HikariDataSource().use { pool ->
            pool.jdbcUrl = "jdbc:postgresql://127.0.0.1:${port.toInt()}/chronicle_fresh"
            pool.username = "fresh_owner"
            pool.password = System.getenv("POSTGRES_PASSWORD")
            pool.maximumPoolSize = 1
            pool.connection.use { db -> rolledBack(pool, db) }
        }
    }

    private fun rolledBack(pool: HikariDataSource, db: Connection) {
        db.autoCommit = false
        try {
            db.createStatement().use { sql -> exercise(pool, db, sql) }
        } finally {
            db.rollback()
        }
    }

    private fun exercise(pool: HikariDataSource, db: Connection, sql: Statement) {
        PinnedPlatformConnection.pinning(pool, db) {
            val source = PinnedPlatformConnection.resolve(pool)
            val resolver = mock<StorageResolver>()
            whenever(resolver.getPlatformStorage()).thenReturn(source)
            whenever(resolver.getPlatformReadStorage()).thenReturn(source)
            whenever(resolver.resolveAndGetFlavor(study)).thenReturn(ResolvedStorage(PostgresFlavor.VANILLA, source))
            upload(sql, resolver)
            download(sql, DataDownloadService(resolver), ServerMadeExports(resolver))
        }
    }

    private fun upload(sql: Statement, resolver: StorageResolver) {
        sql.execute("""
            WITH candidate AS (INSERT INTO candidates (candidate_id) VALUES (gen_random_uuid()) RETURNING candidate_id)
            INSERT INTO study_participants (study_id, participant_id, candidate_id, participation_status)
            SELECT '$study', 'fixture', candidate_id, 'ENROLLED' FROM candidate;
            INSERT INTO devices (study_id, participant_id, random_device_id, device_type, source_device)
            VALUES ('$study', 'fixture', '$phone', 'Android', '{}');
            SET LOCAL app.authorized_studies = '$study';
            SET LOCAL app.is_admin = 'false';
            SET LOCAL ROLE chronicle_app;
        """)
        val request = CollectionUploadRequest(study, "fixture", phone, null, null)
        val events = fixtureEvents()
        rejectInvalidZones(sql, request, events)
        exerciseOutbox(sql, resolver, request, events)
        events.forEach {
            val writer = StorageIngest(sql.connection, request, 300, 200)
            assertEquals(setOf(it.clientEventId), writer.usageEvents(listOf(it), 1))
        }
        fixReceiptClocks(sql, events.size)
        // Original Chronicle uploads all usage-log rows. Sections join by the original event IDs.
        val writer = StorageIngest(sql.connection, request, 300, 200)
        val sections = events.slice(5..6).map {
            AndroidInAppSection(requireNotNull(it.clientEventId), it.appPackageName, it.eventType,
                it.timestamp, it.timezone, "org.example.MainActivity")
        }
        assertEquals(2, writer.androidInAppSection(sections))
        val answer = AndroidSharedDeviceUseAnswer(UUID.fromString("00000000-0000-4000-8000-000000000059"),
            session.minusMinutes(1), session, SharedDeviceUseAnswer.SOMEONE_ELSE, session, session.plusMinutes(30), "Etc/UTC")
        assertEquals(1, writer.androidSharedDeviceUse(listOf(answer)))
        val app = ListedApp("org.example", "Example", emptyList())
        val answers = listOf(start, start.plusMinutes(5)).map { AppUsageAnswerRow(app, it.toInstant(), listOf("fixture")) }
        assertTrue(AppUsageSurveyStore(resolver).insert(sql.connection, study, "fixture", start.toLocalDate(),
            ZoneId.of("Etc/UTC"), start.plusDays(1).plusHours(1), answers))
    }

    // Fresh uploads require distinct UUIDs and an explicit reread flag even for the tied events.
    private fun event(clientId: String, delay: Long, kind: String, code: Int, label: String = "Example",
        screen: Boolean = false, uncertain: Boolean = false,
    ) = ChronicleUsageEvent(
        if (screen) "android" else "org.example", kind, code, start.plusSeconds(delay),
        "Etc/UTC", if (screen) "Android System" else label, null, null, UUID.fromString(clientId), 2, uncertain,
    )

    private fun fixtureEvents(): List<ChronicleUsageEvent> = listOf(
        event("00000000-0000-4000-8000-000000000017", 0, "Activity Resumed", 1),
        event("00000000-0000-4000-8000-000000000018", 0, "Activity Resumed", 1),
        event("00000000-0000-4000-8000-000000000016", 0, "Legacy label", 987, label = "  Exact.Ö  "),
        event("00000000-0000-4000-8000-000000000015", 0, "Activity Paused", 2, uncertain = true),
        event("00000000-0000-4000-8000-000000000051", 299, "Screen Interactive", 15, screen = true),
        event("019b7716-2a60-7000-8000-000000000001", 300, "Activity Resumed", 1),
        event("019b7717-14c0-7000-8000-000000000002", 360, "Activity Stopped", 23),
        event("00000000-0000-4000-8000-000000000054", 361, "Screen Non-Interactive", 16, screen = true),
        // Keep additional zone evidence outside both preprocessing CSV windows.
        event("00000000-0000-4000-8000-000000000055", 362, "Screen Interactive", 15, screen = true).copy(timezone = ""),
        event("00000000-0000-4000-8000-000000000056", 363, "Activity Resumed", 1)
            .copy(timezone = "Europe/Berlin", timezoneProvenance = "observed_change_log"),
        event("00000000-0000-4000-8000-000000000057", 364, "Activity Paused", 2)
            .copy(timezone = "Europe/London", timezoneProvenance = "reported_at_read"),
    )

    private fun rejectInvalidZones(sql: Statement, request: CollectionUploadRequest, events: List<ChronicleUsageEvent>) {
        val observed = events.single { it.timezoneProvenance == "observed_change_log" }
        for (invalid in listOf(observed.copy(timezone = ""), observed.copy(timezone = "x".repeat(101)),
            observed.copy(timezoneProvenance = "unknown"), observed.copy(timezoneProvenance = "invalid"))) {
            assertThrows(UploadRowRejectedException::class.java) {
                StorageIngest(sql.connection, request, 300, 200).usageEvents(listOf(invalid), 1)
            }
        }
    }

    /** Exercise the outbox in the pinned transaction, then restore the export fixture's upload order. */
    private fun exerciseOutbox(
        sql: Statement,
        resolver: StorageResolver,
        request: CollectionUploadRequest,
        events: List<ChronicleUsageEvent>,
    ) {
        val beforeRetry = sql.connection.setSavepoint()
        val hook = UUID.randomUUID()
        sql.execute("""
            INSERT INTO webhook_registrations (webhook_id, study_id, url, event_types, created_by)
            VALUES ('$hook', '$study', 'https://example.invalid', ARRAY['DATA_SUBMITTED'], 'fixture')
        """)
        val webhooks = WebhookService(resolver, mock(), mock())
        fun submit(batch: List<ChronicleUsageEvent>, expectedCounts: List<Int>) {
            val writer = StorageIngest(sql.connection, request, 300, 200)
            val ids = writer.usageEvents(batch, batch.size)
            assertEquals(batch.map { it.clientEventId }.toSet(), ids)
            assertEquals(batch.size, webhooks.withStoredSubmission(writer, study, "fixture",
                ParticipantDataType.AndroidAppUsage) { ids.size })
            sql.executeQuery("""
                SELECT (payload->'data'->>'recordCount')::int AS n
                  FROM webhook_deliveries WHERE webhook_id = '$hook' ORDER BY n
            """).use { rows ->
                assertEquals(expectedCounts, buildList { while (rows.next()) add(rows.getInt(1)) })
            }
        }
        submit(events.take(2), listOf(2))
        submit(events.take(2), listOf(2))
        submit(events.drop(1).take(2), listOf(1, 2))
        sql.connection.rollback(beforeRetry)
    }

    /** StorageIngest uses now(). Fix only this device's receipt clocks to make downloads reproducible. */
    private fun fixReceiptClocks(sql: Statement, expected: Int) {
        sql.execute("RESET ROLE")
        assertEquals(expected, sql.executeUpdate("""
            WITH receipts AS (
                SELECT upload_id, row_number() OVER (ORDER BY upload_id) - 1 AS n
                FROM uploads JOIN devices USING (device_id) WHERE study_id = '$study' AND random_device_id = '$phone'
            )
            UPDATE uploads SET received_at = timestamptz '2026-01-01 02:00:00+00' + n * interval '1 second'
            FROM receipts WHERE receipts.upload_id = uploads.upload_id
        """))
        sql.execute("SET LOCAL ROLE chronicle_app")
    }

    private fun download(sql: Statement, downloads: DataDownloadService, exports: ServerMadeExports) {
        val people = setOf("fixture")
        fun usage(from: OffsetDateTime, to: OffsetDateTime) =
            downloads.getParticipantsUsageEventsData(study, people, from, to) as PostgresDownloadWrapper
        fun survey(from: OffsetDateTime, to: OffsetDateTime) =
            downloads.getParticipantsAppUsageSurveyData(study, people, from, to, ZoneOffset.UTC) as PostgresDownloadWrapper
        fun csv(rows: PostgresDownloadWrapper): ByteArray {
            val output = MockHttpOutputMessage()
            PostgresDownloadCsvHttpMessageConverter().write(rows, rows.javaClass, CustomMediaType.TEXT_CSV, output)
            return output.bodyAsBytes
        }
        val typed = downloads.getParticipantsUsageEventsData(study, people, session.plusSeconds(62),
            session.plusSeconds(64), typed = true) as PostgresDownloadWrapper
        val mapper = ObjectMappers.newJsonMapper()
        val body = MockHttpOutputMessage()
        PostgresDownloadJsonHttpMessageConverter(mapper).write(typed, typed.javaClass, MediaType.APPLICATION_JSON, body)
        val rows = mapper.readTree(body.bodyAsBytes)
        assertEquals(listOf("Etc/UTC" to "reported_at_read", "" to "unknown"),
            rows.map { it.required("timezone").asText() to it.required("timezone_provenance").asText() })

        val explicit = downloads.getParticipantsUsageEventsData(study, people, session.plusSeconds(64),
            session.plusSeconds(66), typed = true) as PostgresDownloadWrapper
        assertEquals(listOf("Europe/Berlin" to "observed_change_log", "Europe/London" to "reported_at_read"),
            explicit.map { it["timezone"] to it["timezone_provenance"] })

        val tied = usage(start, session)
        val active = usage(session, session.plusSeconds(63))
        assertEquals(listOf(2, 987, 1, 1), tied.map { it["event_type"] })
        assertEquals(listOf(15, 1, 23, 16), active.map { it["event_type"] })
        val dated = survey(start.minusHours(1), start.plusDays(1))
        assertEquals(2, dated.count())
        val answers = csv(dated)
        assertEquals(1, sql.updateFixture("""
            UPDATE app_usage_survey_answers SET survey_date = NULL
            WHERE study_id = ? AND participant_id = 'fixture' AND event_at = '2026-01-01 01:05:00+00'
        """, study))
        assertEquals(1, dated.count())
        val all = survey(OffsetDateTime.MIN, OffsetDateTime.MAX)
        assertEquals(2, all.count())
        val undated = csv(all)
        assertTrue(undated.decodeToString().trimEnd().endsWith(",,"))
        System.getenv("STORAGE_EXPORT_DIR")?.let {
            val root = Path.of(it)
            require(root.isAbsolute) { "STORAGE_EXPORT_DIR must be an absolute, new directory" }
            Files.createDirectory(root)
            Files.write(root.resolve("zone-evidence.json"), body.bodyAsBytes, CREATE_NEW)
            val pg = Files.createDirectory(root.resolve("pg19"))
            Files.write(pg.resolve("AndroidAppUsage.csv"), csv(tied), CREATE_NEW)
            val scope = ServerMadeExports.Scope(study, people, start, session, ZoneOffset.UTC)
            for ((suffix, window) in listOf("" to scope, ".session" to scope.copy(start = session, end = session.plusSeconds(63)))) {
                val combined = exports.combinedUsage(window, typed = false) as PostgresDownloadWrapper
                val original = exports.originalChronicleUsage(window, inAppSectionsOn = true) as PostgresDownloadWrapper
                assertEquals(4, combined.count())
                assertEquals(4, original.count())
                Files.write(pg.resolve("AndroidCombinedUsage$suffix.csv"), csv(combined), CREATE_NEW)
                Files.write(pg.resolve("AndroidOriginalChronicleUsage$suffix.csv"), csv(original), CREATE_NEW)
            }
            Files.write(pg.resolve("AppUsageSurvey.csv"), answers, CREATE_NEW)
            Files.write(root.resolve("undated-survey.csv"), undated, CREATE_NEW)
        }
    }
}
