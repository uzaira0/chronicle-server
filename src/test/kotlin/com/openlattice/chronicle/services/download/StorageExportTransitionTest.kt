package com.openlattice.chronicle.services.download

import com.fasterxml.jackson.databind.node.NullNode
import com.geekbeast.configuration.postgres.PostgresFlavor
import com.geekbeast.mappers.mappers.ObjectMappers
import com.geekbeast.postgres.streams.BasePostgresIterable
import com.geekbeast.postgres.streams.StatementHolder
import com.openlattice.chronicle.android.ChronicleUsageEvent
import com.openlattice.chronicle.constants.CustomMediaType
import com.openlattice.chronicle.converters.PostgresDownloadCsvHttpMessageConverter
import com.openlattice.chronicle.converters.PostgresDownloadJsonHttpMessageConverter
import com.openlattice.chronicle.converters.PostgresDownloadWrapper
import com.openlattice.chronicle.converters.TimeUseDiaryDownloadCsvHttpMessageConverter
import com.openlattice.chronicle.converters.TimeUseDiaryPostgresDownloadWrapper
import com.openlattice.chronicle.services.studies.CollectionUploadRequest
import com.openlattice.chronicle.services.surveys.SurveysService
import com.openlattice.chronicle.services.timeusediary.TimeUseDiaryService
import com.openlattice.chronicle.services.upload.StorageIngest
import com.openlattice.chronicle.services.upload.usageEvents
import com.openlattice.chronicle.testing.executeFixture
import com.openlattice.chronicle.timeusediary.TimeUseDiaryDownloadDataType
import com.openlattice.chronicle.storage.PinnedPlatformConnection
import com.openlattice.chronicle.storage.ScreenTimeUsageCaptures
import com.openlattice.chronicle.storage.ResolvedStorage
import com.openlattice.chronicle.storage.StorageResolver
import com.openlattice.chronicle.storage.StreamingReadTransaction
import com.openlattice.chronicle.study.ParticipantDataType
import com.zaxxer.hikari.HikariDataSource
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Assume.assumeNotNull
import org.junit.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.springframework.http.MediaType
import org.springframework.http.server.ServletServerHttpResponse
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.mock.http.MockHttpOutputMessage
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.sql.Connection
import java.sql.Statement
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID
import java.util.function.Supplier

/** Run with STORAGE_EXPORT_TEST=1 in the disposable populated transition. */
class StorageExportTransitionTest {
    // Server-made files have no V17 stored rows to compare. Exercise their legacy header-only contract below.
    private val storedTypes = ParticipantDataType.entries - setOf(
        ParticipantDataType.IosScreenTime15Min, ParticipantDataType.AndroidCombinedUsage, ParticipantDataType.AndroidOriginalChronicleUsage,
        ParticipantDataType.StudyDates, ParticipantDataType.EnrolledDevices, ParticipantDataType.DeviceSharing,
        ParticipantDataType.ParticipantHistory, ParticipantDataType.StudyTeamNotes, ParticipantDataType.ServerAvailability,
    )
    private val undatedSurveys = mutableMapOf<Boolean, ByteArray>()
    private val study = UUID.fromString("00000000-0000-4000-8000-000000000001")
    private val sessionStart = OffsetDateTime.parse("2026-01-01T01:04:59Z")
    private val first = OffsetDateTime.parse("2025-12-31T00:00Z")
    private val last = first.plusDays(3)
    private val openRanges = listOf(OffsetDateTime.MIN to last, first to OffsetDateTime.MAX,
        OffsetDateTime.MIN to OffsetDateTime.MAX)
    private val mapper = ObjectMappers.newJsonMapper()
    private val csv = PostgresDownloadCsvHttpMessageConverter()
    private val json = PostgresDownloadJsonHttpMessageConverter(mapper)

