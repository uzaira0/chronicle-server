package com.openlattice.chronicle.services.upload

import com.openlattice.chronicle.collection.IosCollectionSource
import com.openlattice.chronicle.collection.IosBuild
import com.openlattice.chronicle.collection.IosCollectionAcknowledgment
import com.openlattice.chronicle.collection.IosCollectionSection
import com.openlattice.chronicle.collection.IosSourceSetting
import com.openlattice.chronicle.collection.AndroidCollectionSection
import com.openlattice.chronicle.collection.CollectionSettings
import com.codahale.metrics.MetricRegistry
import com.codahale.metrics.health.HealthCheckRegistry
import com.geekbeast.jdbc.DataSourceManager
import com.hazelcast.core.HazelcastInstance
import com.openlattice.chronicle.audit.AuditService
import com.openlattice.chronicle.audit.RecordingAuditingManager
import com.openlattice.chronicle.audit.recordingAuditService
import com.openlattice.chronicle.auditing.AuditEventType
import com.openlattice.chronicle.auditing.AuditingManager
import com.openlattice.chronicle.authorization.AuthorizationManager
import com.openlattice.chronicle.configuration.ChronicleStorageConfiguration
import com.openlattice.chronicle.configuration.ErrorSanitizationConfig
import com.openlattice.chronicle.configuration.JacksonSecurityConfig
import com.openlattice.chronicle.configuration.MobileApiRequestFilter.Companion.RANDOM_DEVICE_ID_HEADER
import com.openlattice.chronicle.contract.ChronicleContractTestSchema
import com.openlattice.chronicle.contract.seedEnrolledParticipant
import com.openlattice.chronicle.controllers.ChronicleServerExceptionHandler
import com.openlattice.chronicle.controllers.StudyController
import com.openlattice.chronicle.controllers.StudyV4Controller
import com.openlattice.chronicle.controllers.TestSecurityUtils
import com.openlattice.chronicle.data.ParticipationStatus
import com.openlattice.chronicle.generated.UploadLimits
import com.openlattice.chronicle.hazelcast.HazelcastMap
import com.openlattice.chronicle.services.delete.DataDeletionMode
import com.openlattice.chronicle.services.delete.DataDeletionOrchestrator
import com.openlattice.chronicle.services.delete.ServerSweepTestFixture
import com.openlattice.chronicle.services.download.DataDownloadService
import com.openlattice.chronicle.services.enrollment.EnrollmentManager
import com.openlattice.chronicle.services.studies.seedCollectionDecision
import com.openlattice.chronicle.services.studies.ParticipantCollectionAcknowledgmentService
import com.openlattice.chronicle.services.webhooks.WebhookService
import com.openlattice.chronicle.storage.StorageResolver
import com.openlattice.chronicle.storage.rls.RLSConnectionContext
import com.openlattice.chronicle.storage.rls.RLSRequestContext
import com.openlattice.chronicle.study.ParticipantDataType
import com.openlattice.chronicle.study.Study
import com.openlattice.chronicle.study.StudyFeature
import com.openlattice.chronicle.util.RandomDeviceIdUtils
import java.sql.ResultSet
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import org.springframework.http.MediaType
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.setup.MockMvcBuilders

/**
 * iOS Screen Time over the real v4 route into `ios_screen_time_usage`, as the runtime database role: a retried
 * capture stores nothing new, a later capture of the same window is stored beside it, the export keeps the newest
 * capture of each window, and erasing the participant removes the rows while a purge cutoff fences replays.
 */
class IosScreenTimeUsageEndToEndTest : ServerSweepTestFixture() {
    private val mapper = JacksonSecurityConfig().secureObjectMapper()
    private val sourceDevice = "ios-device-1"

    private data class Window(val start: OffsetDateTime, val end: OffsetDateTime)

    @Test fun emptySchemaOneUploadDoesNotAdvanceReceiptOrEnqueueDataWebhook() = withRoute { route ->
        assertEquals(0, route.upload(PARTICIPANT))
        assertEquals(null, route.lastScreenTimeReceipt())
        route.verifyDataSubmissionCount(0)

        val reading = record(Window(HOUR, HOUR.plusHours(1)), HOUR.plusMinutes(30), 30, app = "Maps")
        assertEquals(1, route.upload(PARTICIPANT, reading))
        val receipt = checkNotNull(route.lastScreenTimeReceipt())
        assertEquals(0, route.upload(PARTICIPANT))
        assertEquals(receipt, route.lastScreenTimeReceipt())
        route.verifyDataSubmissionCount(1)
    }

    @Test fun sameSecondCorrectionsSurviveRetryAndExportInReceivedOrder() = withRoute { route ->
        val window = Window(HOUR, HOUR.plusHours(1))
        val initial = record(window, HOUR.plusMinutes(30), 120, app = "Maps")
            .copy(id = UUID.fromString("ffffffff-ffff-4fff-8fff-ffffffffffff"))
        val correction = initial.copy(id = UUID.fromString("00000000-0000-4000-8000-000000000001"), durationSeconds = 90)
        assertEquals(2, route.upload(PARTICIPANT, initial, correction))
        assertEquals(1, route.upload(PARTICIPANT, initial.copy(id = UUID.randomUUID())))
        assertEquals(listOf(90, 120), route.stored(PARTICIPANT).map { it.second }.sorted())
        assertEquals(listOf("Maps" to 90), route.exported(HOUR, HOUR.plusHours(1)))
        assertEquals(90.0, route.deltaTotals().values.single(), 0.0)
    }

