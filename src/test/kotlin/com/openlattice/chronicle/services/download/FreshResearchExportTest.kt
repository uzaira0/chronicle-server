package com.openlattice.chronicle.services.download

import com.fasterxml.jackson.databind.node.ObjectNode
import com.geekbeast.configuration.postgres.PostgresFlavor
import com.geekbeast.mappers.mappers.ObjectMappers
import com.openlattice.chronicle.android.AndroidDeviceSensorAvailability
import com.openlattice.chronicle.android.AndroidSensorSample
import com.openlattice.chronicle.android.AndroidSensorType
import com.openlattice.chronicle.android.ChronicleUsageEvent
import com.openlattice.chronicle.collection.AndroidActivityRecognitionEvent
import com.openlattice.chronicle.collection.AndroidAppNetworkUsageEvent
import com.openlattice.chronicle.collection.AndroidAudioActivityEvent
import com.openlattice.chronicle.collection.AndroidAudioContentEvent
import com.openlattice.chronicle.collection.AndroidConnectivityStateEvent
import com.openlattice.chronicle.collection.AndroidDeviceSettingsEvent
import com.openlattice.chronicle.collection.AndroidHealthMetricEvent
import com.openlattice.chronicle.collection.AndroidInteractionEvent
import com.openlattice.chronicle.collection.AndroidNotificationActivityEvent
import com.openlattice.chronicle.collection.AndroidSleepEvent
import com.openlattice.chronicle.collection.AndroidUploadDiagnosticEvent
import com.openlattice.chronicle.collection.AudioEventType
import com.openlattice.chronicle.collection.BatteryChargingState
import com.openlattice.chronicle.collection.BatteryHealth
import com.openlattice.chronicle.collection.BatteryPlugType
import com.openlattice.chronicle.collection.BatterySample
import com.openlattice.chronicle.collection.ConnectivityEventType
import com.openlattice.chronicle.collection.DetectedActivityType
import com.openlattice.chronicle.collection.HealthMetricType
import com.openlattice.chronicle.collection.InteractionEventType
import com.openlattice.chronicle.collection.IosBatteryEvent
import com.openlattice.chronicle.collection.IosBatteryState
import com.openlattice.chronicle.collection.IosMotionActivitySample
import com.openlattice.chronicle.collection.IosMotionConfidence
import com.openlattice.chronicle.collection.IosNetworkInterface
import com.openlattice.chronicle.collection.IosNetworkPathEvent
import com.openlattice.chronicle.collection.IosNetworkPathStatus
import com.openlattice.chronicle.collection.IosObservation
import com.openlattice.chronicle.collection.IosPedometerBin
import com.openlattice.chronicle.collection.IosScreenState
import com.openlattice.chronicle.collection.IosScreenStateEvent
import com.openlattice.chronicle.collection.IosScreenStateKind
import com.openlattice.chronicle.collection.IosSoundClassificationWindow
import com.openlattice.chronicle.collection.IosSoundLabel
import com.openlattice.chronicle.collection.IosUserIdentificationAnswer
import com.openlattice.chronicle.collection.IosUserIdentificationPrompt
import com.openlattice.chronicle.collection.IosUserIdentificationTrigger
import com.openlattice.chronicle.collection.NetworkTransport
import com.openlattice.chronicle.collection.NetworkUsageType
import com.openlattice.chronicle.collection.NotificationEventType
import com.openlattice.chronicle.collection.SleepEventType
import com.openlattice.chronicle.collection.SleepSegmentStatus
import com.openlattice.chronicle.constants.CustomMediaType
import com.openlattice.chronicle.converters.PostgresDownloadCsvHttpMessageConverter
import com.openlattice.chronicle.converters.PostgresDownloadJsonHttpMessageConverter
import com.openlattice.chronicle.converters.PostgresDownloadWrapper
import com.openlattice.chronicle.converters.TimeUseDiaryDownloadCsvHttpMessageConverter
import com.openlattice.chronicle.converters.TimeUseDiaryPostgresDownloadWrapper
import com.openlattice.chronicle.data.FileType
import com.openlattice.chronicle.parseExportCsv
import com.openlattice.chronicle.services.studies.CollectionUploadRequest
import com.openlattice.chronicle.services.surveys.AppUsageAnswerRow
import com.openlattice.chronicle.services.surveys.AppUsageSurveyStore
import com.openlattice.chronicle.services.surveys.ListedApp
import com.openlattice.chronicle.services.timeusediary.TimeUseDiaryService
import com.openlattice.chronicle.services.upload.ScreenTimeUsageEnvelope
import com.openlattice.chronicle.services.upload.ScreenTimeUsageRecord
import com.openlattice.chronicle.services.upload.ScreenTimeUsageRowKind
import com.openlattice.chronicle.services.upload.StorageIngest
import com.openlattice.chronicle.services.upload.UploadDiagnosticsUploadService
import com.openlattice.chronicle.services.upload.androidActivityRecognitionEvent
import com.openlattice.chronicle.services.upload.androidAppNetworkUsageEvent
import com.openlattice.chronicle.services.upload.androidAudioActivityEvent
import com.openlattice.chronicle.services.upload.androidAudioContentEvent
import com.openlattice.chronicle.services.upload.androidConnectivityStateEvent
import com.openlattice.chronicle.services.upload.androidDeviceSettingsEvent
import com.openlattice.chronicle.services.upload.androidHealthMetricEvent
import com.openlattice.chronicle.services.upload.androidInteractionEvent
import com.openlattice.chronicle.services.upload.androidNotificationActivityEvent
import com.openlattice.chronicle.services.upload.androidSleepEvent
import com.openlattice.chronicle.services.upload.batterySample
import com.openlattice.chronicle.services.upload.iosBatteryEvent
import com.openlattice.chronicle.services.upload.iosMotionActivitySample
import com.openlattice.chronicle.services.upload.iosNetworkPathEvent
import com.openlattice.chronicle.services.upload.iosPedometerBin
import com.openlattice.chronicle.services.upload.iosScreenStateEvent
import com.openlattice.chronicle.services.upload.iosSoundClassificationWindow
import com.openlattice.chronicle.services.upload.iosUserIdentificationPrompt
import com.openlattice.chronicle.services.upload.screenTime
import com.openlattice.chronicle.services.upload.sensorSamples
import com.openlattice.chronicle.services.upload.usageEvents
import com.openlattice.chronicle.storage.AndroidSensorAvailabilityRepository
import com.openlattice.chronicle.storage.PinnedPlatformConnection
import com.openlattice.chronicle.storage.ResolvedStorage
import com.openlattice.chronicle.storage.StorageResolver
import com.openlattice.chronicle.study.ParticipantDataType
import com.openlattice.chronicle.timeusediary.TimeUseDiaryDownloadDataType
import com.zaxxer.hikari.HikariDataSource
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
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
import java.security.MessageDigest
import java.sql.Statement
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.HexFormat
import java.util.UUID