    @Test fun compareResearchDownloads() {
        val old = System.getenv("STORAGE_V17_PORT")
        val new = System.getenv("STORAGE_TARGET_PORT")
        assumeNotNull(old, new)
        val source = exports(old.toInt(), false)
        val target = exports(new.toInt(), true)
        checkOfflineBatteries(new.toInt(), source)
        assertArrayEquals(undatedSurveys.getValue(false), undatedSurveys.getValue(true))
        assertEquals(source.keys + "AndroidSensor.parquet", target.keys)
        for ((file, bytes) in source) {
            assertArrayEquals(file, expectedConverted[file] ?: bytes, target.getValue(file))
        }
        assertTrue(target.getValue("AndroidAppUsage.csv").decodeToString().contains("  Exact.Ö  "))

        // Publish only a fully checked synthetic pair. Never mix results with a previous run.
        System.getenv("STORAGE_EXPORT_DIR")?.let { directory ->
            val root = Path.of(directory)
            require(root.isAbsolute) { "STORAGE_EXPORT_DIR must be an absolute, new directory" }
            Files.createDirectory(root)
            Files.write(root.resolve("undated-survey.csv"), undatedSurveys.getValue(true), StandardOpenOption.CREATE_NEW)
            for ((layout, files) in mapOf("v17" to source, "pg19" to target)) {
                val output = Files.createDirectory(root.resolve(layout))
                files.forEach { (file, bytes) -> Files.write(output.resolve(file), bytes, StandardOpenOption.CREATE_NEW) }
                println("Captured ${files.size} synthetic $layout downloads")
            }
        }
    }

    private fun jsonBytes(rows: PostgresDownloadWrapper, expected: Int): ByteArray {
        val body = MockHttpOutputMessage()
        json.write(rows, rows.javaClass, MediaType.APPLICATION_JSON, body)
        val data = mapper.readTree(body.bodyAsBytes)
        assertTrue(data.isArray)
        assertEquals(expected, data.size())
        return body.bodyAsBytes
    }

    private fun csvBytes(rows: PostgresDownloadWrapper): ByteArray {
        val text = MockHttpOutputMessage()
        csv.write(rows, rows.javaClass, CustomMediaType.TEXT_CSV, text)
        return text.bodyAsBytes
    }

    // The offline owner may check the old download. The application role must still see only mapped rows.
    private fun checkOfflineBatteries(port: Int, source: Map<String, ByteArray>) = HikariDataSource().use { pool ->
        pool.jdbcUrl = "jdbc:postgresql://127.0.0.1:$port/chronicle_migration_test"
        pool.username = "testuser"
        pool.password = System.getenv("POSTGRES_PASSWORD")
        pool.maximumPoolSize = 1
        val downloads = DataDownloadService(mock<StorageResolver>())
        val type = ParticipantDataType.AndroidBattery
        fun rows(typed: Boolean): PostgresDownloadWrapper {
            val sql = "WITH battery_telemetry AS (TABLE chronicle_v17.reconciled_battery_telemetry) " +
                DataDownloadService.collectionDataSql(type, true, typed = typed)
            return downloads.collectionDownload(type, typed, StreamingReadTransaction(pool, sql, 2) { statement ->
                var index = DataDownloadService.bindDownloadScope(statement, study, setOf("fixture"))
                statement.setObject(++index, first)
                statement.setObject(++index, last)
            })
        }
        assertArrayEquals(source.getValue("$type.csv"), csvBytes(rows(false)))
        assertArrayEquals(source.getValue("$type.json"), jsonBytes(rows(false), 3))
        assertArrayEquals(source.getValue("$type.v2.json"), jsonBytes(rows(true), 3))
    }

    private fun exports(port: Int, modern: Boolean) = HikariDataSource().use { pool ->
        pool.jdbcUrl = "jdbc:postgresql://127.0.0.1:$port/chronicle_migration_test"
        pool.username = "testuser"
        pool.password = System.getenv("POSTGRES_PASSWORD")
        pool.maximumPoolSize = 1
        if (modern) checkInterruptedYaml(pool)
        pool.connection.use { connection -> rolledBackExports(pool, connection, modern) }
    }