    @Test fun aBatchRetainsAReturnToAnEarlierValueAndReplaysIdempotently() = withRoute { route ->
        val window = Window(HOUR, HOUR.plusHours(1))
        val initial = record(window, HOUR.plusHours(2), 120, app = "Maps")
            .copy(captureSequenceGeneration = UUID.randomUUID(), captureSequence = 1)
        val correction = initial.copy(id = UUID.randomUUID(), durationSeconds = 90, captureSequence = 2)
        val recapture = initial.copy(id = UUID.randomUUID(), captureSequence = 3)
        assertEquals(3, route.upload(PARTICIPANT, initial, correction, recapture))
        assertEquals(3, route.upload(PARTICIPANT, initial, correction, recapture))
        assertEquals(listOf(90, 120, 120), route.stored(PARTICIPANT).map { it.second }.sorted())
        assertEquals(listOf("Maps" to 120), route.exported(HOUR, HOUR.plusHours(1)))
        assertEquals(120.0, route.deltaTotals().values.single(), 0.0)
    }

    @Test fun aDelayedOlderCaptureDoesNotReplaceANewerLegacyCapture() = withRoute { route ->
        val window = Window(HOUR, HOUR.plusHours(1))
        val newer = record(window, HOUR.plusHours(2), 120, app = "Maps")
        val delayed = newer.copy(id = UUID.randomUUID(), capturedAt = HOUR.plusMinutes(75), durationSeconds = 90)
        assertEquals(1, route.upload(PARTICIPANT, newer))
        assertEquals(1, route.upload(PARTICIPANT, delayed))
        assertEquals(listOf(90, 120), route.stored(PARTICIPANT).map { it.second }.sorted())
        assertEquals(listOf("Maps" to 120), route.exported(HOUR, HOUR.plusHours(1)))
        assertEquals(120.0, route.deltaTotals().values.single(), 0.0)
    }

    @Test fun aClockCorrectionDoesNotHideARetainedRecapture() = withRoute { route ->
        val window = Window(HOUR, HOUR.plusHours(1))
        val initial = record(window, HOUR.plusHours(2), 120, app = "Maps")
            .copy(captureSequenceGeneration = UUID.randomUUID(), captureSequence = 1)
        val correction = initial.copy(id = UUID.randomUUID(), capturedAt = HOUR.plusHours(3), durationSeconds = 90, captureSequence = 2)
        val recapture = initial.copy(id = UUID.randomUUID(), capturedAt = HOUR.plusMinutes(75), captureSequence = 3)
        assertEquals(1, route.upload(PARTICIPANT, recapture))
        assertEquals(2, route.upload(PARTICIPANT, correction, initial))
        assertEquals(3, route.upload(PARTICIPANT, recapture, correction, initial))
        assertEquals(listOf(90, 120, 120), route.stored(PARTICIPANT).map { it.second }.sorted())
        assertEquals(listOf("Maps" to 120), route.exported(HOUR, HOUR.plusHours(1)))
        assertEquals(120.0, route.deltaTotals().values.single(), 0.0)
    }

    @Test fun sequencesAreComparableOnlyInsideTheirGeneration() = withRoute { route ->
        val window = Window(HOUR, HOUR.plusHours(1))
        val initial = record(window, HOUR.plusHours(3), 120, app = "Maps")
            .copy(captureSequenceGeneration = UUID.randomUUID(), captureSequence = 100)
        val correction = initial.copy(id = UUID.randomUUID(), capturedAt = HOUR.plusMinutes(75), durationSeconds = 90, captureSequence = 101)
        val reset = initial.copy(id = UUID.randomUUID(), capturedAt = HOUR.plusHours(2), durationSeconds = 150,
            captureSequenceGeneration = UUID.randomUUID(), captureSequence = 1)
        val legacy = initial.copy(id = UUID.randomUUID(), capturedAt = HOUR.plusHours(4), durationSeconds = 210,
            captureSequenceGeneration = null, captureSequence = null)
        assertEquals(3, route.upload(PARTICIPANT, reset, correction, initial))
        assertEquals(listOf("Maps" to 150), route.exported(HOUR, HOUR.plusHours(1)))
        assertEquals(150.0, route.deltaTotals().values.single(), 0.0)
        assertEquals(1, route.upload(PARTICIPANT, legacy))
        assertEquals(listOf("Maps" to 210), route.exported(HOUR, HOUR.plusHours(1)))
        assertEquals(210.0, route.deltaTotals().values.single(), 0.0)
        assertEquals(listOf(90, 120, 150, 210), route.stored(PARTICIPANT).map { it.second }.sorted())
    }

    @Test fun incompleteOrNonpositiveCaptureSequencesRefuseTheWholeBatch() = withRoute { route ->
        val capture = record(Window(HOUR, HOUR.plusHours(1)), HOUR.plusHours(2), 120, app = "Maps")
        val generation = UUID.randomUUID()
        for (invalid in listOf(capture.copy(captureSequenceGeneration = generation), capture.copy(captureSequence = 1),
            capture.copy(captureSequenceGeneration = generation, captureSequence = 0))) {
            assertEquals(UploadLimits.UPLOAD_ROW_REJECTED_CODE, route.refusalCode(PARTICIPANT, capture, invalid))
        }
        assertEquals(emptyList<Pair<String, Int>>(), route.stored(PARTICIPANT))
    }

