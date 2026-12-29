package com.openlattice.chronicle.study

import com.openlattice.chronicle.UsageEnrollmentFixtures.EnrollmentDevice
import com.openlattice.chronicle.collection.AndroidCollectionSection
import com.openlattice.chronicle.collection.AndroidSourceSetting
import com.openlattice.chronicle.collection.CollectionSettings
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.pilotExportColumns
import com.geekbeast.mappers.mappers.ObjectMappers
import com.openlattice.chronicle.parseExportCsv
import com.openlattice.chronicle.ChronicleServerTests
import com.openlattice.chronicle.UsageEnrollmentFixtures.enrollUsageFixture
import com.openlattice.chronicle.UsageEnrollmentFixtures.prepareUsageFixture
import com.openlattice.chronicle.UsageEnrollmentFixtures.storedUsageTimestamps
import com.openlattice.chronicle.android.ChronicleData
import com.openlattice.chronicle.android.AndroidSensorSample
import com.openlattice.chronicle.android.AndroidSensorType
import com.openlattice.chronicle.android.ChronicleUsageEvent
import com.openlattice.chronicle.client.ChronicleClient
import com.openlattice.chronicle.collection.BatteryChargingState
import com.openlattice.chronicle.collection.BatteryHealth
import com.openlattice.chronicle.collection.BatteryPlugType
import com.openlattice.chronicle.collection.BatterySample
import com.openlattice.chronicle.controllers.AuthTokenController
import com.openlattice.chronicle.data.ParticipationStatus
import com.openlattice.chronicle.generated.BrowserDownloadContracts
import com.openlattice.chronicle.services.download.DataDownloadService
import com.openlattice.chronicle.storage.ScreenTimeUsageCaptures
import com.openlattice.chronicle.services.upload.AppDataUploadService
import com.openlattice.chronicle.storage.rls.RLSRequestContext
import com.openlattice.chronicle.util.tests.TestDataFactory
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID
import org.junit.Assert
import org.junit.Test

/** Download columns of 19 Dec 2026 that only the PG19 layout stores; the V17 download names them and leaves them empty. */
private val PG19_ONLY_COLUMNS: Map<ParticipantDataType, Set<String>> = mapOf(
    ParticipantDataType.AndroidBattery to setOf("trigger"),
    ParticipantDataType.AndroidChronicleDiagnostics to setOf("exit_reason", "app_version_before", "app_version_after",
        "read_window_start", "read_window_end", "rows_returned", "standby_bucket", "background_restricted", "prompt_id",
        "prompt_outcome"),
    ParticipantDataType.AndroidConnectionStatus to setOf("random_device_id", "airplane_mode"),
    ParticipantDataType.AndroidSettingsHistory to setOf("random_device_id", "trigger", "configuration_changes",
        "screen_timeout_millis", "stay_awake_while_charging", "auto_time", "auto_time_zone", "screen_lock_set",
        "chronicle_battery_optimized", "data_saver_enabled", "home_screen_app", "screen_width_pixels",
        "screen_height_pixels", "screen_density_dpi", "screen_xdpi", "screen_ydpi", "display_rotation"),
    ParticipantDataType.IosScreenTime to setOf("selected_app_count", "selected_category_count",
        "selected_web_domain_count", "selection_changed_at"),
)

/** Participant downloads select rows by their own instant: independently optional, half-open bounds over GET and browser POST. */
class ParticipantExportBoundsTest : ChronicleServerTests() {
    private val chronicleClient: ChronicleClient = clientUser1
    private val santiago = ZoneId.of("America/Santiago")

    private val collectionDatasets = mapOf(
        ParticipantDataType.AndroidBattery to ("sample_id" to "sample_timestamp"),
        ParticipantDataType.AndroidSensorAvailability to ("random_device_id" to "reported_at"),
    )