    private fun rolledBackExports(pool: HikariDataSource, connection: Connection, modern: Boolean): Map<String, ByteArray> {
        connection.autoCommit = false
        try {
            return connection.createStatement().use { sql ->
                // The source remains an unmodified V17 database throughout conversion. Only this
                // rolled-back read needs V18's service_class and standby_bucket for the current reader.
                if (modern) markModernLayout(sql)
                else sql.execute(checkNotNull(javaClass.getResource("/db/migration/V18__separated_types.sql")).readText())
                sql.execute("SET LOCAL ROLE chronicle_app")
                sql.execute("SET LOCAL app.is_admin = 'false'")
                sql.executeFixture("SELECT set_config('app.authorized_studies', ?, true)", study)
                PinnedPlatformConnection.pinning(pool, connection) { pinnedExports(pool, sql, modern) }
            }
        } finally {
            connection.rollback()
        }
    }

    private fun markModernLayout(sql: Statement) {
        // This partial fixture holds two batteries. Restore aliases for the mapped rows
        // just as HistoricalMigration does before a fully resolved store accepts retries.
        sql.execute(checkNotNull(javaClass.getResource("/db/storage-transition/client-ids.sql")).readText())
        sql.execute("""
            CREATE TABLE public.chronicle_storage_history (baseline text PRIMARY KEY);
            INSERT INTO public.chronicle_storage_history VALUES ('pg19-1'), ('v17-converted'), ('v17-cutover-approved');
            GRANT SELECT (baseline) ON public.chronicle_storage_history TO chronicle_app;
        """.trimIndent())
    }

    private fun pinnedExports(pool: HikariDataSource, sql: Statement, modern: Boolean): Map<String, ByteArray> {
        val source = PinnedPlatformConnection.resolve(pool)
        val resolver = mock<StorageResolver>()
        whenever(resolver.getPlatformStorage()).thenReturn(source)
        whenever(resolver.getPlatformReadStorage()).thenReturn(source)
        whenever(resolver.resolveAndGetFlavor(study)).thenReturn(ResolvedStorage(PostgresFlavor.VANILLA, source))
        val repository = StoredDataRepository(resolver)
        val downloads = DataDownloadService(resolver)
        val result = linkedMapOf<String, ByteArray>()
        if (!modern) checkLegacyServerFiles(resolver)
        for (type in storedTypes) exportType(repository, downloads, type, modern, result)
        questionnaireAndDiaries(resolver, downloads, result)
        result["AndroidAppUsage.session.csv"] = usageSession(downloads)
        if (modern) {
            resendSession(sql)
            assertArrayEquals(result.getValue("AndroidAppUsage.session.csv"), usageSession(downloads))
        }
        if (modern) {
            parquet(downloads, result, "fixture")
            parquet(downloads, result, "filtered", filtered = true)
            parquet(downloads, result, "empty", "other")
            checkScreenTimeRevisions(sql, downloads)
        } else {
            assertThrows(SensorParquetUnavailable::class.java) { parquet(downloads, result, "fixture") }
        }
        checkUndatedSurvey(sql, downloads, modern)
        sql.execute("SET LOCAL app.authorized_studies = '00000000-0000-4000-8000-000000000099'")
        for (type in storedTypes) {
            val table = DataDownloadService.exportRows(type)
            assertFalse(type.name, repository.hasRows(study, table.table, table.eventStorage))
        }
        return result
    }

    private fun checkLegacyServerFiles(resolver: StorageResolver) {
        val scope = ServerMadeExports.Scope(study, setOf("fixture"), first, last, ZoneOffset.UTC)
        with(ServerMadeExports(resolver)) {
            assertTrue(combinedUsage(scope, typed = false).none())
            assertTrue(originalChronicleUsage(scope, inAppSectionsOn = true).none())
            assertTrue(studyDates(scope).none())
            assertTrue(enrolledDevices(scope, typed = false).none())
            assertTrue(deviceSharing(scope, typed = false).none())
            assertTrue(participantHistory(scope, typed = false).none())
            assertTrue(studyTeamNotes(scope, typed = false).none())
            assertTrue(serverAvailability(scope, typed = false).none())
        }
    }

    // Keep the source bytes for the offline comparison. Conversion adds the phone from record-seed.sql
    // to connection and settings rows, identifies samples and snapshots, and maps the iOS answer.
    private val expectedConverted = mutableMapOf<String, ByteArray>()

