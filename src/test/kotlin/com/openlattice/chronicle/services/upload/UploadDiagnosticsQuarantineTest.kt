package com.openlattice.chronicle.services.upload

import com.geekbeast.controllers.exceptions.ForbiddenException
import com.hazelcast.core.HazelcastInstance
import com.openlattice.chronicle.audit.AuditService
import com.openlattice.chronicle.audit.RecordingAuditingManager
import com.openlattice.chronicle.audit.accessedPHI
import com.openlattice.chronicle.audit.success
import com.openlattice.chronicle.auditing.AuditEventType
import com.openlattice.chronicle.authorization.AuthorizationManager
import com.openlattice.chronicle.authorization.Permission
import com.openlattice.chronicle.collection.AndroidCaptureHoldReason
import com.openlattice.chronicle.controllers.StudyController
import com.openlattice.chronicle.controllers.TestSecurityUtils
import com.openlattice.chronicle.hazelcast.HazelcastMap
import com.openlattice.chronicle.services.delete.ServerSweepTestFixture
import com.openlattice.chronicle.storage.StorageResolver
import com.openlattice.chronicle.storage.rls.RLSFixtureContext
import com.openlattice.chronicle.study.AndroidQuarantineSummary
import com.openlattice.chronicle.study.AndroidQuarantinedRows
import com.openlattice.chronicle.study.Study
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import java.time.OffsetDateTime
import java.util.EnumSet
import java.util.UUID

/**
 * The dashboard alert lists every device that set rows aside: the `quarantined` issue codes of the study's retained
 * upload diagnostics, summed per device and reason over every day, the most recent first.
 */
class UploadDiagnosticsQuarantineTest : ServerSweepTestFixture() {
    @get:Rule val fixtureContext = RLSFixtureContext()

    private val noon = OffsetDateTime.parse("2026-12-01T12:00:00Z")

    private class Diagnostic(
        val device: UUID,
        val issueCode: String,
        val count: Int,
        val last: OffsetDateTime,
        val holdReason: AndroidCaptureHoldReason? = null,
    )

    private fun store(study: UUID, participant: String, diagnostics: List<Diagnostic>) =
        postgres.createConnection("").use { connection ->
            connection.prepareStatement(
                """
                INSERT INTO upload_diagnostics (study_id, participant_id, random_device_id, event_id, diagnostic_day, module_family,
                    issue_code, occurrence_count, first_occurred_at, last_occurred_at, capture_hold_reason)
                VALUES (?, ?, ?, ?, ?, 'SENSOR', ?, ?, ?, ?, ?)
                """.trimIndent(),
            ).use { statement ->
                for (diagnostic in diagnostics) {
                    listOf(study, participant, diagnostic.device, UUID.randomUUID().toString(), diagnostic.last.toLocalDate(),
                        diagnostic.issueCode, diagnostic.count, diagnostic.last.minusHours(1), diagnostic.last,
                        diagnostic.holdReason?.name).forEachIndexed { index, value -> statement.setObject(index + 1, value) }
                    statement.addBatch()
                }
                statement.executeBatch()
            }
        }

    @Test fun setAsideRowsAreSummedPerDeviceAndReasonAndOtherCodesAndStudiesAreLeftOut() =
        withPlatformStorage("quarantine-summary") { study, participant, storage, _ ->
            val flat = UUID.randomUUID()
            val rebooted = UUID.randomUUID()
            store(study, participant, listOf(
                Diagnostic(flat, "SAMPLE_QUARANTINED", 3, noon.minusDays(1)),
                Diagnostic(flat, "SAMPLE_QUARANTINED", 2, noon),
                Diagnostic(flat, "SAMPLE_QUARANTINED", 1, noon.minusDays(2), AndroidCaptureHoldReason.CAPTURE_CLOCK_DISPUTED),
                Diagnostic(rebooted, "DIRECT_BOOT_CORRUPT_RECORD", 4, noon.minusHours(3)),
                Diagnostic(rebooted, "TIMEOUT", 9, noon.plusHours(1)),
                Diagnostic(rebooted, "HTTP_CLIENT_ERROR", 9, noon.plusHours(1)),
            ))
            val otherStudy = UUID.randomUUID()
            seed(otherStudy, participant)
            store(otherStudy, participant, listOf(Diagnostic(UUID.randomUUID(), "SAMPLE_QUARANTINED", 7, noon.plusDays(1))))

            assertEquals(AndroidQuarantineSummary(listOf(
                AndroidQuarantinedRows(participant, flat, "SAMPLE_QUARANTINED", null, 5, noon),
                AndroidQuarantinedRows(participant, rebooted, "DIRECT_BOOT_CORRUPT_RECORD", null, 4, noon.minusHours(3)),
                AndroidQuarantinedRows(participant, flat, "SAMPLE_QUARANTINED", AndroidCaptureHoldReason.CAPTURE_CLOCK_DISPUTED, 1,
                    noon.minusDays(2)),
            ), deviceCount = 2), UploadDiagnosticsQueryService(storage).quarantinedRows(study).normalized())
        }