    @Test
    fun androidUsageExportIncludesEveryPreprocessingColumnInCsvAndJson() {
        val study = chronicleClient.studyApi.createStudy(Study(title = "Preprocessing export", contact = "test@openlattice.com"))
        prepareUsageFixture(chronicleClient, study)
        val (participant, _) = uploadedExportParticipant(study, listOf(OffsetDateTime.parse("2026-09-06T01:00:00-03:00")))
        val required = setOf("event_timestamp", "timezone", "app_package_name", "interaction_type",
            "application_label", "study_id", "participant_id",
            "client_event_id", "random_device_id", "uncertain_reread")
        val identity = mutableMapOf<String, Pair<String?, String?>>()
        val missing = listOf("csv", "json").associateWith { format ->
            val response = downloadParticipantData(study, ExportBoundsCase(listOf(participant), null, null, format, "GET"))
            Assert.assertEquals(format, 200, response.statusCode())
            val row = exportRows(format, response.body()).single()
            identity[format] = row["random_device_id"] to row["uncertain_reread"]
            required - row.keys
        }
        Assert.assertEquals("CSV and JSON preprocessing columns", emptyMap<String, Set<String>>(), missing.filterValues { it.isNotEmpty() })
        // The reader keeps equal-looking occurrences apart by (device, receipt) and treats
        // only a receipt the phone marked as not re-read as its own occurrence.
        for ((format, values) in identity) {
            val (device, uncertain) = values
            Assert.assertEquals(format, device, UUID.fromString(device).toString())
            Assert.assertEquals(format, "false", uncertain)
        }
    }

    @Test
    fun typedJsonUsesTheSameAuthenticatedGetAndBrowserPost() {
        val study = chronicleClient.studyApi.createStudy(Study(title = "Typed export", contact = "test@example.org"))
        prepareUsageFixture(chronicleClient, study)
        val timestamp = OffsetDateTime.parse("2026-09-06T01:00:00-03:00")
        val (participant, historicalId) = seedHistoricalUsage(study, timestamp)
        val get = ExportBoundsCase(listOf(participant), null, null, "json", "GET", schemaVersion = 2)
        val read = downloadParticipantData(study, get)
        val browser = downloadParticipantData(study, get.copy(method = "POST"))
        Assert.assertEquals(200, read.statusCode())
        Assert.assertEquals(200, browser.statusCode())
        val mapper = ObjectMappers.getJsonMapper()
        val row = mapper.readTree(read.body()).single()
        Assert.assertEquals(row, mapper.readTree(browser.body()).single())
        Assert.assertEquals(historicalId.toString(), row.path("client_event_id").asText())
        Assert.assertTrue(row.path("event_type").isIntegralNumber)
        Assert.assertTrue(row.path("uncertain_reread").isNull)
        Assert.assertTrue("historical rows have no enrolled device", row.path("random_device_id").isNull)
        Assert.assertEquals(400, downloadParticipantData(study, get.copy(format = "csv")).statusCode())
        Assert.assertEquals(400, downloadParticipantData(study, get.copy(schemaVersion = 3)).statusCode())

        val (modernParticipant, _) = uploadedExportParticipant(study, listOf(timestamp), unknownZoneAndUncertainReread = true)
        val modern = downloadParticipantData(study, get.copy(scope = listOf(modernParticipant)))
        Assert.assertEquals(200, modern.statusCode())
        val modernRow = mapper.readTree(modern.body()).single()
        Assert.assertEquals("", modernRow.path("timezone").asText())
        Assert.assertEquals("unknown", modernRow.path("timezone_provenance").asText())
        Assert.assertTrue(modernRow.path("uncertain_reread").booleanValue())
        val modernDevice = modernRow.path("random_device_id").asText()
        Assert.assertEquals(modernDevice, UUID.fromString(modernDevice).toString())
    }