    private fun expectedConversion(type: ParticipantDataType, rows: PostgresDownloadWrapper, typed: Boolean) {
        val phone = "random_device_id" to "00000000-0000-4000-8000-000000000002"
        val changes = when (type) {
            ParticipantDataType.AndroidBattery -> listOf("trigger" to "SAMPLE")
            ParticipantDataType.AndroidSettingsHistory -> listOf(phone, "trigger" to "SNAPSHOT")
            ParticipantDataType.AndroidConnectionStatus -> listOf(phone)
            ParticipantDataType.IosSharedDeviceUse -> listOf("answer" to "Study Participant")
            else -> return
        }
        val old = if (type == ParticipantDataType.AndroidBattery) {
            listOf(rows.single { it["sample_id"] == "android battery / 3" })
        } else rows.toList()
        val updated = PostgresDownloadWrapper(old.map { row ->
            for ((field, _) in changes) {
                val previous = row.getValue(field)
                if (field == "answer") assertEquals("participant", previous)
                else if (typed) assertEquals(NullNode.instance, previous)
                else assertEquals("", previous)
            }
            row + changes
        }).withColumnAdvice(rows.columnAdvice)
        if (typed) expectedConverted["$type.v2.json"] = jsonBytes(updated, 1)
        else {
            expectedConverted["$type.csv"] = csvBytes(updated)
            expectedConverted["$type.json"] = jsonBytes(updated, 1)
        }
    }

    private fun exportType(
        repository: StoredDataRepository,
        downloads: DataDownloadService,
        type: ParticipantDataType,
        modern: Boolean,
        result: MutableMap<String, ByteArray>,
    ) {
        val rows = download(downloads, type, setOf("fixture"))
        val expected = when (type) {
            ParticipantDataType.AndroidSystemEvents, ParticipantDataType.AndroidInAppSections,
            ParticipantDataType.AndroidSharedDeviceUse, ParticipantDataType.AndroidNotifications,
            ParticipantDataType.IosChronicleDiagnostics -> 0
            ParticipantDataType.AndroidAppUsage -> 4
            ParticipantDataType.AndroidSensor -> 3
            ParticipantDataType.AndroidBattery -> if (modern) 1 else 3
            ParticipantDataType.AppUsageSurvey -> 2
            else -> 1
        }
        val table = DataDownloadService.exportRows(type)
        assertEquals(type.name, expected > 0, repository.hasRows(study, table.table, table.eventStorage))
        result["$type.json"] = jsonBytes(rows, expected)
        result["$type.csv"] = csvBytes(rows)
        val typed = download(downloads, type, setOf("fixture"), typed = true)
        result["$type.v2.json"] = jsonBytes(typed, expected)
        if (!modern) {
            expectedConversion(type, rows, typed = false)
            expectedConversion(type, typed, typed = true)
        }
        assertFalse(download(downloads, type, setOf("other")).iterator().hasNext())
        // The original usage download ends before the four additional session events.
        val count = if (type == ParticipantDataType.AndroidAppUsage) expected + 4 else expected
        val full = jsonBytes(download(downloads, type, setOf("fixture"), end = last), count)
        for ((from, to) in openRanges) {
            val open = download(downloads, type, setOf("fixture"), start = from, end = to)
            assertArrayEquals("$type $from..$to", full, jsonBytes(open, count))
        }
    }

    private fun parquet(
        downloads: DataDownloadService,
        result: MutableMap<String, ByteArray>,
        mode: String,
        participant: String = "fixture",
        filtered: Boolean = false,
    ) {
        val start = OffsetDateTime.parse("2026-01-01T01:00:00Z")
        val buffer = ByteArrayOutputStream()
        downloads.downloadSensorParquet(study, setOf(participant),
            if (filtered) start.plusNanos(10_000_000) else start,
            if (filtered) start.plusNanos(20_000_000) else start.plusSeconds(1),
            if (filtered) setOf("accelerometer") else null) { buffer }
        verifyParquet(buffer.toByteArray(), mode)
        if (mode == "fixture") result["AndroidSensor.parquet"] = buffer.toByteArray()
    }