    @Test fun theListStopsAtItsLimitAndTheDeviceCountDoesNot() = withPlatformStorage("quarantine-limit") { study, participant, storage, _ ->
        val devices = AndroidQuarantineSummary.MAX_ENTRIES + 1
        store(study, participant, (0 until devices).map { Diagnostic(UUID.randomUUID(), "SAMPLE_QUARANTINED", 1, noon.minusMinutes(it.toLong())) })

        val summary = UploadDiagnosticsQueryService(storage).quarantinedRows(study)

        assertEquals(AndroidQuarantineSummary.MAX_ENTRIES, summary.entries.size)
        assertEquals(devices, summary.deviceCount)
        assertEquals(noon.toInstant(), summary.entries.first().lastOccurredAt.toInstant())
    }

    @Test fun aStudyWithoutSetAsideRowsHasNoAlert() = withPlatformStorage("quarantine-none") { study, _, storage, _ ->
        assertEquals(AndroidQuarantineSummary(emptyList(), 0), UploadDiagnosticsQueryService(storage).quarantinedRows(study))
    }

    @After fun signOut() = TestSecurityUtils.clearSecurityContext()

    /** Only the alert's own collaborators are real: storage, the permission check and the audit log. */
    private fun controller(storage: StorageResolver, authorization: AuthorizationManager, audit: RecordingAuditingManager): StudyController {
        val hazelcast = mock<HazelcastInstance>()
        whenever(hazelcast.getMap<UUID, Study>(HazelcastMap.STUDIES.name)).thenReturn(mock())
        return StudyController(
            hazelcastInstance = hazelcast, storageResolver = storage, enrollmentService = mock(), studyService = mock(),
            screenTimeUsageUploadService = mock(), androidSensorDataUploadService = mock(), batteryTelemetryUploadService = mock(),
            interactionEventsUploadService = mock(), appAudioActivityUploadService = mock(), appAudioContentUploadService = mock(),
            notificationActivityUploadService = mock(), sleepEventsUploadService = mock(), activityRecognitionEventsUploadService = mock(),
            healthMetricsUploadService = mock(), connectivityStateEventsUploadService = mock(), appNetworkUsageUploadService = mock(),
            deviceSettingsUploadService = mock(), uploadDiagnosticsUploadService = mock(), iosSourceUploadServices = mock(),
            appDataUploadService = mock(),
            downloadService = mock(), enrollmentManager = mock(), authorizationManager = authorization, auditingManager = audit,
            auditService = AuditService(audit), studySettingsAuditService = mock(), participantCollectionAcknowledgmentService = mock(),
            studySettingsNotificationService = mock(), apiKeyService = mock(), dataDeletionOrchestrator = mock(),
            studyLifecycleService = mock(), webhookService = mock(), enrollmentManifestService = mock(),
        )
    }

    /** The alert needs study read access; a reader's view is audited as a PHI read with its entry count. */
    @Test fun theAlertIsReadWithStudyReadAccessAndAudited() = withPlatformStorage("quarantine-route") { study, participant, storage, _ ->
        store(study, participant, listOf(Diagnostic(UUID.randomUUID(), "SAMPLE_QUARANTINED", 2, noon)))
        TestSecurityUtils.setupSecurityContext(admin = false)
        val authorization = mock<AuthorizationManager>()
        val audit = RecordingAuditingManager()
        val controller = controller(storage, authorization, audit)

        assertThrows(ForbiddenException::class.java) { controller.getAndroidQuarantinedRows(study) }
        assertTrue(audit.events.none { it.eventType == AuditEventType.PARTICIPANT_DATA_ACCESS && it.success })

        whenever(authorization.checkIfHasPermissions(any(), any(), eq(EnumSet.of(Permission.READ)))).thenReturn(true)
        assertEquals(1, controller.getAndroidQuarantinedRows(study).deviceCount)
        val access = audit.events.single { it.eventType == AuditEventType.PARTICIPANT_DATA_ACCESS }
        assertTrue(access.success && access.accessedPHI)
        assertEquals(study, access.study)
        assertEquals(1, access.data["rowCount"])
    }

    /** PostgreSQL returns the session's zone; the alert compares instants. */
    private fun AndroidQuarantineSummary.normalized() =
        copy(entries = entries.map { it.copy(lastOccurredAt = it.lastOccurredAt.withOffsetSameInstant(noon.offset)) })
}