    /**
     * The device and the re-read flag are independently nullable: a row stored after the server knew the phone's
     * device but before the phone recorded the flag has a device and no flag; a fully historical row has neither.
     * CSV leaves an absent value empty, both JSON forms write null, and the flag is a JSON boolean, never a string.
     */
    @Test
    fun usageExportWritesTheDeviceAndRereadFlagIndependentlyInEveryFormat() {
        val study = chronicleClient.studyApi.createStudy(Study(title = "Legacy identity export", contact = "test@example.org"))
        prepareUsageFixture(chronicleClient, study)
        val timestamp = OffsetDateTime.parse("2026-09-06T01:00:00-03:00")
        val legacy = TestDataFactory.participant(ParticipationStatus.ENROLLED)
        chronicleClient.studyApi.registerParticipant(study, legacy)
        val knownDevice = UUID.randomUUID()
        val withDevice = insertLegacyUsage(study, legacy.participantId, timestamp, knownDevice, "org.example.known")
        val historical = insertLegacyUsage(study, legacy.participantId, timestamp.plusMinutes(1), null, "org.example.historical")
        val (modern, modernEvents) = uploadedExportParticipant(study, listOf(timestamp))
        val modernId = modernEvents.single().clientEventId.toString()
        val scope = listOf(legacy.participantId, modern)
        val mapper = ObjectMappers.getJsonMapper()
        // client_event_id -> (random_device_id, uncertain_reread) as each format writes them.
        val csv = parseExportCsv(downloadParticipantData(study, ExportBoundsCase(scope, null, null, "csv", "GET")).body())
            .associate { it.getValue("client_event_id") to (it["random_device_id"] to it["uncertain_reread"]) }
        Assert.assertEquals(mapOf(
            withDevice.toString() to (knownDevice.toString() to ""),
            historical.toString() to ("" to ""),
        ), csv - modernId)
        Assert.assertEquals("false", csv.getValue(modernId).second)
        for (version in listOf(null, 2)) {
            val response = downloadParticipantData(study, ExportBoundsCase(scope, null, null, "json", "GET", schemaVersion = version))
            Assert.assertEquals("JSON v${version ?: 1}", 200, response.statusCode())
            val rows = mapper.readTree(response.body()).associateBy { it.path("client_event_id").asText() }
            val label = "JSON v${version ?: 1}"
            Assert.assertEquals(label, knownDevice.toString(), rows.getValue(withDevice.toString()).path("random_device_id").asText())
            Assert.assertTrue(label, rows.getValue(withDevice.toString()).path("uncertain_reread").isNull)
            Assert.assertTrue(label, rows.getValue(historical.toString()).path("random_device_id").isNull)
            Assert.assertTrue(label, rows.getValue(historical.toString()).path("uncertain_reread").isNull)
            val current = rows.getValue(modernId).path("uncertain_reread")
            Assert.assertTrue("$label: $current", current.isBoolean && !current.booleanValue())
        }
    }

    /**
     * Rows at one instant come out in one order, by device and then receipt, so two downloads of the same data are
     * byte-identical; the rows are stored in the reverse of that order.
     */
    @Test
    fun usageRowsAtOneInstantDownloadInOneOrder() {
        val study = chronicleClient.studyApi.createStudy(Study(title = "Same-instant export", contact = "test@example.org"))
        prepareUsageFixture(chronicleClient, study)
        val timestamp = OffsetDateTime.parse("2026-09-06T01:00:00-03:00")
        val participant = TestDataFactory.participant(ParticipationStatus.ENROLLED)
        chronicleClient.studyApi.registerParticipant(study, participant)
        val first = UUID(0, 1)
        val second = UUID(0, 2)
        // (device, receipt) in export order: devices ascending with the device-less row last, receipts ascending.
        val expected = listOf(first to UUID(0, 11), first to UUID(0, 12), second to UUID(0, 11), second to UUID(0, 12), null to UUID(0, 13))
        expected.reversed().forEachIndexed { index, (device, receipt) ->
            insertLegacyUsage(study, participant.participantId, timestamp, device, "org.example.same$index", receipt)
        }
        val case = ExportBoundsCase(listOf(participant.participantId), null, null, "csv", "GET")
        val download = downloadParticipantData(study, case).body()
        Assert.assertEquals(expected.map { it.second.toString() }, parseExportCsv(download).map { it.getValue("client_event_id") })
        Assert.assertEquals(download, downloadParticipantData(study, case).body())
    }