/**
 * run-fresh.sh supplies the visible study. STORAGE_EXPORT_DIR captures CSV, JSON and YAML in a new directory.
 * STORAGE_PUBLISHED_DIR points at the frozen synthetic downloads for byte comparison, never for seeding.
 */
class FreshResearchExportTest {
    private val study = id(1)
    private val phone = id(2)
    private val ios = id(3)
    private val start = OffsetDateTime.parse("2026-01-01T01:00:00Z")
    private val received = start.plusHours(1)
    private val first = start.minusDays(1)
    private val last = first.plusDays(3)
    private val mapper = ObjectMappers.newJsonMapper()
    private val csv = PostgresDownloadCsvHttpMessageConverter()
    private val json = PostgresDownloadJsonHttpMessageConverter(mapper)
    private val zone = "Etc/UTC"
    private val producer = "2026.01.01 (17)"

    private fun id(value: Int) = UUID.fromString("00000000-0000-4000-8000-%012d".format(value))

    @Test fun exportResearchDownloads() {
        val port = System.getenv("STORAGE_FRESH_PORT")
        assumeNotNull(port)
        HikariDataSource().use { pool ->
            pool.jdbcUrl = "jdbc:postgresql://127.0.0.1:${port.toInt()}/chronicle_fresh"
            pool.username = "fresh_owner"
            pool.password = System.getenv("POSTGRES_PASSWORD")
            pool.maximumPoolSize = 1
            pool.connection.use { db ->
                db.autoCommit = false
                try {
                    db.createStatement().use { sql ->
                        PinnedPlatformConnection.pinning(pool, db) {
                            val source = PinnedPlatformConnection.resolve(pool)
                            val resolver = mock<StorageResolver>()
                            whenever(resolver.getPlatformStorage()).thenReturn(source)
                            whenever(resolver.getPlatformReadStorage()).thenReturn(source)
                            whenever(resolver.resolveAndGetFlavor(study)).thenReturn(ResolvedStorage(PostgresFlavor.VANILLA, source))
                            upload(sql, resolver)
                            download(resolver)
                            nonFiniteSensorExports(sql, DataDownloadService(resolver))
                            questionnaireV2(sql, DataDownloadService(resolver))
                            delayedScreenTimeRead(sql, resolver)
                            millisecondExports(sql, resolver)
                        }
                    }
                } finally {
                    db.rollback()
                }
            }
        }
    }