    @Test fun capturesOneMicrosecondApartRetainBothInstantsOnTheUploadRoute() = withRoute { route ->
        val initial = record(Window(HOUR, HOUR.plusHours(1)), HOUR.plusMinutes(30).plusNanos(123456000), 120, app = "Maps")
        val later = initial.copy(id = UUID.randomUUID(), capturedAt = initial.capturedAt.plusNanos(1000))
        assertEquals(2, route.upload(PARTICIPANT, initial, later))
        assertEquals(1, route.upload(PARTICIPANT, initial))
        assertEquals(2, route.stored(PARTICIPANT).size)
    }

    @Test fun acceptedUnicodeLabelsFitTheCaptureKeyAndRetriesRemainIdempotent() = withRoute { route ->
        val random = java.util.Random(42)
        val labels = List(2) { buildString { repeat(500) { append((0x400 + random.nextInt(0x4000)).toChar()) } } }
        val capture = record(Window(HOUR, HOUR.plusHours(1)), HOUR.plusMinutes(30), 120, app = labels[0])
            .copy(bundleIdentifier = "com.example.app", categoryName = labels[1])
        assertEquals(1, route.upload(PARTICIPANT, capture))
        assertEquals(1, route.upload(PARTICIPANT, capture.copy(id = UUID.randomUUID())))
        assertEquals(listOf(labels[0] to 120), route.exported(HOUR, HOUR.plusHours(1)))
    }

    @Test fun aDelayedRereadKeepsReadoutZonesWithoutClaimingAnObservationZone() = withRoute { route ->
        val start = OffsetDateTime.parse("2026-01-24T04:00:00Z")
        val window = Window(start, start.plusHours(1))
        val first = record(window, start.plusMinutes(75), 120, app = "Maps")
            .copy(timezoneIdentifier = "America/New_York")
        val later = first.copy(id = UUID.randomUUID(), capturedAt = start.plusDays(2).plusMinutes(30),
            timezoneIdentifier = "America/Santiago", durationSeconds = 180)
        assertEquals(1, route.upload(PARTICIPANT, first))
        assertEquals(1, route.upload(PARTICIPANT, later))
        assertEquals(listOf("Maps" to 180), route.exported(start, window.end))
        assertEquals(setOf(LocalDate.parse("2026-01-24"), LocalDate.parse("2026-01-26")),
            route.iosUniqueDates(PARTICIPANT).toSet())
        route.assertHistoricalWindow(window, first, later)
    }

    /** Export contract: every timestamp of a raw Screen Time row prints in the row's recorded zone, as other modules do. */
    @Test fun exportContractScreenTimeTimestampsUseTheRecordedZone() = withRoute { route ->
        val start = OffsetDateTime.parse("2026-01-24T04:00:00Z")
        val window = Window(start, start.plusHours(1))
        val capture = record(window, start.plusDays(2), 180, app = "Maps")
            .copy(timezoneIdentifier = "America/Santiago")
        assertEquals(1, route.upload(PARTICIPANT, capture))

        val row = route.exportedRows(start, window.end).single()
        val recorded = java.time.ZoneId.of("America/Santiago")
        assertEquals(recorded.id, row["timezone"])
        val instants = mapOf("captured_at" to capture.capturedAt, "observation_start" to start, "observation_end" to window.end)
        for ((column, instant) in instants) {
            assertEquals(column, instant.atZoneSameInstant(recorded).toOffsetDateTime(), row[column])
        }
        val uploadedAt = row["uploaded_at"] as OffsetDateTime
        assertEquals(recorded.rules.getOffset(uploadedAt.toInstant()), uploadedAt.offset)
    }

    @Test fun unresolvedReadoutZoneDeliversTheRowWithoutAddingALocalDay() = withRoute { route ->
        val start = OffsetDateTime.parse("2026-01-24T03:00:00Z")
        val window = Window(start, start.plusHours(1))
        val unknown = record(window, start.plusMinutes(90), 120, app = "Maps")
            .copy(timezoneIdentifier = "America/Chronicle_Future")
        val known = record(window, OffsetDateTime.parse("2026-01-26T02:00:00Z"), 90, app = "Calendar")
        assertEquals(2, route.upload(PARTICIPANT, unknown, known))

        val exported = route.exportedRows(start, window.end).associateBy { it["app_name"] }
        assertEquals(setOf("Maps", "Calendar"), exported.keys)
        assertEquals(unknown.timezoneIdentifier, exported.getValue("Maps")["timezone"])
        assertEquals(unknown.capturedAt, exported.getValue("Maps")["captured_at"])
        assertEquals(known.capturedAt.withOffsetSameInstant(ZoneOffset.ofHours(-3)), exported.getValue("Calendar")["captured_at"])
        assertEquals(listOf(LocalDate.parse("2026-01-25")), route.iosUniqueDates(PARTICIPANT))
    }

    @Test fun unusedAmbientAudioUploadIsNotExposed() = withRoute { route -> route.assertAmbientAudioRetired() }