    /** Sensor samples and availability reports at one instant likewise come out in one order, whatever their storage order. */
    @Test
    fun sensorAndCollectionRowsAtOneInstantDownloadInOneOrder() {
        val api = chronicleClient.studyApi
        val study = api.createStudy(Study(title = "Same-instant collection export", contact = "test@example.org"))
        prepareUsageFixture(chronicleClient, study, setOf(AndroidCollectionSource.SENSOR_ACCELEROMETER))
        val participant = TestDataFactory.participant(ParticipationStatus.ENROLLED)
        api.registerParticipant(study, participant)
        val device = EnrollmentDevice()
        val mobile = enrollUsageFixture(study, participant.participantId, device).mobileApi
        val instant = OffsetDateTime.parse("2026-09-06T01:00:00-03:00")
        val ids = (1..4).map { UUID.fromString("00000000-0000-4000-8000-00000000000$it") }
        val samples = ids.reversed().map { AndroidSensorSample(it, AndroidSensorType.accelerometer, instant, "America/Santiago", x = 1f) }
        Assert.assertEquals(samples.size, mobile.uploadAndroidSensorDataReceiptV4(
            study, participant.participantId, device.randomDeviceId, samples).acceptedIds.size)
        ids.reversed().forEach { insertAvailability(study, participant.participantId, instant.toInstant(), it) }
        // Bounded to the one instant, so rows the enrollment itself stores stay out.
        val case = ExportBoundsCase(listOf(participant.participantId), instant, instant.plusNanos(1_000_000), "csv", "GET")
        for ((type, column) in listOf("AndroidSensor" to "sample_id", "AndroidSensorAvailability" to "random_device_id")) {
            val download = downloadParticipantData(study, case, type).body()
            Assert.assertEquals(type, ids.map { it.toString() }, parseExportCsv(download).map { it.getValue(column) })
            Assert.assertEquals(type, download, downloadParticipantData(study, case, type).body())
        }
    }

    @Test
    fun everyExportTableHasOneDownloadWithAllResearchColumns() {
        val study = chronicleClient.studyApi.createStudy(Study(title = "Export tables", contact = "test@example.org"))
        val participant = TestDataFactory.participant()
        chronicleClient.studyApi.registerParticipant(study, participant)
        // The V17 layout has no tables for the PG19-only types, and the combined, Original Chronicle and server-made
        // files are built from other tables' rows rather than read from one table of their own.
        val built = setOf(ParticipantDataType.IosScreenTime15Min, ParticipantDataType.AndroidCombinedUsage,
            ParticipantDataType.AndroidOriginalChronicleUsage, ParticipantDataType.StudyDates,
            ParticipantDataType.EnrolledDevices, ParticipantDataType.DeviceSharing,
            ParticipantDataType.ServerAvailability)
        val exports = ParticipantDataType.entries.filterNot { it in built }.associateWith { DataDownloadService.exportRows(it) }
            .filterValues { it.table.name !in DataDownloadService.PG19_ONLY_TABLES }
        val byTable = exports.entries.groupBy { it.value.table.name }
        Assert.assertEquals(emptyMap<String, List<ParticipantDataType>>(), byTable.filterValues { it.size != 1 }
            .mapValues { (_, entries) -> entries.map { it.key } })
        val missing = sortedMapOf<String, Set<String>>()
        val unexpected = sortedMapOf<String, Set<String>>()
        hds.connection.use { connection ->
            for ((type, export) in exports) {
                val table = export.table.name
                val expected = connection.metaData.getColumns(null, "public", table, null).use { columns ->
                    buildSet { while (columns.next()) add(columns.getString("COLUMN_NAME")) }
                }
                Assert.assertTrue("Database columns for $table", expected.isNotEmpty())
                val storageOnly = when (type) {
                    ParticipantDataType.IosScreenTime -> setOf(
                        ScreenTimeUsageCaptures.CAPTURE_ORDER_COLUMN, ScreenTimeUsageCaptures.LABELS_HASH_COLUMN,
                        ScreenTimeUsageCaptures.CAPTURE_SEQUENCE_GENERATION_COLUMN,
                        ScreenTimeUsageCaptures.CAPTURE_SEQUENCE_COLUMN,
                    )
                    // V17 usage rows still carry the user label and activity class; App Usage shows neither.
                    ParticipantDataType.AndroidAppUsage -> setOf("usage_identity_version", "username", "activity_class")
                    // V17 availability rows still carry the screen fields, which moved to Settings History.
                    ParticipantDataType.AndroidSensorAvailability -> setOf("screen_width_pixels", "screen_height_pixels",
                        "screen_density_dpi", "display_rotation", "screen_xdpi", "screen_ydpi")
                    else -> emptySet()
                }
                // A stored-row definition an export names lists every stored column it does not keep for storage
                // only, and nothing that is not stored; diagnostics names its table only.
                val declared = export.table.columns.map { it.name }.toSet()
                if (declared.isNotEmpty()) {
                    Assert.assertEquals("Declared $table columns that are not stored", emptySet<String>(), declared - expected)
                    Assert.assertEquals("Stored $table columns missing from the definition for $type", emptySet<String>(),
                        expected - declared - storageOnly)
                }
                val request = ExportBoundsCase(listOf(participant.participantId), null, null, "csv", "GET", type)
                val response = downloadParticipantData(study, request)
                Assert.assertEquals(type.name, 200, response.statusCode())
                val header = response.body().lineSequence().first().split(',').toSet()
                (expected - header - storageOnly).takeIf { it.isNotEmpty() }?.let { missing["$type"] = it }
                // Columns a download names beyond its V17 table: calculated ones, and fields of 19 Dec 2026 that only
                // the PG19 layout stores, which the V17 download leaves empty.
                val calculated = if (type == ParticipantDataType.AppUsageSurvey) setOf("answer_lag_seconds") else emptySet()
                (header - expected - calculated - PG19_ONLY_COLUMNS[type].orEmpty()).takeIf { it.isNotEmpty() }
                    ?.let { unexpected["$type"] = it }
                (PG19_ONLY_COLUMNS[type].orEmpty() - header).takeIf { it.isNotEmpty() }?.let { missing["$type"] = it }
            }
        }
        Assert.assertEquals("Stored columns missing from the downloads", emptyMap<String, Set<String>>(), missing)
        Assert.assertEquals("Download columns that are neither stored nor PG19-only", emptyMap<String, Set<String>>(), unexpected)
    }

