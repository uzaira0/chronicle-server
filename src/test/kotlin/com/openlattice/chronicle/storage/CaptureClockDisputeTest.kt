package com.openlattice.chronicle.storage

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import com.geekbeast.configuration.postgres.PostgresFlavor
import com.openlattice.chronicle.auditing.AuditingManager
import com.openlattice.chronicle.auditing.PostgresAuditingManager
import com.openlattice.chronicle.controllers.TestSecurityUtils
import com.openlattice.chronicle.data.CaptureWindow
import com.openlattice.chronicle.data.MobileParticipationStatus
import com.openlattice.chronicle.data.ParticipationStatus
import com.openlattice.chronicle.filters.ApiKeyAuthenticationToken
import com.openlattice.chronicle.services.studies.CollectionHaltedException
import com.openlattice.chronicle.services.studies.CollectionUploadRequest
import com.openlattice.chronicle.services.studies.ParticipantCollectionAcknowledgmentService
import com.openlattice.chronicle.services.studies.ParticipantProcessingService
import com.openlattice.chronicle.study.StudyLifecycleStatus
import com.zaxxer.hikari.HikariDataSource
import java.time.OffsetDateTime
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito
import org.testcontainers.containers.Container
import org.testcontainers.utility.MountableFile

class CaptureClockDisputeTest : MobileCaptureClockTestFixture() {
    /** A boundary write that waited on a lock runs in an old transaction; that is not a clock disagreement. */
    @Test fun aLongLockWaitIsNotAClockDisagreementWhileAClockStepStillIs() {
        postgres.createConnection("").use { connection ->
            connection.autoCommit = false
            try {
                connection.createStatement().use { it.execute("SET LOCAL statement_timeout = 0"); it.execute("SELECT pg_sleep(31)") }
                assertFalse(captureClockDisputed(connection))
                withProjectedProcessTime(OffsetDateTime.now().plusMinutes(1)) {
                    assertTrue(captureClockDisputed(connection))
                }
            } finally { connection.rollback() }
        }
    }