    private fun nonFiniteSensorExports(sql: Statement, downloads: DataDownloadService) {
        val at = start.plusMinutes(2)
        val writer = StorageIngest(sql.connection, CollectionUploadRequest(study, "fixture", phone, null, null), 300, 200)
        val sample = AndroidSensorSample(id(101), AndroidSensorType.accelerometer, at, zone,
            values = listOf(Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY))
        assertEquals(1, writer.sensorSamples(listOf(sample), 1))

        fun rows(typed: Boolean) = downloads.getParticipantsAndroidSensorData(
            study, setOf("fixture"), at.minusSeconds(1), at.plusSeconds(1), typed = typed,
        ) as PostgresDownloadWrapper
        val axes = listOf("x", "y", "z")
        val expected = listOf("NaN", "Infinity", "-Infinity")
        val cells = parseExportCsv(csvBytes(rows(false)).decodeToString()).single()
        assertEquals(expected, axes.map { cells.getValue(it) })
        assertEquals(expected, mapper.readTree(cells.getValue("values")).map { it.textValue() })
        for (typed in listOf(false, true)) {
            val row = mapper.readTree(jsonBytes(rows(typed), 1)).single()
            assertEquals(expected, axes.map { row.required(it).textValue() })
            val values = row.required("values")
            val array = if (typed) values else mapper.readTree(values.textValue())
            assertEquals(expected, array.map { it.textValue() })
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

    private fun upload(sql: Statement, resolver: StorageResolver) {
        sql.execute("""
            WITH candidate AS (INSERT INTO candidates (candidate_id) VALUES (gen_random_uuid()) RETURNING candidate_id)
            INSERT INTO study_participants (study_id, participant_id, candidate_id, participation_status)
            SELECT '$study', 'fixture', candidate_id, 'ENROLLED' FROM candidate;
            INSERT INTO devices (study_id, participant_id, random_device_id, device_type, source_device)
            VALUES ('$study', 'fixture', '$phone', 'Android', '{}'),
                   ('$study', 'fixture', '$ios', 'Ios', '{}');
            SELECT chronicle_sensor_partitions_prepare(study_key, now()) FROM studies WHERE study_id = '$study';
            SELECT chronicle_sensor_partitions_prepare(study_key, '$received') FROM studies WHERE study_id = '$study';
            SET LOCAL app.authorized_studies = '$study';
            SET LOCAL app.is_admin = 'false';
            SET LOCAL ROLE chronicle_app;
        """)
        fun writer(device: UUID) = StorageIngest(sql.connection,
            CollectionUploadRequest(study, "fixture", device, null, null), 300, 200)
        androidRecords(writer(phone), resolver)
        iosRecords(writer(ios))
        val app = ListedApp("org.example", "Example", emptyList())
        val answers = listOf(start, start.plusMinutes(5)).map { AppUsageAnswerRow(app, it.toInstant(), listOf("fixture")) }
        assertTrue(AppUsageSurveyStore(resolver).insert(sql.connection, study, "fixture", start.toLocalDate(),
            ZoneId.of(zone), received.plusDays(1), answers))
        seedResponses(sql)

        // Pin the server-generated receipt clocks without changing submitted observation times.
        sql.execute("""
            RESET ROLE;
            WITH clocks AS (
                SELECT upload_id, row_number() OVER (PARTITION BY family ORDER BY upload_id) - 1 AS n
                FROM uploads JOIN devices USING (device_id) WHERE study_id = '$study' AND participant_id = 'fixture'
            )
            UPDATE uploads SET received_at = timestamptz '$received' + n * interval '1 second'
            FROM clocks WHERE clocks.upload_id = uploads.upload_id;
            UPDATE android_device_capabilities SET reported_at = '$received' WHERE study_id = '$study' AND random_device_id = '$phone';
            UPDATE android_sensor_bursts SET received_at = '$received' WHERE stream_id IN
                (SELECT stream_id FROM streams WHERE study_id = '$study' AND participant_id = 'fixture');
            SET LOCAL ROLE chronicle_app;
        """)
    }

    private fun androidRecords(writer: StorageIngest, resolver: StorageResolver) {
        val key = "legacy 1"
        val app = "org.example"
        val millis = start.toInstant().toEpochMilli()
        writer.androidInteractionEvent(listOf(AndroidInteractionEvent(key, start, zone, InteractionEventType.CLICK,
            12, 8, 3, 2, "button", app)))
        writer.androidAudioActivityEvent(listOf(AndroidAudioActivityEvent(key, start, zone,
            AudioEventType.PLAYBACK_CHANGE, true, app)))
        writer.androidAudioContentEvent(listOf(AndroidAudioContentEvent(key, start, zone, app, "Song", "A", "B", 180000, 3100)))
        writer.androidNotificationActivityEvent(listOf(AndroidNotificationActivityEvent(key, start, zone,
            NotificationEventType.POSTED, app, "custom/Ö", false, 3)))
        writer.androidSleepEvent(listOf(AndroidSleepEvent(key, start, zone, SleepEventType.CLASSIFY,
            confidence = 89, light = 2, motion = 1)))
        writer.androidActivityRecognitionEvent(listOf(AndroidActivityRecognitionEvent(key, start, zone,
            DetectedActivityType.WALKING, 92)))
        writer.androidHealthMetricEvent(listOf(AndroidHealthMetricEvent(key, start, zone, HealthMetricType.STEPS,
            23.0, "count", millis - 60000, millis)))
        writer.androidConnectivityStateEvent(listOf(AndroidConnectivityStateEvent(key, start, zone,
            ConnectivityEventType.AVAILABLE, NetworkTransport.WIFI, true, false, true)))
        writer.androidAppNetworkUsageEvent(listOf(AndroidAppNetworkUsageEvent(key, start, zone, app,
            NetworkUsageType.WIFI, 4123, 509, millis - 60000, millis)))
        writer.androidDeviceSettingsEvent(listOf(AndroidDeviceSettingsEvent(key, start, zone,
            darkMode = true, fontScale = 1.125f, storageFreeBytes = 4294967296)))
        writer.batterySample(listOf(BatterySample("android battery / 3", start, "Asia/Kathmandu", 73,
            BatteryChargingState.CHARGING, BatteryPlugType.AC, 251, 4123, BatteryHealth.GOOD, producer)))
        UploadDiagnosticsUploadService(resolver).uploadModern(writer, listOf(AndroidUploadDiagnosticEvent(
            id(19).toString(), start.toLocalDate(), "SENSOR", "UPLOAD_FAILURE", 3, start, start,
            errorType = "Example.LegacyError")))
        val accel = AndroidSensorType.accelerometer
        val rotation = AndroidSensorType.rotationVector
        val samples = listOf(
            AndroidSensorSample(id(11), accel, start, zone, 1.25f, -2.5f, 3.75f, accuracy = -1),
            AndroidSensorSample(id(12), accel, start.plusNanos(10000000), zone, 1.5f, -2.25f, 3.5f, accuracy = 3),
            AndroidSensorSample(id(13), rotation, start.plusNanos(20000000), zone,
                values = listOf(0.125f, -0.25f, 0.375f, 0.5f, 0.625f), accuracy = 2),
        )
        assertEquals(3, writer.sensorSamples(samples, samples.size))
        AndroidSensorAvailabilityRepository(writer.db).upsert(study, "fixture", phone,
            AndroidDeviceSensorAvailability(setOf(accel, rotation), 1080, 1920, 420))
        val resumed = ChronicleUsageEvent(app, "Activity Resumed", 1, start, zone, "", "Example",
            clientEventId = id(17), usageIdentityVersion = 2, uncertainReread = false)
        for (event in listOf(resumed, resumed.copy(clientEventId = id(18)),
            resumed.copy(clientEventId = id(16), user = "guest", eventType = 987, interactionType = "Legacy label",
                applicationLabel = "  Exact.Ö  "),
            resumed.copy(clientEventId = id(15), user = "guest", eventType = 2, interactionType = "Activity Paused",
                uncertainReread = true))) {
            writer.usageEvents(listOf(event), 1)
        }
    }

    private fun iosRecords(writer: StorageIngest) {
        val screen = ScreenTimeUsageRecord(id(21), ScreenTimeUsageRowKind.application, received, start, received, zone,
            appName = "  Exact.Ö  ", bundleIdentifier = "org.example.ios", durationSeconds = 137,
            notificationCount = 2, pickupCount = 4, deviceModel = "FixturePhone")
        writer.screenTime(ScreenTimeUsageEnvelope(2, received, listOf(screen)))
        writer.iosScreenStateEvent(listOf(IosScreenStateEvent(id(22), start, zone, producer,
            IosScreenStateKind.display, IosScreenState.on, IosObservation.notification)))
        writer.iosMotionActivitySample(listOf(IosMotionActivitySample(id(23), start.plusMinutes(5), zone, producer,
            start, IosMotionConfidence.high, false, true, false, false, false, false)))
        val end = start.plusMinutes(15)
        writer.iosPedometerBin(listOf(IosPedometerBin(id(24), end, zone, producer, start, end, 812, 601.5, 1, 0, 0.8)))
        writer.iosBatteryEvent(listOf(IosBatteryEvent(id(25), start, zone, producer,
            0.64, IosBatteryState.unplugged, false, IosObservation.launch_snapshot)))
        writer.iosNetworkPathEvent(listOf(IosNetworkPathEvent(id(26), start, zone, producer,
            IosNetworkPathStatus.satisfied, setOf(IosNetworkInterface.wifi, IosNetworkInterface.cellular), true, false)))
        writer.iosSoundClassificationWindow(listOf(IosSoundClassificationWindow(id(27), start.plusSeconds(3), zone,
            producer, start, 3, listOf(IosSoundLabel("speech", 0.91)))))
        writer.iosUserIdentificationPrompt(listOf(IosUserIdentificationPrompt(id(28), start.plusSeconds(20), zone,
            producer, start, start.plusSeconds(20), IosUserIdentificationAnswer.participant,
            IosUserIdentificationTrigger.device_activity_threshold, 30)))
    }

    // The published interaction and sleep fixtures have null clocks. Add rows only after the
    // published files have been compared and written, inside the same rolled-back transaction.
    private fun millisecondExports(sql: Statement, resolver: StorageResolver) {
        val writer = StorageIngest(sql.connection, CollectionUploadRequest(study, "fixture", phone, null, null), 300, 200)
        val at = start.plusMinutes(1)
        val uptime = 4_294_967_319L
        val epoch = start.toInstant().toEpochMilli()
        val segment = epoch + 123
        assertEquals(1, writer.androidInteractionEvent(listOf(AndroidInteractionEvent(
            "uptime", at, zone, InteractionEventType.CLICK, 12, 8, 3, 2, "button", "org.example",
            eventTimeMillis = uptime,
        ))))
        assertEquals(1, writer.androidSleepEvent(listOf(AndroidSleepEvent(
            "sleep", at, zone, SleepEventType.SEGMENT, segmentStartMillis = segment,
            segmentEndMillis = epoch + 59_876, segmentStatus = SleepSegmentStatus.SUCCESSFUL,
        ))))

        val downloads = DataDownloadService(resolver)
        fun verify(type: ParticipantDataType, id: String, field: String, expected: Long, count: Int) {
            for (typed in listOf(false, true)) {
                val rows = download(downloads, type, setOf("fixture"), typed)
                val row = mapper.readTree(jsonBytes(rows, count)).single { it.required("event_id").asText() == id }
                val value = row.required(field)
                assertTrue("$type $field typed=$typed", value.isIntegralNumber)
                assertEquals(field, expected, value.longValue())
            }
            // These controlled rows contain no delimiters or quoted fields.
            val lines = csvBytes(download(downloads, type, setOf("fixture"))).decodeToString().trimEnd().lines()
            val header = lines.first().split(',')
            val row = lines.drop(1).map { it.split(',') }.single { it[header.indexOf("event_id")] == id }
            assertEquals(field, expected.toString(), row[header.indexOf(field)])
        }
        verify(ParticipantDataType.AndroidAccessibilityInteraction, "uptime", "event_time_millis", uptime, 2)
        verify(ParticipantDataType.AndroidSleepSegments, "sleep", "segment_start_millis", segment, 2)
        verify(ParticipantDataType.AndroidHealthConnect, "legacy 1", "start_millis", epoch - 60_000, 1)
        verify(ParticipantDataType.AndroidAppNetworkUsage, "legacy 1", "bucket_start_millis", epoch - 60_000, 1)
    }

    private fun delayedScreenTimeRead(sql: Statement, resolver: StorageResolver) {
        val read = received.plusHours(3).withOffsetSameInstant(ZoneOffset.ofHours(-10))
        val hour = ScreenTimeUsageRecord(id(29), ScreenTimeUsageRowKind.DEVICE_HOUR, read, start, received,
            "Pacific/Honolulu", durationSeconds = 60)
        val writer = StorageIngest(sql.connection, CollectionUploadRequest(study, "fixture", ios, null, null), 300, 200)
        writer.screenTime(ScreenTimeUsageEnvelope(2, read, listOf(hour)))
        val rows = download(DataDownloadService(resolver), ParticipantDataType.IosScreenTime, setOf("fixture"), typed = true)
        val saved = mapper.readTree(jsonBytes(rows, 2)).single { it["row_kind"].asText() == "deviceHour" }
        assertEquals("Pacific/Honolulu", saved.required("timezone").asText())
        assertEquals("reported_at_read", saved.required("timezone_provenance").asText())
        assertEquals(start.toInstant(), OffsetDateTime.parse(saved.required("observation_start").asText()).toInstant())
    }

    private fun questionnaireV2(sql: Statement, downloads: DataDownloadService) {
        // Same participant, question and completion time as the frozen submission, inserted out of order.
        sql.execute("""
            INSERT INTO questionnaire_submissions (submission_id, study_id, participant_id, questionnaire_id,
                completed_at, question_title, response) VALUES
                ('${id(45)}', '$study', 'fixture', '${id(41)}', '$received', 'Activity, location', NULL),
                ('${id(44)}', '$study', 'fixture', '${id(41)}', '$received', 'Activity, location', ARRAY[]::text[]),
                ('${id(43)}', '$study', 'fixture', '${id(41)}', '$received', 'Activity, location',
                    ARRAY['a,b', 'x"y', '', NULL, 'a,b', '=1', E'line\nnext']);
        """.trimIndent())
        fun rows(type: FileType) = downloads.getQuestionnaireResponses(study, id(41), type) as PostgresDownloadWrapper
        val answers = listOf<List<String?>?>(
            listOf("Reading", "Home"), listOf("a,b", "x\"y", "", null, "a,b", "=1", "line\nnext"),
            emptyList(), null)
        val data = mapper.readTree(jsonBytes(rows(FileType.json), answers.size))
        val yaml = MockHttpOutputMessage()
        json.write(rows(FileType.yaml), PostgresDownloadWrapper::class.java, CustomMediaType.TEXT_YAML, yaml)
        assertEquals(data, ObjectMappers.getYamlMapper().readTree(yaml.bodyAsBytes))
        val csvRows = parseExportCsv(csvBytes(rows(FileType.csv)).decodeToString())
        assertEquals(answers.size, csvRows.size)
        assertEquals(listOf("participant_id", "completed_at", "question_title", "response", "submission_id"),
            csvRows.first().keys.toList())
        for ((index, answer) in answers.withIndex()) {
            val submission = id(42 + index).toString()
            assertEquals(submission, data[index].required("submission_id").asText())
            assertEquals(submission, csvRows[index].getValue("submission_id"))
            val expected = mapper.readTree(mapper.writeValueAsBytes(answer))
            assertEquals(expected, data[index].required("response"))
            assertEquals(expected, mapper.readTree(csvRows[index].getValue("response")))
        }
    }

    private fun seedResponses(sql: Statement) {
        sql.execute("""
            INSERT INTO questionnaires (study_id, questionnaire_id, title, questions, is_active, created_at)
            VALUES ('$study', '${id(41)}', 'Fixture', '[]', true, '$start');
            INSERT INTO questionnaire_submissions (submission_id, study_id, participant_id, questionnaire_id,
                completed_at, question_title, response)
            VALUES ('${id(42)}', '$study', 'fixture', '${id(41)}', '$received', 'Activity, location', ARRAY['Reading','Home']);
            INSERT INTO time_use_diary_submissions (study_id, participant_id, submission_id, submitted_at, submission)
            VALUES ('$study', 'fixture', '${id(31)}', '$received',
                '[{"code":"activityDate","question":"day","response":["2025-12-31"]},
                  {"code":"dayStartTime","question":"start","response":["08:00"]},
                  {"code":"dayEndTime","question":"end","response":["22:00"]},
                  {"code":"wakeUpTimeAfterActivityDay","question":"wake","response":["07:00"]},
                  {"code":"primaryActivity","question":"activity","response":["Home"],
                   "startDateTime":"2025-12-31T14:00:00Z","endDateTime":"2025-12-31T15:00:00Z"}]');
            INSERT INTO time_use_diary_summarized (study_id, participant_id, submission_id, submission_date, summary_data)
            VALUES ('$study', 'fixture', '${id(31)}', '$received',
                '[{"variable":"primary_media_mins","value":45},{"variable":"familyId","value":"007"}]');
        """)
    }

    private fun download(resolver: StorageResolver) {
        val downloads = DataDownloadService(resolver)
        val result = linkedMapOf<String, ByteArray>()
        for (type in ParticipantDataType.entries) {
            val expected = when (type) {
                ParticipantDataType.AndroidUsageEvents -> 4
                ParticipantDataType.AndroidSensor -> 3
                ParticipantDataType.AppUsageSurvey -> 2
                else -> 1
            }
            val rows = download(downloads, type, setOf("fixture"))
            result["$type.json"] = jsonBytes(rows, expected)
            result["$type.csv"] = csvBytes(rows)
            result["$type.v2.json"] = jsonBytes(download(downloads, type, setOf("fixture"), typed = true), expected)
            assertTrue(type.name, download(downloads, type, setOf("other")).none())
        }
        questionnaireAndDiaries(resolver, downloads, result)
        System.getenv("STORAGE_PUBLISHED_DIR")?.let { comparePublished(Path.of(it), result) }
        System.getenv("STORAGE_EXPORT_DIR")?.let {
            val root = Path.of(it)
            require(root.isAbsolute)
            Files.createDirectory(root)
            val pg = Files.createDirectory(root.resolve("pg19"))
            result.forEach { (file, bytes) -> Files.write(pg.resolve(file), bytes, CREATE_NEW) }
        }
    }

    // The platform pins the published bytes. FreshStorageExportTest covers the separate usage session.
    private fun comparePublished(directory: Path, result: Map<String, ByteArray>) {
        val hashes = Files.readAllLines(Path.of("../tests/deployment/storage-preprocessing.expected.jsonl"))
            .map { mapper.readTree(it) }.filter { it.has("publishedSha256") }
            .associate { it.required("file").asText() to it.required("publishedSha256").asText() }
        assertEquals(78, hashes.size)
        assertEquals(hashes.keys - "AndroidUsageEvents.session.csv" + "QuestionnaireResponses.yaml", result.keys)
        // The published YAML contained only column advice. The corrected download includes the JSON answers.
        val yaml = "QuestionnaireResponses.yaml"
        val publishedYaml = "ec77cdcee26555d7db53141083a445eee5ca578a14b8fa6f1ff65074f25069a6"
        val digest = MessageDigest.getInstance("SHA-256")
        var identical = 0
        for ((file, bytes) in result) {
            val published = Files.readAllBytes(directory.resolve(file))
            val hash = if (file == yaml) publishedYaml else hashes.getValue(file)
            assertEquals("Published $file", hash, HexFormat.of().formatHex(digest.digest(published)))
            if (published.contentEquals(bytes)) identical++
            val expected = if (file == yaml) Files.readAllBytes(directory.resolve("QuestionnaireResponses.json"))
                else currentInputs(file, published.decodeToString()).encodeToByteArray()
            assertArrayEquals(file, expected, bytes)
        }
        println("Compared ${result.size} research downloads, $identical byte-identical, " +
            "${result.size - identical - 1} matching after explicit fixture differences, 1 corrected questionnaire YAML")
    }

    // Account for changed synthetic inputs and the typed Screen Time provenance column.
    private fun currentInputs(file: String, published: String): String {
        val csvFile = file.endsWith(".csv")
        return when (file.substringBefore('.')) {
            "IosScreenTime" -> if (file.endsWith(".v2.json")) {
                val rows = mapper.readTree(published)
                (rows.single() as ObjectNode).put("timezone_provenance", "reported_at_read")
                rows.toString()
            } else published
            "AndroidAudioActivity" -> published.replace("PLAYBACK", "PLAYBACK_CHANGE")
            "AndroidHealthConnect" -> published.replace("steps", "STEPS")
            // Diagnostic IDs are UUIDs and a count refers to a single instant.
            "AndroidUploadDiagnostics" -> published.replace("legacy diagnostic / 1", id(19).toString())
                .replace("2026-01-01T01:07:00Z", "2026-01-01T01:00:00Z")
            // Only one published battery belongs to this Android device. All four measurements are required.
            "AndroidBattery" -> if (csvFile) {
                val lines = published.lines()
                val row = lines.single { it.contains(",android battery / 3,") }
                lines.first() + "\n" + row.replace("CHARGING,,,,,", "CHARGING,AC,GOOD,251,4123,") + "\n"
            } else {
                val row = mapper.readTree(published).single { it["sample_id"].asText() == "android battery / 3" } as ObjectNode
                row.put("plug_type", "AC").put("health", "GOOD").put("temperature_deci_c", 251).put("voltage_millivolts", 4123)
                "[$row]"
            }
            // Version 2 requires a UUID and a reread flag, and the phone reports its zone when reading.
            "AndroidUsageEvents" -> if (csvFile) {
                published.replace("legacy usage / 3,$phone,", "${id(16)},$phone,false")
                    .replace("02:00:00Z,,$phone,", "02:00:00Z,${id(17)},$phone,false")
                    .replace("02:00:01Z,,$phone,", "02:00:01Z,${id(18)},$phone,false")
            } else {
                val rows = mapper.readTree(published)
                for (i in 1..3) {
                    val row = rows[i] as ObjectNode
                    row.put("client_event_id", id(15 + i).toString()).put("uncertain_reread", false)
                    if (file.endsWith(".v2.json")) row.put("timezone_provenance", "reported_at_read")
                }
                rows.toString()
            }
            else -> published
        }
    }

    private fun questionnaireAndDiaries(
        resolver: StorageResolver, downloads: DataDownloadService, result: MutableMap<String, ByteArray>,
    ) {
        val responses = downloads.getQuestionnaireResponses(study, id(41)) as PostgresDownloadWrapper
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
            val output = MockHttpOutputMessage()
            TimeUseDiaryDownloadCsvHttpMessageConverter().write(rows, rows.javaClass, CustomMediaType.TEXT_CSV, output)
            result["TimeUseDiary_$type.csv"] = output.bodyAsBytes
        }
    }

    private fun download(
        service: DataDownloadService, type: ParticipantDataType, people: Set<String>, typed: Boolean = false,
    ): PostgresDownloadWrapper {
        return when (type) {
            ParticipantDataType.AndroidUsageEvents -> service.getParticipantsUsageEventsData(study, people, first, last, typed = typed)
            ParticipantDataType.AndroidUploadDiagnostics -> service.getParticipantsUploadDiagnosticsData(study, people, first, last, ZoneOffset.UTC, typed)
            ParticipantDataType.AndroidSensor -> service.getParticipantsAndroidSensorData(study, people, first, last, typed = typed)
            ParticipantDataType.AppUsageSurvey -> service.getParticipantsAppUsageSurveyData(study, people, first, last, ZoneOffset.UTC, typed)
            else -> service.getParticipantsCollectionData(study, people, type, first, last, typed)
        } as PostgresDownloadWrapper
    }
}