    @Test
    fun androidSensorDownloadIncludesBothSensorsAndAcceptsAnOptionalFilter() {
        val api = chronicleClient.studyApi
        val study = api.createStudy(Study(title = "Sensor export", contact = "test@openlattice.com"))
        prepareUsageFixture(chronicleClient, study, setOf(AndroidCollectionSource.SENSOR_ACCELEROMETER,
            AndroidCollectionSource.SENSOR_GYROSCOPE))
        val participant = TestDataFactory.participant(ParticipationStatus.ENROLLED)
        api.registerParticipant(study, participant)
        val device = EnrollmentDevice()
        val mobile = enrollUsageFixture(study, participant.participantId, device).mobileApi
        val sensors = setOf(AndroidSensorType.accelerometer, AndroidSensorType.gyroscope)
        val samples = sensors.map { AndroidSensorSample(UUID.randomUUID(), it, OffsetDateTime.now(), "America/Santiago", x = 1f) }
        Assert.assertEquals(samples.size, mobile.uploadAndroidSensorDataReceiptV4(
            study, participant.participantId, device.randomDeviceId, samples).acceptedIds.size)
        val selected = setOf(AndroidSensorType.gyroscope.name)
        for (format in listOf("csv", "json")) for (method in listOf("GET", "POST")) {
            val request = ExportBoundsCase(listOf(participant.participantId), null, null, format, method)
            for (filter in listOf(emptySet(), selected)) {
                val response = downloadParticipantData(study, request, "AndroidSensor", filter)
                val label = "$format $method sensors=$filter"
                Assert.assertEquals(label, 200, response.statusCode())
                val expected = samples.filter { filter.isEmpty() || it.sensor.name in filter }.map { it.sensor.name }
                Assert.assertEquals(label, expected.sorted(), exportRows(format, response.body()).map { it.getValue("sensor_type") }.sorted())
            }
        }
    }

