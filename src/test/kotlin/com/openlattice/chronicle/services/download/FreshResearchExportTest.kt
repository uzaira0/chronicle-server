package com.openlattice.chronicle.services.download

import com.openlattice.chronicle.testing.executeFixture
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import com.geekbeast.configuration.postgres.PostgresFlavor
import com.geekbeast.mappers.mappers.ObjectMappers
import com.openlattice.chronicle.android.AndroidDeviceSensorAvailability
import com.openlattice.chronicle.android.AndroidSensorSample
import com.openlattice.chronicle.android.AndroidSensorType
import com.openlattice.chronicle.android.ChronicleUsageEvent
import com.openlattice.chronicle.collection.AndroidActivityRecognitionEvent
import com.openlattice.chronicle.collection.AndroidInAppSection
import com.openlattice.chronicle.collection.AndroidNotificationEntry
import com.openlattice.chronicle.collection.AndroidSharedDeviceUseAnswer
import com.openlattice.chronicle.collection.AndroidSystemEvent
import com.openlattice.chronicle.collection.IosUploadDiagnostics
import com.openlattice.chronicle.collection.UploadDiagnosticEvent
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
import com.openlattice.chronicle.study.SharedDeviceUseAnswer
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
import com.openlattice.chronicle.services.surveys.SurveysService
import com.openlattice.chronicle.services.surveys.screenTimeHours
import com.openlattice.chronicle.services.timeusediary.TimeUseDiaryService
import com.openlattice.chronicle.services.upload.ScreenTimeUsageEnvelope
import com.openlattice.chronicle.services.upload.ScreenTimeUsageRecord
import com.openlattice.chronicle.services.upload.ScreenTimeUsageRowKind
import com.openlattice.chronicle.services.upload.StorageIngest
import com.openlattice.chronicle.services.upload.androidInAppSection
import com.openlattice.chronicle.services.upload.androidNotificationEntry
import com.openlattice.chronicle.services.upload.androidSharedDeviceUse
import com.openlattice.chronicle.services.upload.androidSystemEvent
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
import com.openlattice.chronicle.storage.ParticipantHistoryRepository
import com.openlattice.chronicle.storage.PinnedPlatformConnection
import com.openlattice.chronicle.storage.ResolvedStorage
import com.openlattice.chronicle.storage.ScreenTimeUsageCaptures
import com.openlattice.chronicle.storage.StorageResolver
import com.openlattice.chronicle.study.ParticipantDataType
import com.openlattice.chronicle.timeusediary.TimeUseDiaryDownloadDataType
import com.zaxxer.hikari.HikariDataSource
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import com.geekbeast.jdbc.SqlFailures
import org.junit.Assume.assumeNotNull
import com.openlattice.chronicle.controllers.StudyController
import org.junit.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.springframework.http.MediaType
import org.springframework.mock.http.MockHttpOutputMessage
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.security.MessageDigest
import java.sql.Connection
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
            seedStudyInputs(sql)
            download(resolver)
            nonFiniteSensorExports(sql, DataDownloadService(resolver))
            questionnaireV2(sql, DataDownloadService(resolver))
            delayedScreenTimeRead(sql, resolver)
            millisecondExports(sql, resolver)
            screenTimeFreshness(sql, DataDownloadService(resolver))
            quarterHours(sql, DataDownloadService(resolver))
            quarterHourBoundaries(sql, DataDownloadService(resolver))
        }
    }

    private fun quarterHourBoundaries(sql: Statement, downloads: DataDownloadService) {
        // A nonzero origin allows both signed overruns to remain in the same stored microsecond.
        val hour = start.plusHours(15).plusNanos(500)
        val target = hour.plusMinutes(15)
        val rows = mutableListOf<ScreenTimeUsageRecord>()
        val expected = mutableMapOf<String, String>()
        fun sample(label: String, captured: OffsetDateTime, updated: OffsetDateTime, status: String) {
            expected[label] = status
            rows += ScreenTimeUsageRecord(id(700 + rows.size), ScreenTimeUsageRowKind.application, captured,
                hour, hour.plusHours(1), zone, appName = label, durationSeconds = 42, screenTimeUpdatedAt = updated)
        }
        for (sign in listOf(-1L, 1L)) {
            val middle = target.plusSeconds(30 * sign)
            for (extra in listOf(0L, 119L)) {
                val edge = target.plusSeconds(60 * sign).plusNanos(extra * sign)
                val suffix = "$sign-$extra"
                val freshness = if (extra == 0L) "observed" else "stale"
                sample("capture-$suffix", edge, middle, if (extra == 0L) "observed" else "missing")
                sample("update-$suffix", middle, edge, freshness)
                sample("distance-$suffix", middle.plusNanos(extra * sign), target.minusSeconds(30 * sign), freshness)
            }
        }
        val writer = StorageIngest(sql.connection, CollectionUploadRequest(study, "fixture", ios, null, null), 300, 200)
        assertEquals(rows.size, writer.screenTime(ScreenTimeUsageEnvelope(2, target.plusMinutes(2), rows)))
        val slots = downloads.getParticipantsCollectionData(
            study, setOf("fixture"), ParticipantDataType.IosScreenTime15Min, hour, target).toList()
        assertEquals(expected.size, slots.size)
        assertEquals(expected, slots.associate { it["app_name"] to it["status"] })
        for (slot in slots) {
            assertEquals(if (slot["status"] == "observed") 42 else "", slot["observed_change_seconds"])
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

    private fun jsonBytes(rows: PostgresDownloadWrapper, expected: Int, label: String = ""): ByteArray {
        val body = MockHttpOutputMessage()
        json.write(rows, rows.javaClass, MediaType.APPLICATION_JSON, body)
        val data = mapper.readTree(body.bodyAsBytes)
        assertTrue(data.isArray)
        assertEquals(label, expected, data.size())
        return body.bodyAsBytes
    }

    private fun csvBytes(rows: PostgresDownloadWrapper): ByteArray {
        val text = MockHttpOutputMessage()
        csv.write(rows, rows.javaClass, CustomMediaType.TEXT_CSV, text)
        return text.bodyAsBytes
    }

    private fun upload(sql: Statement, resolver: StorageResolver) {
        sql.executeFixture("""
            WITH candidate AS (INSERT INTO candidates (candidate_id) VALUES (gen_random_uuid()) RETURNING candidate_id)
            INSERT INTO study_participants (study_id, participant_id, candidate_id, participation_status)
            SELECT ?, 'fixture', candidate_id, 'ENROLLED' FROM candidate;
            INSERT INTO devices (study_id, participant_id, random_device_id, device_type, source_device, activated_at)
            VALUES (?, 'fixture', ?, 'Android', '{}', NULL),
                   (?, 'fixture', ?, 'Ios', '{}', ?);
            SELECT chronicle_sensor_partitions_prepare(study_key, now()) FROM studies WHERE study_id = ?;
            SELECT chronicle_sensor_partitions_prepare(study_key, ?) FROM studies WHERE study_id = ?;
            SELECT set_config('app.authorized_studies', ?, true);
            SET LOCAL app.is_admin = 'false';
            SET LOCAL ROLE chronicle_app;
        """, study, study, phone, study, ios, start.minusDays(1), study, received, study, study)
        fun writer(device: UUID) = StorageIngest(sql.connection,
            CollectionUploadRequest(study, "fixture", device, null, null), 300, 200)
        androidRecords(writer(phone), resolver)
        iosRecords(writer(ios), resolver)
        val app = ListedApp("org.example", "Example", emptyList())
        val answers = listOf(start, start.plusMinutes(5)).map { AppUsageAnswerRow(app, it.toInstant(), listOf("fixture")) }
        assertTrue(AppUsageSurveyStore(resolver).insert(sql.connection, study, "fixture", start.toLocalDate(),
            ZoneId.of(zone), received.plusDays(1), answers))
        seedResponses(sql)

        // Pin the server-generated receipt clocks without changing submitted observation times.
        sql.executeFixture("""
            RESET ROLE;
            WITH clocks AS (
                SELECT upload_id, row_number() OVER (PARTITION BY family ORDER BY upload_id) - 1 AS n
                FROM uploads JOIN devices USING (device_id) WHERE study_id = ? AND participant_id = 'fixture'
            )
            UPDATE uploads SET received_at = ?::timestamptz + n * interval '1 second'
            FROM clocks WHERE clocks.upload_id = uploads.upload_id;
            UPDATE android_device_capabilities SET reported_at = ? WHERE study_id = ? AND random_device_id = ?;
            UPDATE android_sensor_bursts SET received_at = ? WHERE stream_id IN
                (SELECT stream_id FROM streams WHERE study_id = ? AND participant_id = 'fixture');
            SET LOCAL ROLE chronicle_app;
        """, study, received, received, study, phone, received, study)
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
            darkMode = true, fontScale = 1.125f, storageFreeBytes = 4294967296,
            screenWidthPixels = 1080, screenHeightPixels = 1920, screenDensityDpi = 420)))
        writer.batterySample(listOf(BatterySample("android battery / 3", start, "Asia/Kathmandu", 73,
            BatteryChargingState.CHARGING, BatteryPlugType.AC, 251, 4123, BatteryHealth.GOOD, producer)))
        UploadDiagnosticsUploadService(resolver).uploadModern(writer, listOf(AndroidUploadDiagnosticEvent(
            id(19).toString(), start.toLocalDate(), "SENSOR", "UPLOAD_FAILURE", 3, start, start,
            errorType = "Example.LegacyError")))
        // One row of each separated Android type (19 Dec 2026).
        writer.androidSystemEvent(listOf(AndroidSystemEvent(id(36), 15, "Screen Interactive", "android", start, zone,
            usageIdentityVersion = 2, uncertainReread = false)))
        writer.androidInAppSection(listOf(AndroidInAppSection(id(17), app, 1, start, zone, "org.example.MainActivity")))
        writer.androidSharedDeviceUse(listOf(AndroidSharedDeviceUseAnswer(id(38), start, start.plusMinutes(1),
            SharedDeviceUseAnswer.SOMEONE_ELSE, start.plusMinutes(1), start.plusMinutes(30), zone)))
        writer.androidNotificationEntry(listOf(AndroidNotificationEntry(id(39), app, "Example", "Notification Seen", 10,
            start, zone, usageIdentityVersion = 2, uncertainReread = false)))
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
            AndroidDeviceSensorAvailability(setOf(accel, rotation)))
        val resumed = ChronicleUsageEvent(app, "Activity Resumed", 1, start, zone, "Example",
            clientEventId = id(17), usageIdentityVersion = 2, uncertainReread = false)
        for (event in listOf(resumed, resumed.copy(clientEventId = id(18)),
            resumed.copy(clientEventId = id(16), eventType = 987, interactionType = "Legacy label",
                applicationLabel = "  Exact.Ö  "),
            resumed.copy(clientEventId = id(15), eventType = 2, interactionType = "Activity Paused",
                uncertainReread = true))) {
            writer.usageEvents(listOf(event), 1)
        }
    }

    private fun iosRecords(writer: StorageIngest, resolver: StorageResolver) {
        val diagnostic = UploadDiagnosticEvent(UUID.fromString("019b7711-9680-7000-8000-000000000040"), start.toLocalDate(),
            "LOCAL_STORE", "LOCAL_WRITE_FAILED", 1, start, start)
        UploadDiagnosticsUploadService(resolver).uploadIos(writer, IosUploadDiagnostics(listOf(diagnostic), emptyList()))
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
            producer, start, start.plusSeconds(20), SharedDeviceUseAnswer.STUDY_PARTICIPANT,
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

        // A selection row is the instant the participant's choice of apps, categories and websites changed.
        val changedAt = start.plusMinutes(7)
        val selection = ScreenTimeUsageRecord(id(30), ScreenTimeUsageRowKind.SELECTION, read, changedAt, changedAt,
            "Pacific/Honolulu", durationSeconds = 0, selectedAppCount = 3, selectedCategoryCount = 1,
            selectedWebDomainCount = 0, selectionChangedAt = changedAt)
        assertEquals(1, writer.screenTime(ScreenTimeUsageEnvelope(2, read, listOf(selection))))
        val chosen = mapper.readTree(jsonBytes(download(DataDownloadService(resolver), ParticipantDataType.IosScreenTime,
            setOf("fixture"), typed = true), 3)).single { it["row_kind"].asText() == "selection" }
        assertEquals(listOf(3, 1, 0, 0), listOf("selected_app_count", "selected_category_count",
            "selected_web_domain_count", "duration_seconds").map { chosen.required(it).asInt() })
        assertEquals(changedAt.toInstant(), OffsetDateTime.parse(chosen.required("selection_changed_at").asText()).toInstant())
        assertEquals(changedAt.toInstant(), OffsetDateTime.parse(chosen.required("observation_end").asText()).toInstant())
        assertTrue(saved.required("selected_app_count").isNull)
    }

    private fun screenTimeFreshness(sql: Statement, downloads: DataDownloadService) {
        val hour = start.plusHours(8)
        val end = hour.plusHours(1)
        val original = ScreenTimeUsageRecord(id(501), ScreenTimeUsageRowKind.application, end.plusMinutes(1),
            hour, end, zone, appName = "Maps", bundleIdentifier = "org.example.maps", categoryName = "Travel",
            durationSeconds = 300, captureSequenceGeneration = id(510), captureSequence = 1,
            screenTimeUpdatedAt = end.plusNanos(500))
        val correction = original.copy(id = id(502), capturedAt = end.plusMinutes(2), appName = "Mapas",
            categoryName = "Viajes", durationSeconds = 80, captureSequence = 2, screenTimeUpdatedAt = end.plusNanos(501))
        val device = correction.copy(id = id(503), rowKind = ScreenTimeUsageRowKind.DEVICE_HOUR,
            appName = null, bundleIdentifier = null, categoryName = null, captureSequence = 3)
        val stale = original.copy(id = id(504), capturedAt = end.plusMinutes(3), captureSequence = 4)
        val reset = stale.copy(id = id(505), capturedAt = end.plusMinutes(4),
            captureSequenceGeneration = id(511), captureSequence = 1)
        val writer = StorageIngest(sql.connection, CollectionUploadRequest(study, "fixture", ios, null, null), 300, 200)
        writer.screenTime(ScreenTimeUsageEnvelope(2, reset.capturedAt, listOf(original, correction, device, stale, reset)))

        fun rows(people: Set<String>, from: OffsetDateTime, to: OffsetDateTime) =
            downloads.getParticipantsCollectionData(study, people, ParticipantDataType.IosScreenTime, from, to)
                .filter { it["row_kind"] == "application" }
        val winner = rows(emptySet(), hour, hour.plusNanos(1)).single()
        assertEquals("Mapas", winner["app_name"])
        assertEquals(80, winner["duration_seconds"])
        assertEquals(winner, rows(setOf("fixture"), hour, end).single())
        assertTrue(rows(setOf("other"), hour, end).isEmpty())
        assertTrue(rows(emptySet(), hour.minusNanos(1), hour).isEmpty())

        fun survey(from: OffsetDateTime, to: OffsetDateTime) =
            sql.connection.prepareStatement(SurveysService.MODERN_DEVICE_USAGE_IOS_SQL).use { ps ->
                ps.setObject(1, study)
                ps.setString(2, "fixture")
                ScreenTimeUsageCaptures.bindModernRange(ps, 3, from, to)
                ps.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getString(2) to rs.getInt(3)) } }
            }
        assertEquals(listOf("Viajes" to 80), survey(end.minusNanos(1), end))
        assertTrue(survey(end, end.plusNanos(1)).isEmpty())
        val frame = screenTimeHours(sql.connection, study, "fixture", ios, hour.toInstant()..<end.toInstant())
        assertEquals(listOf(false, true), frame.map { it.deviceHour })
        assertEquals(listOf(80, 80), frame.map { it.seconds })
        val total = device.copy(id = id(506), capturedAt = end.plusMinutes(5), captureSequence = 5,
            screenTimeUpdatedAt = end.plusMinutes(5), durationSeconds = 120)
        writer.screenTime(ScreenTimeUsageEnvelope(2, total.capturedAt, listOf(total)))
        val after = screenTimeHours(sql.connection, study, "fixture", ios, hour.toInstant()..<end.toInstant())
        assertEquals(listOf(80, 120), after.map { it.seconds })

        sql.execute("SET LOCAL app.authorized_studies = ''")
        assertTrue(survey(hour, end).isEmpty())
        sql.executeFixture("SELECT set_config('app.authorized_studies', ?, true)", study)
    }

    private fun quarterHours(sql: Statement, downloads: DataDownloadService) {
        val writer = StorageIngest(sql.connection, CollectionUploadRequest(study, "fixture", ios, null, null), 300, 200)
        val hour = start.plusHours(10)
        val end = hour.plusHours(1)
        fun read(n: Int, seconds: Int, stale: Boolean = false): ScreenTimeUsageRecord {
            val at = hour.plusMinutes(15L * n).plusSeconds(4)
            return ScreenTimeUsageRecord(id(600 + n), ScreenTimeUsageRowKind.DEVICE_HOUR, at,
                hour, end, zone, durationSeconds = seconds, screenTimeUpdatedAt = if (stale) hour else at)
        }
        fun upload(vararg rows: ScreenTimeUsageRecord) {
            assertEquals(rows.size, writer.screenTime(ScreenTimeUsageEnvelope(2, rows.last().capturedAt, rows.toList())))
        }
        fun slots(from: OffsetDateTime = hour, to: OffsetDateTime = end, people: Set<String> = setOf("fixture"),
                  typed: Boolean = false) = downloads.getParticipantsCollectionData(
            study, people, ParticipantDataType.IosScreenTime15Min, from, to, typed) as PostgresDownloadWrapper
        fun itemSequence(): Long {
            sql.execute("RESET ROLE")
            val value = sql.executeQuery("SELECT currval(pg_get_serial_sequence('screen_time_items','screen_time_item_id'))")
                .use { it.next(); it.getLong(1) }
            sql.execute("SET LOCAL ROLE chronicle_app")
            return value
        }

        // The first quarter is unchanged on retry. A later read must never span the missing second endpoint.
        upload(read(1, 100), read(3, 240, stale = true), read(4, 340))
        val incomplete = mapper.readTree(jsonBytes(slots(typed = true), 4))
        assertEquals(listOf("observed", "missing", "missing", "stale"), incomplete.map { it["status"].asText() })
        assertTrue(incomplete.drop(1).all { it["observed_change_seconds"].isNull })
        val before = itemSequence()
        val refreshed = read(3, 240).copy(id = id(613), capturedAt = hour.plusMinutes(45).plusSeconds(5))
        upload(read(1, 100), read(2, 100), refreshed)
        assertEquals(before, itemSequence())
        val complete = parseExportCsv(csvBytes(slots(people = emptySet())).decodeToString())
        assertEquals(listOf("100", "0", "140", "100"), complete.map { it.getValue("observed_change_seconds") })
        assertEquals("0", complete.first().getValue("start_total_seconds"))
        assertEquals("0", parseExportCsv(csvBytes(slots(hour.plusMinutes(15), hour.plusMinutes(30))).decodeToString())
            .single().getValue("observed_change_seconds"))
        assertTrue(slots(people = setOf("other")).none())
        assertEquals(1, slots(hour, hour.plusNanos(1)).count())
        assertTrue(slots(hour.plusNanos(1), hour.plusMinutes(15)).none())
        // A newer clock can lower a prior value, but a late hour-level correction cannot be assigned to :45.
        val revised = read(1, 80).copy(id = id(614), capturedAt = hour.plusMinutes(15).plusSeconds(6),
            screenTimeUpdatedAt = hour.plusMinutes(15).plusSeconds(6))
        upload(revised, read(4, 200).copy(id = id(615), capturedAt = end.plusMinutes(8), screenTimeUpdatedAt = end.plusMinutes(8)))
        assertEquals(listOf(80, 20, 140, 100), slots().map { it["observed_change_seconds"] })
        val hourly = downloads.getParticipantsCollectionData(study, setOf("fixture"), ParticipantDataType.IosScreenTime, hour, end)
        assertEquals(200, hourly.single()["duration_seconds"])

        val next = listOf(300, 20, 1500, 1600).mapIndexed { i, seconds ->
            val at = end.plusMinutes(15L * (i + 1))
            read(i + 1, seconds).copy(id = id(620 + i), capturedAt = at, observationStart = end,
                observationEnd = end.plusHours(1), screenTimeUpdatedAt = at)
        }
        upload(*next.toTypedArray())
        val corrected = mapper.readTree(jsonBytes(slots(end, end.plusHours(1), typed = true), 4))
        assertEquals(listOf("observed", "correction", "correction", "observed"), corrected.map { it["status"].asText() })
        assertTrue(corrected[1]["observed_change_seconds"].isNull && corrected[2]["observed_change_seconds"].isNull)

        // A phone total does not prove an omitted app had zero usage.
        val app = refreshed.copy(id = id(630), rowKind = ScreenTimeUsageRowKind.application,
            appName = "Maps", bundleIdentifier = "org.example.maps", durationSeconds = 75)
        upload(app)
        fun maps() = parseExportCsv(csvBytes(slots()).decodeToString()).filter { it["bundle_identifier"] == "org.example.maps" }
        val partial = maps()
        assertEquals(listOf("missing", "missing", "first_seen", "missing"), partial.map { it["status"] })
        assertEquals("75", partial[2]["end_total_seconds"])
        assertEquals("", partial[2].getValue("observed_change_seconds"))
        upload(read(2, 20).copy(id = id(631), rowKind = app.rowKind, appName = "Mapas",
            bundleIdentifier = app.bundleIdentifier))
        assertEquals("55", maps()[2]["observed_change_seconds"])

        // Readings from two device families on one account cannot form a pair.
        upload(app.copy(id = id(632), deviceModel = "iPad", durationSeconds = 10))
        val tablet = maps().filter { it["device_model"] == "iPad" }
        assertEquals("first_seen", tablet.last()["status"])
        assertEquals("", tablet.last().getValue("observed_change_seconds"))

        checkScreenTimeStatus(sql, end.plusHours(1))
        sql.execute("SET LOCAL app.authorized_studies = ''")
        val denied = assertThrows(SqlFailures.StorageFailure::class.java) { slots().none() }
        assertEquals("57014", denied.sqlState)
        sql.executeFixture("SELECT set_config('app.authorized_studies', ?, true)", study)
    }

    private fun checkScreenTimeStatus(sql: Statement, latestEnd: OffsetDateTime) {
        sql.connection.prepareStatement(StudyController.MODERN_IOS_UPLOAD_STATUS_SQL).use { ps ->
            ps.setObject(1, study); ps.setInt(2, 10); ps.setInt(3, 0)
            ps.executeQuery().use { rs ->
                assertTrue(rs.next())
                assertEquals("fixture", rs.getString("participant_id"))
                assertEquals(latestEnd.toInstant(), rs.getObject("last_observation_end_at", OffsetDateTime::class.java).toInstant())
            }
        }
        sql.connection.prepareStatement(ScreenTimeUsageCaptures.MODERN_CAPTURE_DAYS_SQL).use { ps ->
            ps.setString(1, study.toString())
            ps.executeQuery().use { rs -> assertTrue(rs.next()); assertEquals("fixture", rs.getString(2)) }
        }
    }

    private fun questionnaireV2(sql: Statement, downloads: DataDownloadService) {
        // Same participant, question and completion time as the frozen submission, inserted out of order.
        sql.executeFixture("""
            INSERT INTO questionnaire_submissions (submission_id, study_id, participant_id, questionnaire_id,
                completed_at, question_title, response) VALUES
                (?, ?, 'fixture', ?, ?, 'Activity, location', NULL),
                (?, ?, 'fixture', ?, ?, 'Activity, location', ARRAY[]::text[]),
                (?, ?, 'fixture', ?, ?, 'Activity, location',
                    ARRAY['a,b', 'x"y', '', NULL, 'a,b', '=1', E'line\nnext']);
        """.trimIndent(), id(45), study, id(41), received, id(44), study, id(41), received, id(43), study, id(41), received)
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

    private fun seedStudyInputs(sql: Statement) {
        val key = id(105)
        sql.execute("""
            RESET ROLE;
            INSERT INTO study_limits (study_id, data_retention, study_ends_at)
            VALUES ('$study', '{}', '${start.plusDays(1)}');
            INSERT INTO api_keys (key_id, study_id, key_hash, key_prefix, scope, created_by, expires_at, participant_id, random_device_id)
            VALUES ('$key', '$study', repeat('e', 64), 'test', 'WRITE', 'fixture', now() + interval '1 day', 'fixture', '$phone');
            INSERT INTO participant_collection_acknowledgment
                (id, study_id, participant_id, source_random_device_id, acknowledged_modules, acknowledged_at, settings_version,
                 received_at, evidence_access_code_id, evidence_api_key_id, decision_seq, platform, build, receipt_provenance,
                 collection_trigger)
            VALUES (gen_random_uuid(), '$study', 'fixture', '$phone', '["android_usage_events"]', '$start', 1, '$start',
                    gen_random_uuid(), '$key', 1, 'android', 'open', 1, 'ENROLLMENT');
            SET LOCAL ROLE chronicle_app;
        """)
        ParticipantHistoryRepository(sql.connection).recordSharedDevice(study, "fixture", phone, null, true, start)
    }

    private fun download(resolver: StorageResolver) {
        val downloads = DataDownloadService(resolver)
        val result = linkedMapOf<String, ByteArray>()
        // The server-made files use ServerMadeExports rather than the stored record reader.
        val serverMade = setOf(ParticipantDataType.IosScreenTime15Min, ParticipantDataType.AndroidCombinedUsage,
            ParticipantDataType.AndroidOriginalChronicleUsage, ParticipantDataType.StudyDates,
            ParticipantDataType.EnrolledDevices, ParticipantDataType.DeviceSharing,
            ParticipantDataType.ParticipantHistory, ParticipantDataType.StudyTeamNotes, ParticipantDataType.ServerAvailability)
        for (type in ParticipantDataType.entries - serverMade) {
            val expected = when (type) {
                ParticipantDataType.AndroidAppUsage -> 4
                ParticipantDataType.AndroidSensor -> 3
                ParticipantDataType.AppUsageSurvey -> 2
                else -> 1
            }
            val rows = download(downloads, type, setOf("fixture"))
            result["$type.json"] = jsonBytes(rows, expected, type.name)
            result["$type.csv"] = csvBytes(rows)
            result["$type.v2.json"] = jsonBytes(download(downloads, type, setOf("fixture"), typed = true), expected, type.name)
            assertTrue(type.name, download(downloads, type, setOf("other")).none())
        }
        val scope = ServerMadeExports.Scope(study, setOf("fixture"), first, last, ZoneOffset.UTC)
        val exports = ServerMadeExports(resolver)
        val combined = exports.combinedUsage(scope, typed = false) as PostgresDownloadWrapper
        assertEquals(listOf(1, 1, 2, 10, 15, 987, 65568), combined.map { it["event_type"].toString().toInt() }.sorted())
        assertEquals(id(17).toString(), combined.single { it["activity_class"] == "org.example.MainActivity" }
            .getValue("client_event_id").toString())
        result["AndroidCombinedUsage.separated.csv"] = csvBytes(combined)
        questionnaireAndDiaries(resolver, downloads, result)
        System.getenv("STORAGE_EXPORT_DIR")?.let { directory ->
            val root = Path.of(directory)
            require(root.isAbsolute)
            Files.createDirectory(root)
            val pg = Files.createDirectory(root.resolve("pg19"))
            result.forEach { (file, bytes) -> Files.write(pg.resolve(file), bytes, CREATE_NEW) }
            val support = Files.createDirectory(root.resolve("support"))
            for ((name, rows) in listOf(
                "StudyDates" to exports.studyDates(scope),
                "EnrolledDevices" to exports.enrolledDevices(scope, typed = false),
                "DeviceSharing" to exports.deviceSharing(scope, typed = false),
            )) {
                Files.write(support.resolve("$name.csv"), csvBytes(rows as PostgresDownloadWrapper), CREATE_NEW)
            }
            System.getenv("STORAGE_PUBLISHED_DIR")?.let {
                PublishedResearchExports(mapper, phone, ::id).writeReference(
                    Path.of(it), Files.createDirectory(root.resolve("reference")), result,
                )
            }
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
            ParticipantDataType.AndroidAppUsage -> service.getParticipantsUsageEventsData(study, people, first, last, typed = typed)
            ParticipantDataType.AndroidChronicleDiagnostics ->
                service.getParticipantsUploadDiagnosticsData(study, people, first, last, ZoneOffset.UTC, typed)
            ParticipantDataType.AndroidSensor -> service.getParticipantsAndroidSensorData(study, people, first, last, typed = typed)
            ParticipantDataType.AppUsageSurvey -> service.getParticipantsAppUsageSurveyData(study, people, first, last, ZoneOffset.UTC, typed)
            else -> service.getParticipantsCollectionData(study, people, type, first, last, typed)
        } as PostgresDownloadWrapper
    }
}