    @Test fun bareAppleLabelsSurviveRetryRecaptureAndExportWithoutAppDomainCollisions() = withRoute { route ->
        val window = Window(HOUR, HOUR.plusHours(1))
        val first = record(window, HOUR.plusMinutes(30), 120, app = "example.com")
            .copy(bundleIdentifier = null, categoryName = "Travel")
        val web = record(window, first.capturedAt, 60, web = "example.com").copy(categoryName = "Travel", pickupCount = null)
        val emptyDomain = web.copy(id = UUID.randomUUID(), webDomain = "", durationSeconds = 30)
        val rows = listOf(first, web, emptyDomain)
        assertEquals(3, route.upload(PARTICIPANT, *rows.toTypedArray()))
        assertEquals(3, route.upload(PARTICIPANT, *rows.map { it.copy(id = UUID.randomUUID()) }.toTypedArray()))
        assertEquals(3, route.stored(PARTICIPANT).size)
        val later = rows.map { it.copy(id = UUID.randomUUID(), capturedAt = HOUR.plusMinutes(45),
            durationSeconds = it.durationSeconds + 10) }
        assertEquals(3, route.upload(PARTICIPANT, *later.toTypedArray()))
        assertEquals(6, route.stored(PARTICIPANT).size)
        val expected = setOf("example.com" to 130, "example.com" to 70, "" to 40)
        assertEquals(expected, route.exported(HOUR, HOUR.plusHours(1)).toSet())
        assertEquals(mapOf(
            (ScreenTimeUsageRowKind.application to "example.com") to 130.0,
            (ScreenTimeUsageRowKind.webDomain to "example.com") to 70.0,
            (ScreenTimeUsageRowKind.webDomain to "") to 40.0,
        ), route.deltaTotals())
    }

    @Test fun aRowWhoseLabelsContradictItsKindIsRefusedAsARowDefect() = withRoute { route ->
        val window = Window(HOUR, HOUR.plusHours(1))
        val app = record(window, HOUR.plusMinutes(30), 120, app = "Maps")
        val code = route.refusalCode(PARTICIPANT, app, app.copy(id = UUID.randomUUID(), webDomain = "example.com"))
        assertEquals(UploadLimits.UPLOAD_ROW_REJECTED_CODE, code)
        assertEquals(emptyList<Pair<String, Int>>(), route.stored(PARTICIPANT))
    }

    @Test fun emptyDomainsInDifferentCategoriesHaveIndependentDeltas() = withRoute { route ->
        val window = Window(HOUR, HOUR.plusHours(1))
        val first = record(window, HOUR.plusMinutes(30), 60, web = "")
            .copy(categoryName = "Travel", pickupCount = null)
        val second = first.copy(id = UUID.randomUUID(), categoryName = "Education", durationSeconds = 120)
        assertEquals(2, route.upload(PARTICIPANT, first, second))
        val later = listOf(first, second).map {
            it.copy(id = UUID.randomUUID(), capturedAt = HOUR.plusMinutes(45), durationSeconds = it.durationSeconds + 30)
        }
        assertEquals(2, route.upload(PARTICIPANT, *later.toTypedArray()))
        assertEquals(setOf("" to 90, "" to 150), route.exported(HOUR, HOUR.plusHours(1)).toSet())
        assertEquals(mapOf((ScreenTimeUsageRowKind.webDomain to "") to 240.0), route.deltaTotals())
    }

    /**
     * Every accepted upload names the highest Screen Time record schema this server stores, so an app enrolled
     * before the hour totals existed learns it on its next upload. A schema-2 upload then stores the hour totals.
     */
    @Test fun theUploadReplyAdvertisesTheRecordSchemaThatStoresHourTotals() = withRoute { route ->
        val window = Window(HOUR, HOUR.plusHours(1))
        val app = record(window, HOUR.plusMinutes(30), 120, app = "Maps")
        val v1 = route.send(PARTICIPANT, listOf(app))
        assertEquals(v1.contentAsString, 200, v1.status)
        assertEquals("2", v1.getHeader(ScreenTimeUsageEnvelope.SCHEMA_HEADER))
        assertEquals(2, ScreenTimeUsageEnvelope.MAX_SCHEMA_VERSION)

        val device = record(window, HOUR.plusMinutes(45), 1_800).copy(
            rowKind = ScreenTimeUsageRowKind.DEVICE_HOUR, appName = null, bundleIdentifier = null, pickupCount = null,
            firstPickupAt = HOUR.plusMinutes(1), longestActivityStart = HOUR.plusMinutes(5),
            longestActivityEnd = HOUR.plusMinutes(20), pickupsWithoutAppCount = 1,
            screenTimeUpdatedAt = HOUR.plusMinutes(44), deviceModel = "iPhone",
        )
        val category = device.copy(
            id = UUID.randomUUID(), rowKind = ScreenTimeUsageRowKind.CATEGORY_HOUR, categoryName = "Navigation",
            durationSeconds = 600, firstPickupAt = null, longestActivityStart = null, longestActivityEnd = null,
            pickupsWithoutAppCount = null,
        )
        val later = app.copy(id = UUID.randomUUID(), capturedAt = HOUR.plusMinutes(45), durationSeconds = 600,
            screenTimeUpdatedAt = HOUR.plusMinutes(44), deviceModel = "iPhone")
        val v2 = route.send(PARTICIPANT, listOf(device, category, later), schemaVersion = 2)
        assertEquals(v2.contentAsString, 200, v2.status)
        assertEquals("2", v2.getHeader(ScreenTimeUsageEnvelope.SCHEMA_HEADER))
        assertEquals(mapOf(
            (ScreenTimeUsageRowKind.application to "com.example.maps") to 600.0,
            (ScreenTimeUsageRowKind.DEVICE_HOUR to "(device)") to 1_800.0,
            (ScreenTimeUsageRowKind.CATEGORY_HOUR to "Navigation") to 600.0,
        ), route.deltaTotals())

        // The same hour totals in a schema-1 envelope are a row defect: the version names the record shape.
        val refused = route.send(PARTICIPANT, listOf(device.copy(id = UUID.randomUUID())))
        assertEquals(400, refused.status)
        assertEquals(UploadLimits.UPLOAD_ROW_REJECTED_CODE, mapper.readTree(refused.contentAsString).path("code").asText())
    }