    @Test
    fun synchronousExportBoundsAreIndependentlyOptionalAcrossGetAndBrowserPost() {
        val api = chronicleClient.studyApi
        val study = api.createStudy(Study(title = "Optional export bounds", contact = "test@openlattice.com"))
        prepareUsageFixture(chronicleClient, study)
        val times = listOf("2026-09-05T23:59:00-04:00", "2026-09-06T01:00:00-03:00", "2026-09-07T00:00:00-03:00")
            .map(OffsetDateTime::parse)
        val participants = List(2) { uploadedExportParticipant(study, times) }
        val ranges = listOf(null to null, times[1] to null, null to times[2], times[1] to times[2], times[2] to times[1], times[1] to times[1])
        val cases = listOf(participants.take(1), participants).flatMap { scope ->
            ranges.flatMap { range -> listOf("csv", "json").flatMap { format -> listOf("GET", "POST").map { method ->
                ExportBoundsCase(scope.map { it.first }, range.first, range.second, format, method)
            } } }
        }
        cases.forEach { case ->
            val response = downloadParticipantData(study, case)
            val label = "${case.method} ${case.format} ${case.start} ${case.end}"
            val invalid = case.start != null && case.end != null && !case.end.isAfter(case.start)
            Assert.assertEquals("$label: ${response.body()}", if (invalid) 400 else 200, response.statusCode())
            if (!invalid) {
                val expected = participants.filter { it.first in case.scope }.flatMap { (participantId, events) ->
                    events.filter { (case.start == null || !it.timestamp.isBefore(case.start)) &&
                        (case.end == null || it.timestamp.isBefore(case.end)) }
                        .map { it.clientEventId.toString() to participantId }
                }.toMap()
                val rows = exportRows(case.format, response.body())
                Assert.assertEquals(label, expected.size, rows.size)
                Assert.assertEquals(label, expected, rows.associate { it.getValue("client_event_id") to it.getValue("participant_id") })
            }
        }
    }

    private data class ExportBoundsCase(
        val scope: List<String>, val start: OffsetDateTime?, val end: OffsetDateTime?, val format: String, val method: String,
        val dataType: ParticipantDataType = ParticipantDataType.AndroidAppUsage,
        val schemaVersion: Int? = null,
    )

    /** Older stored rows remain exportable after the upload endpoint starts requiring V2 receipts. */
    private fun seedHistoricalUsage(study: UUID, timestamp: OffsetDateTime): Pair<String, UUID> {
        val participant = TestDataFactory.participant(ParticipationStatus.ENROLLED)
        chronicleClient.studyApi.registerParticipant(study, participant)
        return participant.participantId to insertLegacyUsage(study, participant.participantId, timestamp, null, "org.example.historical")
    }

    /** A usage row stored before receipts carried an identity version: [device] is null for rows older than V13. */
    private fun insertLegacyUsage(
        study: UUID, participantId: String, timestamp: OffsetDateTime, device: UUID?, app: String,
        eventId: UUID = UUID.randomUUID(),
    ): UUID {
        hds.connection.use { connection ->
            connection.prepareStatement("""
                INSERT INTO chronicle_usage_events (study_id, participant_id, app_package_name, interaction_type,
                    event_type, event_timestamp, timezone, username, application_label, uploaded_at, client_event_id,
                    random_device_id)
                VALUES (?, ?, ?, 'Activity Resumed', 1, ?, 'America/Santiago', '', 'Fixture', now(), ?, ?)
            """.trimIndent()).use { statement ->
                statement.setString(1, study.toString())
                statement.setString(2, participantId)
                statement.setString(3, app)
                statement.setObject(4, timestamp)
                statement.setString(5, eventId.toString())
                statement.setObject(6, device)
                Assert.assertEquals(1, statement.executeUpdate())
            }
        }
        return eventId
    }

    private fun uploadedExportParticipant(
        study: UUID, times: List<OffsetDateTime>, unknownZoneAndUncertainReread: Boolean = false,
    ): Pair<String, List<ChronicleUsageEvent>> {
        val api = chronicleClient.studyApi
        val participant = TestDataFactory.participant(ParticipationStatus.ENROLLED)
        api.registerParticipant(study, participant)
        val device = EnrollmentDevice()
        val mobile = enrollUsageFixture(study, participant.participantId, device).mobileApi
        val template = TestDataFactory.chronicleUsageEvents(1).single() as ChronicleUsageEvent
        val events = times.map { time ->
            template.copy(
                timestamp = time, timezone = if (unknownZoneAndUncertainReread) "" else "America/Santiago",
                clientEventId = UUID.randomUUID(), usageIdentityVersion = 2, uncertainReread = unknownZoneAndUncertainReread,
            )
        }
        Assert.assertEquals(events.size, mobile.uploadAndroidUsageEventDataV4(
            study, participant.participantId, device.randomDeviceId, ChronicleData(events)).acceptedIds.size)
        RLSRequestContext.withSystemContext {
            testServer.context.getBean(AppDataUploadService::class.java).drainEventStorage()
        }
        Assert.assertEquals(times.map { it.toInstant() }.toSet(), storedUsageTimestamps(study, participant.participantId))
        return participant.participantId to events
    }