private class PublishedResearchExports(
    private val mapper: ObjectMapper, private val phone: UUID, private val id: (Int) -> UUID,
) {
    // Retain the entire pre-split, pinned PG19 reference. The platform compares the changed columns
    // and all newly separated outputs, including the independent session, on disk in every format.
    fun writeReference(directory: Path, reference: Path, result: Map<String, ByteArray>) {
        val hashes = Files.readAllLines(Path.of("../tests/deployment/storage-preprocessing.expected.jsonl"))
            .map { mapper.readTree(it) }.filter { it.has("publishedSha256") }
            .associate { it.required("file").asText() to it.required("publishedSha256").asText() }
        assertEquals(78, hashes.size)
        val yaml = "QuestionnaireResponses.yaml"
        val publishedYaml = "ec77cdcee26555d7db53141083a445eee5ca578a14b8fa6f1ff65074f25069a6"
        val digest = MessageDigest.getInstance("SHA-256")
        val changed = setOf("AndroidUsageEvents", "AndroidBattery", "AndroidDeviceSettings", "AndroidConnectivity",
            "AndroidUploadDiagnostics", "AndroidSensorAvailability", "IosUserIdentification", "IosScreenTime")
        for ((file, hash) in hashes + (yaml to publishedYaml)) {
            val published = Files.readAllBytes(directory.resolve(file))
            assertEquals("Published $file", hash, HexFormat.of().formatHex(digest.digest(published)))
            val expected = if (file == yaml) Files.readAllBytes(directory.resolve("QuestionnaireResponses.json"))
                else currentInputs(file, published.decodeToString()).encodeToByteArray()
            Files.write(reference.resolve(file), expected, CREATE_NEW)
            if (file.substringBefore('.') !in changed) assertArrayEquals(file, expected, result.getValue(file))
        }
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
            "AndroidBattery" -> currentBatteryInputs(csvFile, published)
            // Version 2 requires a UUID and a reread flag, and the phone reports its zone when reading.
            "AndroidUsageEvents" -> if (csvFile) {
                published.replace("legacy usage / 3,$phone,", "${id(16)},$phone,false")
                    .replace("02:00:00Z,,$phone,", "02:00:00Z,${id(17)},$phone,false")
                    .replace("02:00:01Z,,$phone,", "02:00:01Z,${id(18)},$phone,false")
            } else currentUsageEventJson(file, published)
            else -> published
        }
    }

    private fun currentBatteryInputs(csvFile: Boolean, published: String): String {
        if (csvFile) {
            val lines = published.lines()
            val row = lines.single { it.contains(",android battery / 3,") }
            return lines.first() + "\n" + row.replace("CHARGING,,,,,", "CHARGING,AC,GOOD,251,4123,") + "\n"
        }
        val row = mapper.readTree(published).single { it["sample_id"].asText() == "android battery / 3" } as ObjectNode
        row.put("plug_type", "AC").put("health", "GOOD").put("temperature_deci_c", 251).put("voltage_millivolts", 4123)
        return "[$row]"
    }

    private fun currentUsageEventJson(file: String, published: String): String {
        val rows = mapper.readTree(published)
        for (i in 1..3) {
            val row = rows[i] as ObjectNode
            row.put("client_event_id", id(15 + i).toString()).put("uncertain_reread", false)
            if (file.endsWith(".v2.json")) row.put("timezone_provenance", "reported_at_read")
        }
        return rows.toString()
    }
}