    @Test fun aManualPauseDuringDisagreementStaysHeldAfterClockCorrection() {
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
                withProjectedProcessTime(databaseTime.minusHours(6)) {
                    assertTrue(participants.updateParticipationStatus(
                        study, participant, ParticipationStatus.PAUSED, revision(hds, study)))
                    assertAcquisitionPaused(hds, study, participant)
                }
                assertEquals(503, mobileStatusReader(storage, study, participant)().status)
                assertUploadRetriesWhileClocksDisagree(storage, study, participant)
                assertTrue(participants.updateParticipationStatus(
                    study, participant, ParticipationStatus.ENROLLED, revision(hds, study)))
                assertEquals(503, mobileStatusReader(storage, study, participant)().status)
                assertEquals(ParticipationStatus.ENROLLED,
                    readMobileStatus(mobileStatusReader(storage, unaffectedStudy, participant)()).participationStatus)
                assertEquals(ParticipationStatus.ERASED,
                    readMobileStatus(mobileStatusReader(storage, study, participant, ApiKeyAuthenticationToken.erased())())
                        .participationStatus)
            }
        } finally { TestSecurityUtils.clearSecurityContext() }
    }

    @Test fun anUnblockDuringDisagreementStaysHeldAfterClockCorrection() {
        val study = UUID.randomUUID()
        val participant = "disputed-unblock"
        seed(study, participant)
        TestSecurityUtils.setupSecurityContext()
        try {
            pool("durable-unblock").use { hds ->
                val storage = resolver(hds)
                val processing = ParticipantProcessingService(storage, Mockito.mock(AuditingManager::class.java))
                processing.block(study, participant, "Review captures", revision(hds, study))
                val databaseTime = hds.connection.use(::serverNow)
                withProjectedProcessTime(databaseTime.plusHours(6)) {
                    processing.unblock(study, participant, revision(hds, study))
                }
                assertEquals(503, mobileStatusReader(storage, study, participant)().status)
                assertUploadRetriesWhileClocksDisagree(storage, study, participant)
            }
        } finally { TestSecurityUtils.clearSecurityContext() }
    }

    @Test fun aManualArchiveDuringDisagreementStaysHeldAfterClockCorrection() {
        val study = UUID.randomUUID()
        val participant = "manual-archive-disputed"
        seed(study, participant)
        TestSecurityUtils.setupSecurityContext()
        try {
            pool("durable-archive").use { hds ->
                val storage = resolver(hds)
                val databaseTime = hds.connection.use(::serverNow)
                val lifecycleService = lifecycleService(storage)
                withProjectedProcessTime(databaseTime.minusHours(6)) {
                    lifecycleService.archiveStudy(study, "researcher", 0)
                    assertEquals(StudyLifecycleStatus.ARCHIVED.name, lifecycle(hds, study))
                }
                assertEquals(503, mobileStatusReader(storage, study, participant)().status)
                assertUploadRetriesWhileClocksDisagree(storage, study, participant)
                lifecycleService.unarchiveStudy(study, "researcher", 1)
                assertEquals(503, mobileStatusReader(storage, study, participant)().status)
            }
        } finally { TestSecurityUtils.clearSecurityContext() }
    }

    @Test fun anExplicitHardStopIsImmediateButReenrollmentCannotPublishItsDisputedTime() {
        val study = UUID.randomUUID()
        val participant = "disputed-hard-stop"
        seed(study, participant)
        TestSecurityUtils.setupSecurityContext()
        try {
            pool("durable-hard-stop").use { hds ->
                val storage = resolver(hds)
                val participants = studyService(storage)
                val databaseTime = hds.connection.use(::serverNow)
                val status = mobileStatusReader(storage, study, participant)
                withProjectedProcessTime(databaseTime.minusHours(6)) {
                    assertTrue(participants.updateParticipationStatus(
                        study, participant, ParticipationStatus.NOT_ENROLLED, revision(hds, study)))
                    assertCurrentHardStopWithoutTimes(readMobileStatus(status()))
                }
                assertCurrentHardStopWithoutTimes(readMobileStatus(status()))
                assertThrows(CollectionHaltedException::class.java) {
                    ParticipantCollectionAcknowledgmentService(storage).withCollectionUploadRecheck(
                        CollectionUploadRequest(study, participant, UUID.randomUUID(), null, null), emptySet(),
                        allowPartial = false, allowQueuedCaptures = true) { error("A hard stop admitted collection") }
                }
                assertTrue(participants.updateParticipationStatus(
                    study, participant, ParticipationStatus.ENROLLED, revision(hds, study)))
                assertEquals(503, status().status)
                assertUploadRetriesWhileClocksDisagree(storage, study, participant)
            }
        } finally { TestSecurityUtils.clearSecurityContext() }
    }

    private fun assertCurrentHardStopWithoutTimes(status: MobileParticipationStatus) {
        assertEquals(ParticipationStatus.NOT_ENROLLED, status.participationStatus)
        assertEquals(emptyList<CaptureWindow>(), status.captureWindows)
        assertEquals(null, status.hardStop)
    }

    @Test fun anOperatorCanRestoreExactPauseTimesWithoutChangingEnrollment() {
        val study = UUID.randomUUID()
        val participant = "operator-reviewed-pause"
        seed(study, participant)
        TestSecurityUtils.setupSecurityContext()
        try {
            pool("operator-recovery").use { hds ->
                val storage = resolver(hds)
                val participantService = studyService(storage, postgresAudit(hds))
                val databaseTime = hds.connection.use(::serverNow)
                withProjectedProcessTime(databaseTime.minusHours(6)) {
                    assertTrue(participantService.updateParticipationStatus(
                        study, participant, ParticipationStatus.PAUSED, revision(hds, study)))
                }
                val status = mobileStatusReader(storage, study, participant)
                val original = previewClockRecovery(study, participant)
                assertEquals("PAUSED", original["status"].asText())
                assertEquals(503, status().status)
                val verified = databaseTime.minusHours(6).withNano(0)
                val corrected = """{"cutoff":"$verified","closed_windows":"{}","hard_stop":null,"blocked_at":null}"""
                verifyRejectedClockCorrections(hds, study, participant, original, corrected)
                assertEquals(original, previewClockRecovery(study, participant))
                assertEquals(503, status().status)
                val recovered = correctClock(hds, study, participant, original, corrected)
                assertEquals(recovered.stderr, 0, recovered.exitCode)
                val after = readMobileStatus(status())
                assertEquals(ParticipationStatus.PAUSED, after.participationStatus)
                assertEquals(listOf(CaptureWindow(verified)), after.captureWindows)
                assertEquals(2L, revision(hds, study))
                assertEquals(1, recoveryAuditCount(hds, study))
                val replay = correctClock(hds, study, participant, original, corrected)
                assertTrue(replay.stderr, replay.exitCode != 0)
                assertEquals(1, recoveryAuditCount(hds, study))
                assertTrue(participantService.updateParticipationStatus(
                    study, participant, ParticipationStatus.ENROLLED, revision(hds, study)))
                assertEquals(verified, readMobileStatus(status()).captureWindows.single().start)
            }
        } finally { TestSecurityUtils.clearSecurityContext() }
    }

    @Test fun anOperatorCanReplaceAClosedArchiveWindowAfterUnarchive() {
        val study = UUID.randomUUID()
        val participant = "operator-reviewed-archive"
        seed(study, participant)
        TestSecurityUtils.setupSecurityContext()
        try {
            pool("operator-study-recovery").use { hds ->
                val storage = resolver(hds)
                val service = lifecycleService(storage, postgresAudit(hds))
                val databaseTime = hds.connection.use(::serverNow)
                withProjectedProcessTime(databaseTime.minusHours(6)) {
                    service.archiveStudy(study, "researcher", 0)
                }
                service.unarchiveStudy(study, "researcher", 1)
                val original = previewClockRecovery(study)
                val start = databaseTime.minusHours(6).withNano(0)
                val end = databaseTime.withNano(0)
                val corrected = """{"cutoff":null,"closed_windows":"{[$start,$end)}"}"""
                val recovered = correctClock(hds, study, null, original, corrected)
                assertEquals(recovered.stderr, 0, recovered.exitCode)
                val after = readMobileStatus(mobileStatusReader(storage, study, participant)())
                assertEquals(ParticipationStatus.ENROLLED, after.participationStatus)
                assertEquals(listOf(CaptureWindow(start, end)), after.captureWindows)
                assertEquals(1, recoveryAuditCount(hds, study))
            }
        } finally { TestSecurityUtils.clearSecurityContext() }
    }

    private fun verifyRejectedClockCorrections(
        hds: HikariDataSource, study: UUID, participant: String, original: JsonNode, corrected: String,
    ) {
        val noScope = correctClock(hds, study, "other-participant", original, corrected)
        assertTrue(noScope.stderr, noScope.exitCode != 0)
        val staleClock = correctClock(hds, study, participant, original, corrected, hds.connection.use(::serverNow).minusMinutes(2))
        assertTrue(staleClock.stderr, staleClock.stderr.contains("fresh UTC clock reading"))
        val outdated = original.deepCopy<ObjectNode>()
        outdated.put("revision", original["revision"].asInt() + 1)
        val staleState = correctClock(hds, study, participant, outdated, corrected)
        assertTrue(staleState.stderr, staleState.stderr.contains("revision, current boundaries or audit event changed"))
        // Force the final append to fail after the row rewrite. Nothing should commit, including trigger state.
        // DDL takes no bind parameters: the study arrives as a session setting, so the executed SQL stays constant.
        hds.connection.use { connection ->
            connection.prepareStatement("SELECT set_config('chronicle.test_failing_study', ?, false)").use {
                it.setString(1, study.toString()); it.execute()
            }
            connection.createStatement().use {
                it.execute("""DO $$ BEGIN EXECUTE format('ALTER TABLE audit ADD CONSTRAINT synthetic_clock_recovery_failure CHECK (
                    study_id <> %L OR audit_event_type <> ''CAPTURE_CLOCK_DISPUTE_RESOLVED'')',
                    current_setting('chronicle.test_failing_study')); END $$""")
            }
        }
        try {
            val rejected = correctClock(hds, study, participant, original, corrected)
            assertTrue(rejected.stderr, rejected.stderr.contains("synthetic_clock_recovery_failure"))
            assertEquals(0, recoveryAuditCount(hds, study))
        } finally {
            hds.connection.use { connection ->
                connection.createStatement().use { it.execute("ALTER TABLE audit DROP CONSTRAINT synthetic_clock_recovery_failure") }
            }
        }
    }

    private fun postgresAudit(hds: HikariDataSource): PostgresAuditingManager {
        val storage = Mockito.mock(StorageResolver::class.java)
        Mockito.`when`(storage.getPlatformStorage()).thenReturn(hds)
        Mockito.`when`(storage.getAuditStorage()).thenReturn(ResolvedStorage(PostgresFlavor.VANILLA, hds))
        return PostgresAuditingManager(storage)
    }

    private fun recoveryAuditCount(hds: HikariDataSource, study: UUID): Int = hds.connection.use { connection ->
        connection.prepareStatement("SELECT count(*) FROM audit WHERE study_id = ? AND audit_event_type = ?").use {
            it.setString(1, study.toString())
            it.setString(2, "CAPTURE_CLOCK_DISPUTE_RESOLVED")
            it.executeQuery().use { rows -> assertTrue(rows.next()); rows.getInt(1) }
        }
    }

    private fun previewClockRecovery(study: UUID, participant: String? = null): JsonNode {
        val preview = runClockRecovery(study, participant)
        assertEquals(preview.stderr, 0, preview.exitCode)
        return statusMapper.readTree(preview.stderr.lineSequence().single { "Recorded state " in it }
            .substringAfter("Recorded state "))
    }

    private fun correctClock(
        hds: HikariDataSource, study: UUID, participant: String?, original: JsonNode, corrected: String,
        clock: OffsetDateTime = hds.connection.use(::serverNow),
    ): Container.ExecResult = runClockRecovery(study, participant,
        "apply=true", "event_id=${original["event_id"].asText()}", "expected_state=$original",
        "corrected_times=$corrected", "evidence_ref=synthetic/independent-actions", "reference_time=$clock")

    private fun runClockRecovery(study: UUID, participant: String?, vararg options: String): Container.ExecResult {
        val inContainer = "/var/lib/postgresql/capture-clock-review.sql"
        postgres.copyFileToContainer(MountableFile.forClasspathResource("operators/capture-clock-review.sql"), inContainer)
        val variables = (listOf("study_id=$study", "participant_id=${participant.orEmpty()}") + options)
            .flatMap { listOf("-v", it) }
        return postgres.execInContainer("psql", "-X", "-U", postgres.username, "-d", postgres.databaseName,
            "-f", inContainer, *variables.toTypedArray())
    }
}