    private fun downloadParticipantData(
        study: UUID,
        case: ExportBoundsCase,
        dataType: String = case.dataType.name,
        sensorTypes: Set<String> = emptySet(),
    ): HttpResponse<String> {
        val token = activeFixtureToken(testUser1)
        val csrf = "fixture-csrf"
        val parameters = mutableListOf(StudyApi.DATA_TYPE to dataType, StudyApi.RESPONSE_TYPE to case.format)
        parameters += case.scope.map { StudyApi.PARTICIPANT_ID to it }
        parameters += sensorTypes.map { "sensorTypes" to it }
        case.start?.let { parameters += StudyApi.START_DATE to it.toString() }
        case.end?.let { parameters += StudyApi.END_DATE to it.toString() }
        case.schemaVersion?.let { parameters += "schemaVersion" to it.toString() }
        if (case.method == "POST") parameters += BrowserDownloadContracts.BROWSER_DOWNLOAD_CSRF_FIELD to csrf
        val encoded = parameters.joinToString("&") { (key, value) -> "$key=${URLEncoder.encode(value, StandardCharsets.UTF_8)}" }
        val path = "http://localhost:$testHttpPort${StudyApi.BASE}/$study/participants/data"
        val request = if (case.method == "GET") HttpRequest.newBuilder(URI("$path?$encoded"))
            .header("Authorization", "Bearer $token").GET()
        else HttpRequest.newBuilder(URI(path)).header("Content-Type", "application/x-www-form-urlencoded")
            .header("Cookie", "${AuthTokenController.AUTH_COOKIE_NAME}=$token; ${AuthTokenController.CSRF_COOKIE_NAME}=$csrf")
            .POST(HttpRequest.BodyPublishers.ofString(encoded))
        return HttpClient.newHttpClient().send(request.build(), HttpResponse.BodyHandlers.ofString())
    }

    /**
     * Battery and availability exports select rows by their own instant with the same half-open bounds as
     * usage. Rows a millisecond before, at and after each bound, at Santiago's two clock changes, for two participants:
     * every bound mode, CSV and JSON, GET and browser POST returns exactly the rows inside, in time order, battery
     * instants in their row's zone; a range with no rows still carries the CSV header.
     */
    @Test
    fun pilotCollectionExportsHonorEveryBoundMode() {
        val api = chronicleClient.studyApi
        val study = api.createStudy(Study(title = "Collection export bounds", contact = "test@openlattice.com"))
        prepareUsageFixture(chronicleClient, study)
        val settings = api.getStudySetting(study, StudySettingType.DataCollection) as CollectionSettings
        api.updateStudySettings(study, StudySettingType.DataCollection, settings.copy(android = AndroidCollectionSection(settings.android.sources +
            (AndroidCollectionSource.BATTERY to AndroidSourceSetting.defaultFor(AndroidCollectionSource.BATTERY).withEnabled(true)))))
        val fallBack = checkNotNull(santiago.rules.nextTransition(Instant.parse("2026-03-01T00:00:00Z"))).instant
        val springForward = checkNotNull(santiago.rules.nextTransition(fallBack)).instant
        val instants = listOf(fallBack, springForward).flatMap { listOf(it.minusMillis(1), it, it.plusMillis(1)) }
        val seeded = List(2) { seedCollectionRows(study, instants) }
        val start = fallBack.atZone(santiago).toOffsetDateTime()
        val end = springForward.atZone(santiago).toOffsetDateTime()
        val ranges = listOf(null to null, start to null, null to end, start to end, end.plusDays(1) to end.plusDays(2))
        val variants = listOf("csv", "json").flatMap { format -> listOf("GET", "POST").map { method -> format to method } }
        val selections = collectionDatasets.keys.flatMap { type ->
            listOf(seeded.take(1), seeded).flatMap { scope -> ranges.map { range -> Triple(type, scope, range) } }
        }
        for ((type, scope, range) in selections) {
            val inside = instants.filter { (range.first == null || it >= range.first!!.toInstant()) &&
                (range.second == null || it < range.second!!.toInstant()) }
            val expected = scope.flatMap { rows -> inside.map { rows.idsByInstant(type).getValue(it) } }
            variants.forEach { (format, method) ->
                assertCollectionExport(study,
                    ExportBoundsCase(scope.map { it.participantId }, range.first, range.second, format, method, type), expected)
            }
        }
    }