    private fun questionnaireAndDiaries(
        resolver: StorageResolver, downloads: DataDownloadService, result: MutableMap<String, ByteArray>,
    ) {
        val responses = downloads.getQuestionnaireResponses(study,
            UUID.fromString("00000000-0000-4000-8000-000000000041")) as PostgresDownloadWrapper
        result["QuestionnaireResponses.json"] = jsonBytes(responses, 1)
        result["QuestionnaireResponses.csv"] = csvBytes(responses)
        val yaml = MockHttpOutputMessage()
        json.write(responses, responses.javaClass, CustomMediaType.TEXT_YAML, yaml)
        val answers = ObjectMappers.getYamlMapper().readTree(yaml.bodyAsBytes)
        assertEquals(mapper.readTree(result.getValue("QuestionnaireResponses.json")), answers)
        assertEquals("{Reading,Home}", answers[0]["response"].asText())
        result["QuestionnaireResponses.yaml"] = yaml.bodyAsBytes

        val source = resolver.getPlatformReadStorage()
        whenever(resolver.getPlatformReadStorage(PostgresFlavor.VANILLA)).thenReturn(source)
        val diaries = TimeUseDiaryService(resolver, mock(), mock())
        for (type in TimeUseDiaryDownloadDataType.entries) {
            val rows = diaries.getStudyTUDSubmissions(study, setOf("fixture"), type,
                first, last) as TimeUseDiaryPostgresDownloadWrapper
            val expected = rows.flatten()
            assertEquals(type.name, 1, expected.size)
            for ((from, to) in openRanges) {
                val open = diaries.getStudyTUDSubmissions(study, setOf("fixture"), type,
                    from, to) as TimeUseDiaryPostgresDownloadWrapper
                assertEquals("$type $from..$to", expected, open.flatten())
            }
            val output = MockHttpOutputMessage()
            TimeUseDiaryDownloadCsvHttpMessageConverter().write(rows, rows.javaClass, CustomMediaType.TEXT_CSV, output)
            result["TimeUseDiary_$type.csv"] = output.bodyAsBytes
        }
    }

    private fun checkUndatedSurvey(sql: Statement, downloads: DataDownloadService, modern: Boolean) {
        val table = if (modern) "app_usage_survey_answers" else "app_usage_survey"
        val event = if (modern) "event_at" else "event_timestamp"
        sql.execute("RESET ROLE")
        assertEquals(1, sql.executeUpdate("UPDATE public.$table SET survey_date = NULL " +
            "WHERE participant_id = 'fixture' AND $event = '2026-01-01 01:05:00+00'"))
        sql.execute("SET LOCAL ROLE chronicle_app")
        val start = OffsetDateTime.parse("2026-01-01T00:00Z")
        for (typed in listOf(false, true)) {
            fun rows(from: OffsetDateTime, to: OffsetDateTime) = downloads.getParticipantsAppUsageSurveyData(
                study, setOf("fixture"), from, to, ZoneOffset.UTC, typed,
            ) as PostgresDownloadWrapper
            val all = rows(OffsetDateTime.MIN, OffsetDateTime.MAX)
            val undated = mapper.readTree(jsonBytes(all, 2)).single { it["survey_date"].isNull }
            assertTrue(undated["answer_lag_seconds"].isNull)
            if (!typed) {
                val bytes = csvBytes(all)
                assertTrue(bytes.decodeToString().lines().any { it.endsWith(",,") })
                undatedSurveys[modern] = bytes
            }
            for ((from, to) in listOf(start to OffsetDateTime.MAX, OffsetDateTime.MIN to start.plusDays(1),
                    start to start.plusDays(1))) {
                assertEquals("2026-01-01", mapper.readTree(jsonBytes(rows(from, to), 1))[0]["survey_date"].asText())
            }
        }
    }