    /**
     * A server that stored only record schema 1 took a reduced copy of each app row (the bundle id as the name when
     * Apple gave none, no schema 2 values); the iPhone app re-sends the original under the same record ID once the
     * server stores schema 2. The re-send completes the stored row as the runtime role and gets the reply a new row
     * gets (HTTP 200, the record count, the atomic-count receipt and the schema), which is what the phone reads to
     * clear the row (chronicle-ios ApiClient.postScreenTimeData).
     */
    @Test fun aResentOriginalCompletesItsReducedRowAndGetsTheReceiptOfANewRow() = withRoute { route ->
        val window = Window(HOUR, HOUR.plusHours(1))
        fun original(app: String) = record(window, HOUR.plusMinutes(30), 120, app = app).copy(
            appName = null, screenTimeUpdatedAt = HOUR.plusMinutes(29), deviceModel = "iPhone",
            captureSequenceGeneration = UUID.randomUUID(), captureSequence = 1,
        )
        val resent = original("Maps")
        val reduced = resent.copy(appName = resent.bundleIdentifier, screenTimeUpdatedAt = null, deviceModel = null)
        assertEquals(1, route.upload(PARTICIPANT, reduced))

        val completion = route.send(PARTICIPANT, listOf(resent), schemaVersion = 2)
        val insert = route.send(PARTICIPANT, listOf(original("Calendar")), schemaVersion = 2)
        fun reply(response: MockHttpServletResponse) = listOf(response.status, response.contentAsString,
            response.getHeader("X-Chronicle-Screen-Time-Receipt"), response.getHeader(ScreenTimeUsageEnvelope.SCHEMA_HEADER))
        assertEquals(listOf(200, "1", "atomic-count-v1", "2"), reply(insert))
        assertEquals(reply(insert), reply(completion))

        assertEquals(listOf("com.example.maps" to "iPhone", null to "iPhone"), route.appNamesAndDeviceModels(PARTICIPANT))
    }

    /** Screen Time is admitted on ios_screen_time alone: turning it off refuses the upload, whatever Android collects. */
    @Test fun screenTimeRequiresTheEnabledScreenTimeSource() = withRoute { route ->
        route.disableScreenTime()
        val capture = record(Window(HOUR, HOUR.plusHours(1)), HOUR.plusMinutes(30), 120, app = "Maps")
        route.upload(PARTICIPANT, capture, expectedStatus = 403)
        assertEquals(emptyList<Pair<String, Int>>(), route.stored(PARTICIPANT))
        assertEquals(false, route.uploadStatus().containsKey(PARTICIPANT))
    }

    @Test fun repeatedCapturesAreIdempotentExportNewestAndEraseWithTheParticipant() = withRoute { route ->
        val testStarted = Instant.now()
        val window = Window(HOUR, HOUR.plusHours(1))
        val first = record(window, capturedAt = HOUR.plusMinutes(70), seconds = 300, app = "Instagram")
        val web = record(window, capturedAt = HOUR.plusMinutes(70), seconds = 45, web = "example.com")

        assertEquals(2, route.upload(PARTICIPANT, first, web))
        // A lost response: the phone sends the same capture again with fresh record ids.
        assertEquals(2, route.upload(PARTICIPANT, first.copy(id = UUID.randomUUID()), web.copy(id = UUID.randomUUID())))
        assertEquals(listOf("Instagram" to 300, "example.com" to 45), route.stored(PARTICIPANT))

        // The next run re-reads the hour with a grown total.
        val later = first.copy(id = UUID.randomUUID(), capturedAt = HOUR.plusMinutes(130), durationSeconds = 900)
        assertEquals(1, route.upload(PARTICIPANT, later))
        assertEquals(listOf("Instagram" to 300, "example.com" to 45, "Instagram" to 900), route.stored(PARTICIPANT))
        assertEquals(setOf("Instagram" to 900, "example.com" to 45), route.exported(HOUR.minusDays(1), HOUR.plusDays(1)).toSet())
        assertEquals("a window belongs to the range holding its start", emptyList<Pair<String, Int>>(),
            route.exported(HOUR.plusHours(1), HOUR.plusDays(1)))

        route.upload(CONTROL, first.copy(id = UUID.randomUUID()))
        assertEquals(listOf(AuditEventType.SCREEN_TIME_UPLOAD), route.uploadAuditEvents().distinct())
        val status = route.uploadStatus().getValue(PARTICIPANT)
        assertEquals(3L, status.committedRows)
        // Latest committed is the server's receipt time, never the phone's capture clock (HOUR is months ago).
        assertTrue(status.lastCommittedAt!!.toInstant() >= testStarted.minusSeconds(60))
        assertEquals(window.end.toInstant(), status.lastObservationEndAt!!.toInstant())
        assertEquals(listOf(HOUR.toLocalDate()), route.iosUniqueDates(PARTICIPANT))

        route.erase(PARTICIPANT, DataDeletionMode.WITHDRAW_AND_ERASE)
        assertEquals(emptyList<Pair<String, Int>>(), route.stored(PARTICIPANT))
        assertEquals(false, route.uploadStatus().containsKey(PARTICIPANT))
        assertEquals("another participant keeps its rows", listOf("Instagram" to 300), route.stored(CONTROL))
    }