    /** One participant's rows of each collection dataset, keyed by the instant they were captured or reported. */
    private data class SeededCollection(
        val participantId: String, val batteryIds: Map<Instant, String>, val availabilityDevices: Map<Instant, String>,
    ) {
        fun idsByInstant(type: ParticipantDataType) =
            if (type == ParticipantDataType.AndroidBattery) batteryIds else availabilityDevices
    }

    /** Battery samples through the phone API and one availability snapshot per instant (a device each) through SQL. */
    private fun seedCollectionRows(study: UUID, instants: List<Instant>): SeededCollection {
        val participant = TestDataFactory.participant(ParticipationStatus.ENROLLED)
        chronicleClient.studyApi.registerParticipant(study, participant)
        val device = EnrollmentDevice()
        val mobile = enrollUsageFixture(study, participant.participantId, device).mobileApi
        val samples = instants.associateWith { instant ->
            BatterySample(UUID.randomUUID().toString(), instant.atZone(santiago).toOffsetDateTime(), "America/Santiago", 50,
                BatteryChargingState.DISCHARGING, BatteryPlugType.UNPLUGGED, 250, 4000, BatteryHealth.GOOD)
        }
        mobile.uploadBatteryTelemetryV4(study, participant.participantId, device.randomDeviceId, samples.values.toList())
        val devices = instants.associateWith { instant -> insertAvailability(study, participant.participantId, instant) }
        return SeededCollection(participant.participantId, samples.mapValues { it.value.id }, devices.mapValues { it.value.toString() })
    }

    private fun insertAvailability(
        study: UUID, participantId: String, reportedAt: Instant, deviceId: UUID = UUID.randomUUID(),
    ): UUID = deviceId.also {
        hds.connection.use { connection ->
            connection.prepareStatement("""
                INSERT INTO android_device_sensor_availability (study_id, participant_id, random_device_id, available_sensors, reported_at)
                VALUES (?, ?, ?, '{light}', ?)
            """.trimIndent()).use { statement ->
                statement.setObject(1, study)
                statement.setString(2, participantId)
                statement.setObject(3, deviceId)
                statement.setObject(4, reportedAt.atOffset(ZoneOffset.UTC))
                statement.executeUpdate()
            }
        }
    }

    /** Exactly the [expected] rows, in time order, battery instants in their row's zone, and the documented columns. */
    private fun assertCollectionExport(study: UUID, case: ExportBoundsCase, expected: List<String>) {
        val (idColumn, timeColumn) = collectionDatasets.getValue(case.dataType)
        val columns = pilotExportColumns.getValue(case.dataType)
        val label = "${case.dataType} ${case.method} ${case.format} ${case.start} ${case.end} ${case.scope}"
        val response = downloadParticipantData(study, case)
        Assert.assertEquals("$label: ${response.body()}", 200, response.statusCode())
        val rows = exportRows(case.format, response.body())
        Assert.assertEquals(label, expected.sorted(), rows.map { it.getValue(idColumn) }.sorted())
        val times = rows.map { OffsetDateTime.parse(it.getValue(timeColumn)) }
        Assert.assertEquals("$label in time order", times.map { it.toInstant() }.sorted(), times.map { it.toInstant() })
        if (case.dataType == ParticipantDataType.AndroidBattery) times.forEach {
            Assert.assertEquals("$label offset of $it", santiago.rules.getOffset(it.toInstant()), it.offset)
        }
        if (case.format == "csv") {
            Assert.assertEquals("$label header", columns, response.body().lineSequence().first().split(',').toSet())
        } else rows.forEach { Assert.assertEquals(label, columns, it.keys) }
    }

    private fun exportRows(format: String, body: String): List<Map<String, String>> = if (format == "json") {
        ObjectMappers.getJsonMapper().readTree(body).map { row ->
            row.fields().asSequence().associate { (key, value) -> key to (if (value.isNull) "" else value.asText()) }
        }
    } else {
        parseExportCsv(body)
    }

}
