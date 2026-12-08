package com.openlattice.chronicle.storage

import com.openlattice.chronicle.controllers.TestSecurityUtils
import com.openlattice.chronicle.data.ParticipationStatus
import com.openlattice.chronicle.filters.ApiKeyAuthenticationToken
import com.openlattice.chronicle.services.studies.CollectionHaltedException
import com.openlattice.chronicle.services.studies.CollectionUploadRequest
import com.openlattice.chronicle.services.studies.ParticipantCollectionAcknowledgmentService
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class CaptureBoundaryTest : MobileCaptureClockTestFixture() {
    @Test fun aManualPauseUsesTheDatabaseBoundaryAndAdmitsTheNextUpload() {
        val study = UUID.randomUUID()
        val unaffectedStudy = UUID.randomUUID()
        val participant = "manual-pause-disputed"
        seed(study, participant)
        seed(unaffectedStudy, participant)
        TestSecurityUtils.setupSecurityContext()
        try {
            pool("durable-pause").use { hds ->
                val storage = resolver(hds)
                val participants = studyService(storage)
                val databaseTime = hds.connection.use(::serverNow)
                withProjectedProcessTime(databaseTime.minusMinutes(10)) {
                    assertTrue(participants.updateParticipationStatus(
                        study, participant, ParticipationStatus.PAUSED, revision(hds, study)))
                    assertAcquisitionPaused(hds, study, participant)
                }
                val paused = readMobileStatus(mobileStatusReader(storage, study, participant)())
                assertEquals(ParticipationStatus.PAUSED, paused.participationStatus)
                assertTrue(paused.captureWindows.single().start >= databaseTime)
                assertTrue(ParticipantCollectionAcknowledgmentService(storage).withCollectionUploadRecheck(
                    CollectionUploadRequest(study, participant, UUID.randomUUID(), null, null), emptySet(),
                    allowPartial = false, allowQueuedCaptures = true) { true })
                assertTrue(participants.updateParticipationStatus(
                    study, participant, ParticipationStatus.ENROLLED, revision(hds, study)))
                val resumed = readMobileStatus(mobileStatusReader(storage, study, participant)())
                assertEquals(ParticipationStatus.ENROLLED, resumed.participationStatus)
                assertEquals(paused.captureWindows.single().start, resumed.captureWindows.single().start)
                assertTrue(resumed.captureWindows.single().end != null)
                assertEquals(ParticipationStatus.ENROLLED,
                    readMobileStatus(mobileStatusReader(storage, unaffectedStudy, participant)()).participationStatus)
                assertEquals(ParticipationStatus.ERASED,
                    readMobileStatus(mobileStatusReader(storage, study, participant, ApiKeyAuthenticationToken.erased())())
                        .participationStatus)
            }
        } finally { TestSecurityUtils.clearSecurityContext() }
    }

    @Test fun aManualArchiveImmediatelyPublishesItsDatabaseBoundary() {
        val study = UUID.randomUUID()
        val participant = "manual-archive"
        seed(study, participant)
        TestSecurityUtils.setupSecurityContext()
        try {
            pool("manual-archive").use { hds ->
                val storage = resolver(hds)
                val databaseTime = hds.connection.use(::serverNow)
                val lifecycleService = lifecycleService(storage)
                val status = mobileStatusReader(storage, study, participant)
                withProjectedProcessTime(databaseTime.minusMinutes(10)) {
                    lifecycleService.archiveStudy(study, "researcher", 0)
                    assertEquals("ARCHIVED", lifecycle(hds, study))
                    val archived = readMobileStatus(status())
                    assertEquals(ParticipationStatus.PAUSED, archived.participationStatus)
                    assertTrue(archived.captureWindows.single().start >= databaseTime)
                    lifecycleService.unarchiveStudy(study, "researcher", 1)
                    val reopened = readMobileStatus(status())
                    assertEquals(ParticipationStatus.ENROLLED, reopened.participationStatus)
                    assertEquals(archived.captureWindows.single().start, reopened.captureWindows.single().start)
                    assertTrue(reopened.captureWindows.single().end != null)
                }
            }
        } finally { TestSecurityUtils.clearSecurityContext() }
    }

    @Test fun anExplicitHardStopIsImmediateAndRemainsVisibleAfterReenrollment() {
        val study = UUID.randomUUID()
        val participant = "hard-stop"
        seed(study, participant)
        TestSecurityUtils.setupSecurityContext()
        try {
            pool("durable-hard-stop").use { hds ->
                val storage = resolver(hds)
                val participants = studyService(storage)
                val databaseTime = hds.connection.use(::serverNow)
                val status = mobileStatusReader(storage, study, participant)
                withProjectedProcessTime(databaseTime.minusMinutes(10)) {
                    assertTrue(participants.updateParticipationStatus(
                        study, participant, ParticipationStatus.NOT_ENROLLED, revision(hds, study)))
                    assertEquals(ParticipationStatus.NOT_ENROLLED, readMobileStatus(status()).participationStatus)
                }
                val stopped = readMobileStatus(status())
                val hardStop = checkNotNull(stopped.hardStop)
                assertTrue(hardStop.at >= databaseTime)
                assertThrows(CollectionHaltedException::class.java) {
                    ParticipantCollectionAcknowledgmentService(storage).withCollectionUploadRecheck(
                        CollectionUploadRequest(study, participant, UUID.randomUUID(), null, null), emptySet(),
                        allowPartial = false, allowQueuedCaptures = true) { error("A hard stop admitted collection") }
                }
                assertTrue(participants.updateParticipationStatus(
                    study, participant, ParticipationStatus.ENROLLED, revision(hds, study)))
                val reenrolled = readMobileStatus(status())
                assertEquals(ParticipationStatus.ENROLLED, reenrolled.participationStatus)
                assertEquals(hardStop, reenrolled.hardStop)
                assertTrue(reenrolled.captureWindows.single().end != null)
            }
        } finally { TestSecurityUtils.clearSecurityContext() }
    }
}