    @Test fun aPurgeCutoffFencesReplayedCapturesAndAdmitsNewOnes() = withRoute { route ->
        val now = OffsetDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.SECONDS)
        val old = record(Window(now.minusHours(2), now.minusHours(1)), capturedAt = now.minusMinutes(30), seconds = 600, app = "Maps")
        val straddling = record(Window(now.minusMinutes(10), now.plusMinutes(50)), capturedAt = now.plusMinutes(51),
            seconds = 2700, app = "Maps")
        assertEquals(2, route.upload(PARTICIPANT, old, straddling))
        route.erase(PARTICIPANT, DataDeletionMode.COLLECTED_DATA_PURGE)
        assertEquals(emptyList<Pair<String, Int>>(), route.stored(PARTICIPANT))

        // A whole-hour total cannot be clipped to the part after the purge, even if it was recaptured later.
        val fresh = record(Window(now.plusMinutes(50), now.plusMinutes(110)), capturedAt = now.plusMinutes(55),
            seconds = 60, app = "Maps")
        assertEquals(UploadLimits.UPLOAD_ROW_REJECTED_CODE, route.refusalCode(PARTICIPANT,
            old.copy(id = UUID.randomUUID(), capturedAt = now.plusMinutes(2)), straddling, fresh))
        assertEquals(emptyList<Pair<String, Int>>(), route.stored(PARTICIPANT))
        assertEquals(1, route.upload(PARTICIPANT, fresh))
        assertEquals(listOf("Maps" to 60), route.stored(PARTICIPANT))
        assertEquals(listOf("Maps" to 60), route.exported(now.minusDays(1), now.plusDays(1)))
    }

    private fun record(window: Window, capturedAt: OffsetDateTime, seconds: Int, app: String? = null, web: String? = null) =
        ScreenTimeUsageRecord(
            id = UUID.randomUUID(),
            rowKind = if (web == null) ScreenTimeUsageRowKind.application else ScreenTimeUsageRowKind.webDomain,
            capturedAt = capturedAt,
            observationStart = window.start,
            observationEnd = window.end,
            timezoneIdentifier = "America/Santiago",
            appName = app,
            bundleIdentifier = app?.let { "com.example.${it.lowercase()}" },
            webDomain = web,
            durationSeconds = seconds,
            pickupCount = 2,
        )

    private inner class Route(
        private val study: UUID,
        private val storage: StorageResolver,
        private val controller: StudyController,
        private val mvc: MockMvc,
        private val audit: RecordingAuditingManager,
    ) {
        private val participantScope = RLSConnectionContext("ios-device", setOf(study), isAdmin = false)

        fun uploadStatus() = RLSRequestContext.withContext(participantScope) { controller.getIosUploadStatus(study) }

        fun lastScreenTimeReceipt(): OffsetDateTime? = postgres.createConnection("").use { connection ->
            connection.prepareStatement("SELECT max(ios_last_ping) FROM participant_stats WHERE study_id = ? AND participant_id = ?").use {
                it.setObject(1, study)
                it.setString(2, PARTICIPANT)
                it.executeQuery().use { rows ->
                    check(rows.next())
                    rows.getObject(1, OffsetDateTime::class.java)
                }
            }
        }

        fun verifyDataSubmissionCount(expected: Int) {
            Mockito.verify(controller.webhookService, Mockito.times(expected)).enqueueEvent(any(), any(), any(), any())
        }

        fun disableScreenTime() {
            val settings = CollectionSettings(android = AndroidCollectionSection(), ios = IosCollectionSection(mapOf(
                IosCollectionSource.SCREEN_TIME to IosSourceSetting(enabled = false),
            )), settingsVersion = 2)
            postgres.createConnection("").use { connection ->
                connection.prepareStatement("""
                    UPDATE studies SET settings = jsonb_set(settings, '{DataCollection}', ?::jsonb) WHERE study_id = ?
                """.trimIndent()).use {
                    it.setString(1, mapper.writeValueAsString(settings))
                    it.setObject(2, study)
                    assertEquals(1, it.executeUpdate())
                }
            }
        }

        fun assertAmbientAudioRetired() {
            val response = mvc.perform(post("/chronicle/v4/study/$study/participant/$PARTICIPANT/ios/ambient-audio")
                .contextPath("/chronicle").header(RANDOM_DEVICE_ID_HEADER, sourceDevice)
                .contentType(MediaType.APPLICATION_JSON).content("[]")).andReturn().response
            assertEquals(404, response.status)
            assertEquals(false, ParticipantDataType.entries.any { it.name == "AmbientAudio" })
            postgres.createConnection("").use { connection ->
                connection.createStatement().use { statement ->
                    statement.executeQuery("SELECT to_regclass('public.ambient_audio_events')").use { rows ->
                        check(rows.next())
                        assertEquals(null, rows.getString(1))
                    }
                }
            }
        }

        fun upload(participant: String, vararg records: ScreenTimeUsageRecord, expectedStatus: Int = 200): Int {
            val response = send(participant, records.toList())
            assertEquals(response.contentAsString, expectedStatus, response.status)
            if (response.status == 200) assertEquals("atomic-count-v1", response.getHeader("X-Chronicle-Screen-Time-Receipt"))
            return if (response.status == 200) response.contentAsString.toInt() else 0
        }

        /** The ApiError code of a refused upload. */
        fun refusalCode(participant: String, vararg records: ScreenTimeUsageRecord): String {
            val response = send(participant, records.toList())
            assertEquals(response.contentAsString, 400, response.status)
            assertEquals(null, response.getHeader("X-Chronicle-Screen-Time-Receipt"))
            return mapper.readTree(response.contentAsString).path("code").asText()
        }

        fun send(participant: String, records: List<ScreenTimeUsageRecord>, schemaVersion: Int = 1): MockHttpServletResponse {
            val envelope = ScreenTimeUsageEnvelope(schemaVersion = schemaVersion, randomDeviceId = sourceDevice,
                studyId = study.toString(), participantId = participant, generatedAt = OffsetDateTime.now(), records = records)
            return RLSRequestContext.withContext(participantScope) {
                mvc.perform(post("/chronicle/v4/study/$study/participant/$participant/ios/screen-time")
                    .contextPath("/chronicle")
                    .header(RANDOM_DEVICE_ID_HEADER, sourceDevice)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(mapper.writeValueAsString(envelope))).andReturn().response
            }
        }

        /** Every stored row of [participant] as (app or domain, seconds), in capture order. */
        fun stored(participant: String): List<Pair<String, Int>> = postgres.createConnection("").use { connection ->
            connection.prepareStatement("""
                SELECT coalesce(app_name, web_domain), duration_seconds, random_device_id FROM ios_screen_time_usage
                WHERE study_id = ? AND participant_id = ? ORDER BY captured_at, duration_seconds DESC
            """.trimIndent()).use { statement ->
                statement.setObject(1, study); statement.setString(2, participant)
                statement.executeQuery().use { rows ->
                    generateSequence {
                        if (!rows.next()) return@generateSequence null
                        assertEquals(RandomDeviceIdUtils.deriveRandomDeviceId(study, participant, sourceDevice),
                            rows.getObject(3, UUID::class.java))
                        rows.getString(1) to rows.getInt(2)
                    }.toList()
                }
            }
        }

        /** Every stored row of [participant] as (app name, device model), in storage order. */
        fun appNamesAndDeviceModels(participant: String): List<Pair<String?, String?>> = postgres.createConnection("").use { connection ->
            connection.prepareStatement("""
                SELECT app_name, device_model FROM ios_screen_time_usage
                WHERE study_id = ? AND participant_id = ? ORDER BY capture_order
            """.trimIndent()).use { statement ->
                statement.setObject(1, study); statement.setString(2, participant)
                statement.executeQuery().use { rows ->
                    generateSequence { if (rows.next()) rows.getString(1) to rows.getString(2) else null }.toList()
                }
            }
        }

        fun exported(start: OffsetDateTime, end: OffsetDateTime): List<Pair<String, Int>> =
            exportedRows(start, end).map { row ->
                ((row["app_name"] as String).ifEmpty { row["web_domain"] as String }) to row["duration_seconds"] as Int
            }

        fun exportedRows(start: OffsetDateTime, end: OffsetDateTime): List<Map<String, Any>> =
            RLSRequestContext.withContext(participantScope) {
                DataDownloadService(storage).getParticipantsCollectionData(
                    study, setOf(PARTICIPANT), ParticipantDataType.IosScreenTime, start, end,
                ).toList()
            }

        fun uploadAuditEvents(): List<AuditEventType> = audit.events.map { it.eventType }

        fun assertHistoricalWindow(window: Window, vararg expected: ScreenTimeUsageRecord) =
            postgres.createConnection("").use { connection ->
                connection.prepareStatement("""
                    SELECT capture.captured_at, capture.observation_start, capture.observation_end, capture.timezone,
                           delta.bucket_start_utc, delta.bucket_end_utc, delta.source_timezone
                    FROM ios_screen_time_usage capture LEFT JOIN screen_time_usage_deltas delta USING (study_id, record_id)
                    WHERE capture.study_id = ? AND capture.participant_id = ? ORDER BY capture.captured_at
                """.trimIndent()).use { statement ->
                    statement.setObject(1, study)
                    statement.setString(2, PARTICIPANT)
                    statement.executeQuery().use { rows -> assertHistoricalCaptures(rows, window, expected) }
                }
            }

        private fun assertHistoricalCaptures(rows: ResultSet, window: Window, expected: Array<out ScreenTimeUsageRecord>) {
            fun instant(column: Int) = rows.getObject(column, OffsetDateTime::class.java)?.toInstant()
            for ((index, record) in expected.withIndex()) {
                assertTrue(rows.next())
                assertEquals(record.capturedAt.toInstant(), instant(1))
                assertEquals(window.start.toInstant(), instant(2))
                assertEquals(window.end.toInstant(), instant(3))
                assertEquals(record.timezoneIdentifier, rows.getString(4))
                if (index == expected.lastIndex) {
                    assertEquals(window.start.toInstant(), instant(5))
                    assertEquals(window.end.toInstant(), instant(6))
                    assertEquals("the delta view carries the recorded zone", record.timezoneIdentifier, rows.getString(7))
                }
            }
            assertEquals(false, rows.next())
        }

        fun deltaTotals(): Map<Pair<ScreenTimeUsageRowKind, String>, Double> = postgres.createConnection("").use { connection ->
            connection.prepareStatement("""
                SELECT row_kind, entity_key, sum(usage_delta_seconds) FROM screen_time_usage_deltas
                WHERE study_id = ? AND participant_id = ? GROUP BY row_kind, entity_key
            """.trimIndent()).use { statement ->
                statement.setObject(1, study); statement.setString(2, PARTICIPANT)
                statement.executeQuery().use { rows ->
                    generateSequence {
                        if (!rows.next()) return@generateSequence null
                        val kind = ScreenTimeUsageRowKind.entries.single { it.wire == rows.getString(1) }
                        (kind to rows.getString(2)) to rows.getDouble(3)
                    }.toMap()
                }
            }
        }

        fun iosUniqueDates(participant: String): List<LocalDate> = postgres.createConnection("").use { connection ->
            connection.prepareStatement("SELECT unnest(ios_unique_dates) FROM participant_stats WHERE study_id = ? AND participant_id = ?").use {
                it.setObject(1, study); it.setString(2, participant)
                it.executeQuery().use { rows ->
                    generateSequence { if (rows.next()) rows.getObject(1, LocalDate::class.java) else null }.toList()
                }
            }
        }

        fun erase(participant: String, mode: DataDeletionMode) {
            val orchestrator = DataDeletionOrchestrator(storage, Mockito.mock(AuditingManager::class.java))
            val operation = RLSRequestContext.withSystemContext {
                orchestrator.quarantineParticipant(study, participant, mode, "screen-time-test", UUID.randomUUID())
            }
            assertEquals("COMPLETED", orchestrator.eraseNow(operation, study, "screen-time-owner").status)
        }
    }

    private fun withRoute(test: (Route) -> Unit) {
        val study = UUID.randomUUID()
        seed(study, PARTICIPANT, features = setOf(StudyFeature.CHRONICLE_DATA_COLLECTION))
        postgres.createConnection("").use { connection ->
            seedEnrolledParticipant(connection, study, CONTROL)
            listOf(PARTICIPANT, CONTROL).forEach { participant ->
                seedCollectionDecision(connection, study, participant,
                    RandomDeviceIdUtils.deriveRandomDeviceId(study, participant, sourceDevice), UUID.randomUUID(),
                    IosCollectionAcknowledgment(build = IosBuild.app_store, setOf(IosCollectionSource.SCREEN_TIME), OffsetDateTime.now(),
                        settingsVersion = 1))
            }
        }
        val configs = ChronicleContractTestSchema.storageConfigurations(postgres, maximumPoolSize = 4)
        TestSecurityUtils.setupSecurityContext()
        try {
            DataSourceManager(configs, HealthCheckRegistry(), MetricRegistry()).use { sources ->
                val storage = StorageResolver(sources, ChronicleStorageConfiguration())
                val (auditService, audit) = recordingAuditService()
                val studyController = controller(storage, auditService)
                AnnotationConfigApplicationContext().use { context ->
                    context.beanFactory.registerSingleton("studyController", studyController)
                    context.register(StudyV4Controller::class.java)
                    context.refresh()
                    val v4 = context.getBean(StudyV4Controller::class.java)
                    val mvc = MockMvcBuilders.standaloneSetup(v4)
                        .setControllerAdvice(ChronicleServerExceptionHandler(mock(), ErrorSanitizationConfig()))
                        .setMessageConverters(MappingJackson2HttpMessageConverter(mapper)).build()
                    test(Route(study, storage, studyController, mvc, audit))
                }
            }
        } finally { TestSecurityUtils.clearSecurityContext() }
    }

    private fun controller(storage: StorageResolver, auditService: AuditService): StudyController {
        val authorization = Mockito.mock(AuthorizationManager::class.java)
        Mockito.`when`(authorization.checkIfHasPermissions(any(), any(), any())).thenReturn(true)
        val enrollment = Mockito.mock(EnrollmentManager::class.java)
        Mockito.`when`(enrollment.getDeviceParticipationStatus(any(), any())).thenReturn(ParticipationStatus.ENROLLED)
        Mockito.`when`(enrollment.isKnownDatasource(any(), any(), any())).thenReturn(true)
        val hazelcast = mock<HazelcastInstance>()
        Mockito.`when`(hazelcast.getMap<UUID, Study>(HazelcastMap.STUDIES.name)).thenReturn(mock())
        return StudyController(
            hazelcastInstance = hazelcast,
            storageResolver = storage,
            enrollmentService = mock(),
            studyService = studyService(storage),
            screenTimeUsageUploadService = ScreenTimeUsageUploadService(storage),
            androidSensorDataUploadService = mock(),
            batteryTelemetryUploadService = mock(),
            interactionEventsUploadService = mock(),
            appAudioActivityUploadService = mock(),
            appAudioContentUploadService = mock(),
            notificationActivityUploadService = mock(),
            sleepEventsUploadService = mock(),
            activityRecognitionEventsUploadService = mock(),
            healthMetricsUploadService = mock(),
            connectivityStateEventsUploadService = mock(),
            appNetworkUsageUploadService = mock(),
            deviceSettingsUploadService = mock(),
            uploadDiagnosticsUploadService = mock(), iosSourceUploadServices = mock(),
            appDataUploadService = mock(),
            downloadService = mock(),
            enrollmentManager = enrollment,
            authorizationManager = authorization,
            auditingManager = mock(),
            auditService = auditService,
            studySettingsAuditService = mock(),
            participantCollectionAcknowledgmentService = ParticipantCollectionAcknowledgmentService(storage),
            studySettingsNotificationService = mock(),
            apiKeyService = mock(),
            dataDeletionOrchestrator = mock(),
            studyLifecycleService = mock(),
            webhookService = Mockito.spy(WebhookService(storage, mock())),
            enrollmentManifestService = mock(),
        )
    }

    private companion object {
        const val PARTICIPANT = "screen-time-subject"
        const val CONTROL = "screen-time-control"
        val HOUR: OffsetDateTime = OffsetDateTime.parse("2026-06-24T10:00:00-04:00")
    }
}