    private fun checkInterruptedYaml(pool: HikariDataSource) {
        pool.connection.use { db ->
            db.autoCommit = false
            val query = db.createStatement().apply { fetchSize = 1 }
            val rows = PostgresDownloadWrapper(BasePostgresIterable(Supplier {
                StatementHolder(db, query, query.executeQuery(
                    "SELECT repeat('x', 16384), 1 / (i - 4) FROM generate_series(1, 6) i"))
            }) { mapOf("response" to it.getString(1)) })
            val response = MockHttpServletResponse()
            // PostgresIterator logs the SQL state and translates a failed cursor fetch.
            assertThrows(NoSuchElementException::class.java) {
                json.write(rows, rows.javaClass, CustomMediaType.TEXT_YAML, ServletServerHttpResponse(response))
            }
            assertTrue(db.isClosed)
            assertTrue(query.isClosed)
            assertTrue(response.isCommitted)
            assertEquals(200, response.status)
            val prefix = response.contentAsString
            assertTrue(prefix.startsWith("[") && prefix.length > 8192 && !prefix.endsWith("]"))
            assertThrows(java.io.IOException::class.java) { ObjectMappers.getYamlMapper().readTree(prefix) }
        }
    }

    private fun resendSession(sql: Statement) {
        val phone = UUID.fromString("00000000-0000-4000-8000-000000000002")
        val request = CollectionUploadRequest(study, "fixture", phone, null, null)
        fun event(kind: String, code: Int, delay: Long, id: String) = ChronicleUsageEvent(
            "org.example", kind, code, sessionStart.plusSeconds(delay), "Etc/UTC",
            "Example", null, null, UUID.fromString(id), 2, false,
        )
        val retry = listOf(
            event("Activity Resumed", 1, 1, "019b7716-2a60-7000-8000-000000000001"),
            event("Activity Stopped", 23, 61, "019b7717-14c0-7000-8000-000000000002"),
        )
        val writer = StorageIngest(sql.connection, request, 300, 200)
        assertEquals(retry.map { it.clientEventId }.toSet(), writer.usageEvents(retry, retry.size))
        sql.executeQuery("""
            SELECT records_stored, records_duplicate FROM uploads WHERE family = 23 ORDER BY upload_id DESC LIMIT 1
        """).use { rows ->
            assertTrue(rows.next())
            assertEquals(0, rows.getInt(1))
            assertEquals(2, rows.getInt(2))
        }
    }

    /** Read the same seeded session on either side of conversion, including both screen transitions. */
    private fun usageSession(downloads: DataDownloadService): ByteArray {
        val rows = downloads.getParticipantsUsageEventsData(study, setOf("fixture"), sessionStart,
            sessionStart.plusSeconds(63)) as PostgresDownloadWrapper
        val events = rows.toList()
        assertEquals(listOf("Screen Interactive", "Activity Resumed", "Activity Stopped", "Screen Non-Interactive"),
            events.map { it["interaction_type"] })
        assertEquals(listOf(15, 1, 23, 16), events.map { it["event_type"] })
        assertEquals(listOf(0L, 1L, 61L, 62L).map(sessionStart::plusSeconds), events.map { it["event_timestamp"] })
        for (event in events.subList(1, 3)) {
            assertEquals("org.example", event["app_package_name"])
            assertFalse(event.containsKey("activity_class"))
            assertFalse(event.containsKey("username"))
        }
        return csvBytes(rows)
    }

    /** The converted row displays rounded V17 times. Live revisions display the floor of the same window. */
    private fun checkScreenTimeRevisions(sql: Statement, downloads: DataDownloadService) {
        val start = OffsetDateTime.parse("2026-01-01T01:00:00.123456789Z")
        val end = start.plusHours(1)
        fun rows(lower: OffsetDateTime, upper: OffsetDateTime) = downloads.getParticipantsCollectionData(
            study, setOf("fixture"), ParticipantDataType.IosScreenTime, lower, upper,
        ).toList()
        fun survey(lower: OffsetDateTime, upper: OffsetDateTime) =
            sql.connection.prepareStatement(SurveysService.MODERN_DEVICE_USAGE_IOS_SQL).use { ps ->
                ps.setObject(1, study)
                ps.setString(2, "fixture")
                ScreenTimeUsageCaptures.bindModernRange(ps, 3, lower, upper)
                ps.executeQuery().use { results -> buildList { while (results.next()) add(results.getInt(3)) } }
            }
        // At the last nanosecond of a UTC day V17 displayed midnight. Selection uses the exact
        // instant, so adjacent downloads together must contain the one historical observation.
        val midnight = OffsetDateTime.parse("2026-01-01T00:00:00Z")
        sql.execute("""
            RESET ROLE;
            UPDATE public.ios_screen_time_captures SET
                observation_start_at = '2025-12-31 23:59:59.999999Z', observation_start_ns = 999;
            SET LOCAL ROLE chronicle_app;
        """.trimIndent())
        val before = rows(midnight.minusDays(1), midnight)
        val after = rows(midnight, midnight.plusDays(1))
        assertEquals(midnight, before.single()["observation_start"])
        assertTrue(after.isEmpty())
        assertEquals(before + after, rows(midnight.minusDays(1), midnight.plusDays(1)))

        // Only the synthetic transaction changes the fixture. Execute all reads under the application role.
        sql.execute("""
            RESET ROLE;
            UPDATE public.ios_screen_time_captures SET
                observation_start_at = '2026-01-01 01:00:00.123456Z', observation_start_ns = 789,
                observation_end_at = '2026-01-01 02:00:00.123456Z', observation_end_ns = 789,
                recorded_ns = 789;
            DO $$
            DECLARE revision public.ios_screen_time_captures;
            BEGIN
                SELECT * INTO STRICT revision FROM public.ios_screen_time_captures;
                revision.record_id := (left(revision.record_id::text, 19) || right(uuidv7()::text, 17))::uuid;
                revision.duration_seconds := 201;
                revision.recorded_ns := 790;
                revision.capture_sequence_generation := gen_random_uuid();
                revision.capture_sequence := 1;
                INSERT INTO public.ios_screen_time_captures OVERRIDING USER VALUE SELECT revision.*;
            END $$;
            SET LOCAL ROLE chronicle_app;
        """.trimIndent())
        assertEquals(listOf(201), rows(OffsetDateTime.MIN, OffsetDateTime.MAX).map { it["duration_seconds"] })
        assertEquals(201, rows(start, start.plusNanos(1)).single()["duration_seconds"])
        assertTrue(rows(start.minusNanos(1), start).isEmpty())
        assertEquals(listOf(201), survey(end.minusNanos(1), end))
        assertTrue(survey(end, end.plusNanos(1)).isEmpty())

        // A later insertion with an earlier clock loses. Keep the winning historical row's display time.
        sql.execute("""
            RESET ROLE;
            UPDATE public.ios_screen_time_captures SET recorded_ns = 788 WHERE duration_seconds = 201;
            SET LOCAL ROLE chronicle_app;
        """.trimIndent())
        val historical = rows(start, end).single()
        assertEquals(137, historical["duration_seconds"])
        assertEquals("2026-01-01T01:00:00.123457Z", historical["observation_start"].toString())
        assertEquals(listOf(137), survey(start, end))

        // A shared microsecond floor can still describe distinct windows one nanosecond apart.
        sql.execute("""
            RESET ROLE;
            UPDATE public.ios_screen_time_captures SET observation_end_ns = 790 WHERE duration_seconds = 201;
            SET LOCAL ROLE chronicle_app;
        """.trimIndent())
        assertEquals(2, rows(start, end).size)
        assertEquals(listOf(338), survey(start, end.plusNanos(1)))
    }

    private fun download(
        service: DataDownloadService, type: ParticipantDataType, people: Set<String>, typed: Boolean = false,
        start: OffsetDateTime = first,
        end: OffsetDateTime = if (type == ParticipantDataType.AndroidAppUsage) sessionStart else last,
    ): PostgresDownloadWrapper {
        return when (type) {
            ParticipantDataType.AndroidAppUsage -> service.getParticipantsUsageEventsData(study, people, start, end, typed = typed)
            ParticipantDataType.AndroidChronicleDiagnostics ->
                service.getParticipantsUploadDiagnosticsData(study, people, start, end, ZoneOffset.UTC, typed)
            ParticipantDataType.AndroidSensor -> service.getParticipantsAndroidSensorData(study, people, start, end, typed = typed)
            ParticipantDataType.AppUsageSurvey -> service.getParticipantsAppUsageSurveyData(study, people, start, end, ZoneOffset.UTC, typed)
            else -> service.getParticipantsCollectionData(study, people, type, start, end, typed)
        } as PostgresDownloadWrapper
    }
}
