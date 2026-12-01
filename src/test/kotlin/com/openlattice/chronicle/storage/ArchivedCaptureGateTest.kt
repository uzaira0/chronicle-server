package com.openlattice.chronicle.storage

import com.hazelcast.core.HazelcastInstance
import com.openlattice.chronicle.apikey.ApiKeyScope
import com.openlattice.chronicle.auditing.AuditingManager
import com.openlattice.chronicle.authorization.AuthorizationManager
import com.openlattice.chronicle.collection.AndroidUploadDiagnosticEvent
import com.openlattice.chronicle.configuration.JacksonSecurityConfig
import com.openlattice.chronicle.contract.seedEnrolledParticipant
import com.openlattice.chronicle.controllers.MobileReminderController
import com.openlattice.chronicle.controllers.TestSecurityUtils
import com.openlattice.chronicle.data.CaptureWindow
import com.openlattice.chronicle.data.MobileParticipationStatus
import com.openlattice.chronicle.data.ParticipationStatus
import com.openlattice.chronicle.exceptions.CollectionUnavailableException
import com.openlattice.chronicle.filters.ApiKeyAuthenticationToken
import com.openlattice.chronicle.ids.HazelcastIdGenerationService
import com.openlattice.chronicle.observability.ChronicleMetrics
import com.openlattice.chronicle.services.delete.DataDeletionOrchestrator
import com.openlattice.chronicle.services.delete.ServerSweepTestFixture
import com.openlattice.chronicle.services.studies.CollectionHaltedException
import com.openlattice.chronicle.services.studies.CollectionUploadRequest
import com.openlattice.chronicle.services.studies.ParticipantCollectionAcknowledgmentService
import com.openlattice.chronicle.services.studies.ParticipantProcessingService
import com.openlattice.chronicle.services.studies.StudyLifecycleService
import com.openlattice.chronicle.services.studies.StudyLimitsManager
import com.openlattice.chronicle.services.studies.StudyLimitsService
import com.openlattice.chronicle.services.studies.studyHasExpired
import com.openlattice.chronicle.services.surveys.SurveysManager
import com.openlattice.chronicle.services.upload.UploadDiagnosticsUploadService
import com.openlattice.chronicle.services.webhooks.WebhookService
import com.openlattice.chronicle.study.StudyLifecycleStatus
import com.openlattice.chronicle.study.StudyLimits
import com.zaxxer.hikari.HikariDataSource
import com.openlattice.chronicle.services.enrollment.EnrollmentService
import com.openlattice.chronicle.services.candidates.CandidateManager
import java.lang.management.ManagementFactory
import java.lang.management.RuntimeMXBean
import java.sql.Connection
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter
import org.springframework.security.core.authority.SimpleGrantedAuthority
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.server.ResponseStatusException
import org.springframework.mock.web.MockHttpServletResponse

/**
 * The server admits uploads by server facts only; which rows were captured inside a closed window is the phone's
 * decision, on its clock. The server never compares phone capture times with its own cutoffs.
 */
class ArchivedCaptureGateTest : MobileCaptureClockTestFixture() {
    @Test fun lifecycleAndParticipationMatrixAdmitsEveryQueuedCaptureWhileStopped() {
        postgres.createConnection("").use { connection ->
            connection.autoCommit = false
            try {
                verifyLifecycleMatrix(connection)
            } finally { connection.rollback() }
        }
    }

    /**
     * Generated stop histories: closed windows and a pause never make the server refuse an upload. The gate takes no
     * capture time at all, so a skewed phone stamp cannot be judged against a server instant.
     */
    @Test fun noPhoneStampIsJudgedAgainstAServerInstant() {
        val random = java.util.Random(20261028)
        postgres.createConnection("").use { connection ->
            connection.autoCommit = false
            try {
                repeat(40) { run ->
                    val study = seed(connection, ParticipationStatus.ENROLLED)
                    val now = serverNow(connection)
                    var cursor = now.minusDays(3)
                    repeat(random.nextInt(4)) {
                        val start = cursor.plusMinutes(1 + random.nextInt(600).toLong())
                        val end = start.plusMinutes(1 + random.nextInt(600).toLong())
                        addClosedWindow(connection, study, start, end)
                        cursor = end
                    }
                    if (random.nextBoolean()) {
                        transitionParticipation(connection, study, ParticipationStatus.PAUSED)
                        setCutoff(connection, study, cursor.plusMinutes(5))
                    }
                    ParticipantCollectionGate(connection).requireCollectionAvailable(study, "capture")
                    assertTrue("run $run", ParticipantCollectionGate(connection).isActive(study, "capture", allowQueuedCaptures = true))
                }
            } finally { connection.rollback() }
        }
    }

    @Test fun captureWindowsPublishEveryStopOnTheServerClock() {
        postgres.createConnection("").use { connection ->
            connection.autoCommit = false
            try {
                val study = seed(connection, ParticipationStatus.ENROLLED)
                val now = serverNow(connection)
                val gate = ParticipantCollectionGate(connection)
                assertEquals(emptyList<CaptureWindow>(), gate.captureWindows(study, "capture"))

                transitionParticipation(connection, study, ParticipationStatus.PAUSED)
                setCutoff(connection, study, now.minusHours(3))
                assertEquals("a pause is open while it lasts", listOf(CaptureWindow(utc(now.minusHours(3)))),
                    gate.captureWindows(study, "capture"))

                transitionParticipation(connection, study, ParticipationStatus.ENROLLED)
                val paused = CaptureWindow(utc(now.minusHours(3)), utc(now))
                assertEquals("a resume closes it at the server's instant", listOf(paused), gate.captureWindows(study, "capture"))

                val archived = seed(connection, ParticipationStatus.ENROLLED)
                connection.prepareStatement("UPDATE studies SET lifecycle_status = 'ARCHIVED' WHERE study_id = ?").use {
                    it.setObject(1, archived); it.executeUpdate()
                }
                connection.prepareStatement("UPDATE studies SET collection_closed_at = ? WHERE study_id = ?").use {
                    it.setObject(1, now.minusHours(1)); it.setObject(2, archived); it.executeUpdate()
                }
                connection.prepareStatement("INSERT INTO study_limits (study_id, data_retention, study_ends) VALUES (?, '{}'::jsonb, ?)").use {
                    it.setObject(1, archived)
                    it.setObject(2, now.minusDays(2))
                    it.executeUpdate()
                }
                assertEquals("an archive is open while it lasts", listOf(CaptureWindow(utc(now.minusHours(1)))),
                    gate.captureWindows(archived, "capture"))
                // Reopening an ended study also clears or extends its configured deadline.
                connection.prepareStatement("UPDATE study_limits SET study_ends = NULL WHERE study_id = ?").use {
                    it.setObject(1, archived); it.executeUpdate()
                }
                connection.prepareStatement("UPDATE studies SET lifecycle_status = 'ACTIVE' WHERE study_id = ?").use {
                    it.setObject(1, archived); it.executeUpdate()
                }
                assertEquals("reopening closes it at the server's instant",
                    listOf(CaptureWindow(utc(now.minusHours(1)), utc(now))), gate.captureWindows(archived, "capture"))
            } finally { connection.rollback() }
        }
    }

    /** An unblock leaves the processing block behind as a closed window. */
    @Test fun processingUnblockLeavesAClosedCaptureWindow() {
        val study = UUID.randomUUID()
        seed(study, "blocked")
        TestSecurityUtils.setupSecurityContext()
        try {
            pool("processing-window").use { hds ->
                val processing = ParticipantProcessingService(resolver(hds), Mockito.mock(AuditingManager::class.java))
                processing.block(study, "blocked", "Participant asked for a review", revision(hds, study))
                val blockedAt = hds.connection.use { connection ->
                    val windows = ParticipantCollectionGate(connection).captureWindows(study, "blocked")
                    assertEquals("a block is open while it lasts", 1, windows.size)
                    assertEquals(null, windows.single().end)
                    windows.single().start
                }
                processing.unblock(study, "blocked", revision(hds, study))
                hds.connection.use { connection ->
                    val window = ParticipantCollectionGate(connection).captureWindows(study, "blocked").single()
                    assertEquals(blockedAt, window.start)
                    assertTrue("the block closes at the unblock", window.end!!.isAfter(blockedAt))
                }
            }
        } finally { TestSecurityUtils.clearSecurityContext() }
    }

    @Test fun automaticArchiveStillCommitsQueuedHistoricalUploads() {
        val study = UUID.randomUUID()
        val device = UUID.randomUUID()
        val captured = OffsetDateTime.now().minusDays(1)
        val event = AndroidUploadDiagnosticEvent(UUID.randomUUID().toString(), captured.toLocalDate(),
            "BATTERY", "TIMEOUT", 1, captured, captured)
        seed(study, "backlog")
        TestSecurityUtils.setupSecurityContext()
        try {
            pool("archived-backlog").use { hds ->
                val storage = resolver(hds)
                val limits = StudyLimitsService(storage, Mockito.mock(HazelcastInstance::class.java, Mockito.RETURNS_DEEP_STUBS))
                val scheduledEnd = OffsetDateTime.now().minusMinutes(1).withNano(0)
                hds.connection.use { limits.initializeStudyLimits(it, study, StudyLimits(studyEnds = scheduledEnd)) }
                automaticArchive(storage)
                hds.connection.use { connection ->
                    assertEquals(listOf(CaptureWindow(utc(scheduledEnd))),
                        ParticipantCollectionGate(connection).captureWindows(study, "backlog"))
                }
                val acknowledgments = ParticipantCollectionAcknowledgmentService(storage)
                acknowledgments.withCollectionUploadRecheck(CollectionUploadRequest(study, "backlog", device, null, null), emptySet(),
                    allowPartial = false, allowQueuedCaptures = true) {
                    assertEquals(setOf(UUID.fromString(event.id)),
                        UploadDiagnosticsUploadService(storage).upload(study, "backlog", device, listOf(event)).acceptedIds)
                }
                assertUploaded(hds, study, event)
                assertOnlyQueuedUploadsAreAdmitted(acknowledgments, study, device)
            }
        } finally { TestSecurityUtils.clearSecurityContext() }
    }

    @Test fun aForwardClockStepTemporarilyStopsCollectionWithoutPermanentlyArchivingTheStudy() {
        val study = UUID.randomUUID()
        seed(study, "clock-step")
        TestSecurityUtils.setupSecurityContext()
        try {
            pool("study-clock-step").use { hds ->
                val storage = resolver(hds)
                val participants = studyService(storage)
                val limits = StudyLimitsService(storage, Mockito.mock(HazelcastInstance::class.java, Mockito.RETURNS_DEEP_STUBS))
                val databaseTime = hds.connection.use(::serverNow)
                val before = databaseTime.minusDays(60).withNano(0)
                val ends = before.plusHours(6)
                val previousEnd = utc(before.minusDays(1))
                val previousStop = CaptureWindow(utc(before.minusDays(2)), previousEnd)
                hds.connection.use { connection ->
                    limits.initializeStudyLimits(connection, study, StudyLimits(studyEnds = ends))
                    addClosedWindow(connection, study, previousStop.start, previousEnd)
                }
                val status = mobileStatusReader(storage, study, "clock-step")
                withProjectedProcessTime(before) {
                    automaticArchive(storage)
                    assertEquals(0, participants.pauseEnrolledParticipants(study))
                    assertEquals("ACTIVE", lifecycle(hds, study))
                    assertEquals(503, status().status)
                    assertUploadRetriesWhileClocksDisagree(storage, study, "clock-step")
                }
                setLimit(hds, limits, study, databaseTime.plusHours(6))
                val recovered = readMobileStatus(status())
                assertEquals(ParticipationStatus.ENROLLED, recovered.participationStatus)
                assertEquals(listOf(previousStop), recovered.captureWindows)
            }
        } finally { TestSecurityUtils.clearSecurityContext() }
    }

    @Test fun confirmedActiveDeadlineWithFastDatabaseWaitsForClockAgreement() =
        confirmedDeadlineWaitsForClockAgreement(archive = false, databaseAhead = true)

    @Test fun confirmedArchivedDeadlineWithFastDatabaseWaitsForClockAgreement() =
        confirmedDeadlineWaitsForClockAgreement(archive = true, databaseAhead = true)

    @Test fun confirmedArchivedDeadlineWithSlowDatabaseWaitsForClockAgreement() =
        confirmedDeadlineWaitsForClockAgreement(archive = true, databaseAhead = false)

    private fun confirmedDeadlineWaitsForClockAgreement(archive: Boolean, databaseAhead: Boolean) {
        val study = UUID.randomUUID()
        val participant = "confirmed-deadline"
        seed(study, participant)
        TestSecurityUtils.setupSecurityContext()
        try {
            pool("confirmed-fast-db-$archive").use { hds ->
                val storage = resolver(hds)
                val databaseTime = utc(hds.connection.use(::serverNow).withNano(0))
                val processTime = if (databaseAhead) databaseTime.minusHours(6) else databaseTime.plusHours(6)
                val stop = CaptureWindow(minOf(processTime, databaseTime).minusHours(1))
                val limits = StudyLimitsService(storage, Mockito.mock(HazelcastInstance::class.java, Mockito.RETURNS_DEEP_STUBS))
                hds.connection.use { limits.initializeStudyLimits(it, study, StudyLimits(studyEnds = stop.start)) }
                val status = mobileStatusReader(storage, study, participant)
                withProjectedProcessTime(processTime) {
                    if (archive) automaticArchive(storage)
                    assertEquals(if (archive) "ARCHIVED" else "ACTIVE", lifecycle(hds, study))
                    assertEquals(503, status().status)
                    assertUploadRetriesWhileClocksDisagree(storage, study, participant)
                }
                val stopped = readMobileStatus(status())
                assertEquals(ParticipationStatus.PAUSED, stopped.participationStatus)
                assertEquals(listOf(stop), stopped.captureWindows)
                assertAcquisitionPaused(hds, study, participant)
                assertTrue(ParticipantCollectionAcknowledgmentService(storage).withCollectionUploadRecheck(
                    CollectionUploadRequest(study, participant, UUID.randomUUID(), null, null), emptySet(),
                    allowPartial = false, allowQueuedCaptures = true) { true })
            }
        } finally { TestSecurityUtils.clearSecurityContext() }
    }

    @Test fun aNewManualPauseDoesNotMixItsDatabaseCutoffWithAnotherClock() {
        val study = UUID.randomUUID()
        val participant = "manual-stop"
        seed(study, participant)
        pool("manual-fast-db").use { hds ->
            val storage = resolver(hds)
            val databaseTime = hds.connection.use(::serverNow)
            hds.connection.use { transitionParticipation(it, study, ParticipationStatus.PAUSED) }
            val status = mobileStatusReader(storage, study, participant)
            withProjectedProcessTime(databaseTime.minusHours(6)) {
                assertEquals(503, status().status)
                assertUploadRetriesWhileClocksDisagree(storage, study, participant)
            }
            val paused = readMobileStatus(status())
            assertEquals(ParticipationStatus.PAUSED, paused.participationStatus)
            assertFalse(paused.captureWindows.single().start.toInstant().isBefore(databaseTime.toInstant()))
        }
    }

    @Test fun anAuthorizedPausedUploadWaitsForClockAgreementInTheWriteTransaction() {
        val study = UUID.randomUUID()
        val participant = "paused-upload"
        seed(study, participant)
        pool("paused-upload-fast-db").use { hds ->
            val storage = resolver(hds)
            val databaseTime = hds.connection.use(::serverNow)
            hds.connection.use { transitionParticipation(it, study, ParticipationStatus.PAUSED) }
            withProjectedProcessTime(databaseTime.minusHours(6)) {
                assertUploadRetriesWhileClocksDisagree(storage, study, participant)
            }
        }
    }

    @Test fun aGenuineErasureStillSignalsTheDeviceDuringClockDisagreement() {
        val study = UUID.randomUUID()
        pool("erased-status-fast-db").use { hds ->
            val storage = resolver(hds)
            val databaseTime = hds.connection.use(::serverNow)
            val status = mobileStatusReader(storage, study, "erased", ApiKeyAuthenticationToken.erased())
            withProjectedProcessTime(databaseTime.minusHours(6)) {
                val erased = readMobileStatus(status())
                assertEquals(ParticipationStatus.ERASED, erased.participationStatus)
                assertEquals(emptyList<CaptureWindow>(), erased.captureWindows)
                assertEquals(null, erased.hardStop)
            }
        }
    }

    private fun setLimit(hds: HikariDataSource, limits: StudyLimitsService, study: UUID, end: OffsetDateTime) {
        hds.connection.use { connection ->
            connection.autoCommit = false
            PinnedPlatformConnection.committing(hds, connection) {
                limits.setStudyLimits(connection, study, StudyLimits(studyEnds = end))
            }
        }
    }

    @Test fun discrepantClockDeferralsAreVisible() {
        val study = UUID.randomUUID()
        seed(study, "deadline-clock-metric")
        pool("study-clock-metric").use { hds ->
            val limits = StudyLimitsService(resolver(hds), Mockito.mock(HazelcastInstance::class.java, Mockito.RETURNS_DEEP_STUBS))
            hds.connection.use { connection ->
                val dbNow = serverNow(connection)
                limits.initializeStudyLimits(connection, study, StudyLimits(studyEnds = dbNow.minusHours(1)))
                val count = ChronicleMetrics.backgroundTaskFailuresTotal.labels("study_limits")
                val before = count.get()
                withProjectedProcessTime(dbNow.minusDays(3)) {
                    assertFalse(studyHasExpired(connection, study))
                }
                assertEquals(before + 1, count.get(), 0.0)
            }
        }
    }

    @Test fun aNewBackdatedDeadlineDoesNotRetroactivelyCloseAnActiveStudy() {
        val study = UUID.randomUUID()
        seed(study, "backdated-deadline")
        pool("study-backdated-deadline").use { hds ->
            val storage = resolver(hds)
            val limits = StudyLimitsService(storage, Mockito.mock(HazelcastInstance::class.java, Mockito.RETURNS_DEEP_STUBS))
            val editTime = hds.connection.use(::serverNow)
            setLimit(hds, limits, study, editTime.minusDays(2))
            assertFalse(configuredDeadline(hds, study).toInstant().isBefore(editTime.toInstant()))
        }
    }

    private fun configuredDeadline(hds: HikariDataSource, study: UUID): OffsetDateTime = hds.connection.use { connection ->
        connection.prepareStatement("SELECT study_ends FROM study_limits WHERE study_id = ?").use {
            it.setObject(1, study)
            it.executeQuery().use { rows -> check(rows.next()); rows.getObject(1, OffsetDateTime::class.java) }
        }
    }

    @Test fun aNewBackdatedDeadlineWaitsOutClockDisagreement() {
        val study = UUID.randomUUID()
        seed(study, "backdated-deadline")
        pool("study-disputed-backdate").use { hds ->
            val limits = StudyLimitsService(resolver(hds), Mockito.mock(HazelcastInstance::class.java, Mockito.RETURNS_DEEP_STUBS))
            hds.connection.use { connection ->
                val dbNow = serverNow(connection)
                limits.initializeStudyLimits(connection, study, StudyLimits(studyEnds = dbNow.plusDays(1)))
                withProjectedProcessTime(dbNow.minusDays(3)) {
                    connection.autoCommit = false
                    val refused = assertThrows(ResponseStatusException::class.java) {
                        PinnedPlatformConnection.committing(hds, connection) {
                            limits.setStudyLimits(connection, study, StudyLimits(studyEnds = dbNow.minusDays(4)))
                        }
                    }
                    assertEquals(503, refused.statusCode.value())
                    connection.rollback()
                }
                assertTrue(ParticipantCollectionGate(connection).captureWindows(study, "backdated-deadline").isEmpty())
            }
        }
    }

    @Test fun onlyAnEndTheResearcherSetPausesOrArchives() {
        val openEnded = UUID.randomUUID()
        val ended = UUID.randomUUID()
        seed(openEnded, "open"); seed(ended, "ended")
        // Limits created two years ago with no researcher-set end: no default deadline may have passed since.
        val createdLongAgo = Mockito.mockStatic(OffsetDateTime::class.java, Mockito.CALLS_REAL_METHODS).use { clock ->
            val past = OffsetDateTime.now().minusYears(2)
            clock.`when`<OffsetDateTime> { OffsetDateTime.now() }.thenReturn(past)
            StudyLimits()
        }
        TestSecurityUtils.setupSecurityContext()
        try {
            pool("open-ended").use { hds ->
                val storage = resolver(hds)
                val limits = StudyLimitsService(storage, Mockito.mock(HazelcastInstance::class.java, Mockito.RETURNS_DEEP_STUBS))
                hds.connection.use {
                    limits.initializeStudyLimits(it, openEnded, createdLongAgo)
                    limits.initializeStudyLimits(it, ended, StudyLimits(studyEnds = OffsetDateTime.now().minusMinutes(1)))
                }
                assertEquals(setOf(ended), limits.getStudiesExceedingDurationLimit().intersect(setOf(openEnded, ended)))
                automaticArchive(storage)
                assertEquals(StudyLifecycleStatus.ACTIVE.name, lifecycle(hds, openEnded))
                assertEquals(StudyLifecycleStatus.ARCHIVED.name, lifecycle(hds, ended))
            }
        } finally { TestSecurityUtils.clearSecurityContext() }
    }

    private fun assertUploaded(hds: HikariDataSource, study: UUID, event: AndroidUploadDiagnosticEvent) {
        hds.connection.use { connection ->
            connection.prepareStatement("SELECT event_id FROM upload_diagnostics WHERE study_id = ?").use {
                it.setObject(1, study)
                it.executeQuery().use { rows ->
                    assertTrue(rows.next()); assertEquals(event.id, rows.getString(1)); assertFalse(rows.next())
                }
            }
        }
    }

    /** Archived: a queued upload is admitted; a route that does not drain queues is refused. */
    private fun assertOnlyQueuedUploadsAreAdmitted(acknowledgments: ParticipantCollectionAcknowledgmentService, study: UUID,
                                                   device: UUID) {
        assertTrue(acknowledgments.withCollectionUploadRecheck(CollectionUploadRequest(study, "backlog", device, null, null), emptySet(),
            allowPartial = false, allowQueuedCaptures = true) { true })
        assertThrows(CollectionHaltedException::class.java) {
            acknowledgments.withCollectionUploadRecheck(CollectionUploadRequest(study, "backlog", device, null, null), emptySet(),
                allowPartial = false, allowQueuedCaptures = false) {
                throw AssertionError("A route that does not drain queues wrote while archived")
            }
        }
    }

    private fun automaticArchive(storage: StorageResolver) = lifecycleService(storage).autoArchiveExpiredStudies()

    private fun verifyLifecycleMatrix(connection: Connection) {
        for (lifecycle in StudyLifecycleStatus.entries) for (participation in ParticipationStatus.entries) {
            verifyState(connection, lifecycle, participation)
        }
    }

    private fun verifyState(connection: Connection, lifecycle: StudyLifecycleStatus, participation: ParticipationStatus) {
        val study = seed(connection, participation)
        connection.prepareStatement("UPDATE studies SET lifecycle_status = ? WHERE study_id = ?").use {
            it.setString(1, lifecycle.name); it.setObject(2, study); it.executeUpdate()
        }
        // Withdrawal and Mark not enrolled are a hard stop: NOT_ENROLLED uploads nothing.
        val eligibleParticipant = participation in setOf(ParticipationStatus.ENROLLED,
            ParticipationStatus.PAUSED, ParticipationStatus.COLLECTION_COMPLETED)
        val eligibleStudy = lifecycle in setOf(StudyLifecycleStatus.ACTIVE, StudyLifecycleStatus.ARCHIVED)
        val stopped = lifecycle == StudyLifecycleStatus.ARCHIVED || participation == ParticipationStatus.PAUSED ||
            participation == ParticipationStatus.COLLECTION_COMPLETED
        val accepted = ParticipantCollectionGate(connection).isActive(study, "capture", allowQueuedCaptures = true)
        assertEquals("$lifecycle / $participation", eligibleStudy && eligibleParticipant, accepted)
        assertEquals("$lifecycle / $participation collecting", eligibleStudy && eligibleParticipant && !stopped,
            ParticipantCollectionGate(connection).isActive(study, "capture"))
        if (accepted) {
            ParticipantCollectionGate(connection).requireCollectionAvailable(study, "capture")
        } else {
            assertThrows(CollectionUnavailableException::class.java) {
                ParticipantCollectionGate(connection).requireCollectionAvailable(study, "capture")
            }
        }
        connection.prepareStatement("UPDATE studies SET lifecycle_status = ? WHERE study_id = ?").use {
            it.setString(1, StudyLifecycleStatus.ACTIVE.name); it.setObject(2, study); it.executeUpdate()
        }
        if (lifecycle == StudyLifecycleStatus.ARCHIVED) assertUnarchivedCutoff(connection, study)
        if (participation == ParticipationStatus.ENROLLED) {
            assertTrue(ParticipantCollectionGate(connection).isActive(study, "capture"))
        }
    }

    private fun transitionParticipation(connection: Connection, study: UUID, status: ParticipationStatus): OffsetDateTime? =
        connection.prepareStatement(
            "UPDATE study_participants SET participation_status = ? WHERE study_id = ? RETURNING capture_cutoff",
        ).use {
            it.setString(1, status.name); it.setObject(2, study)
            it.executeQuery().use { rows -> assertTrue(rows.next()); rows.getObject(1, OffsetDateTime::class.java) }
        }

    private fun seed(connection: Connection, participation: ParticipationStatus): UUID = UUID.randomUUID().also { study ->
        connection.prepareStatement("INSERT INTO studies (study_id, title) VALUES (?, 'capture matrix')").use {
            it.setObject(1, study); it.executeUpdate()
        }
        // Erasure removes the row; ERASED is a display status, not a persisted enrollment state.
        if (participation == ParticipationStatus.ERASED) return@also
        seedEnrolledParticipant(connection, study, "capture")
        transitionParticipation(connection, study, participation)
    }

    private fun utc(time: OffsetDateTime): OffsetDateTime = time.toInstant().atOffset(ZoneOffset.UTC)

    private fun setCutoff(connection: Connection, study: UUID, cutoff: OffsetDateTime) {
        connection.prepareStatement("UPDATE study_participants SET capture_cutoff = ? WHERE study_id = ?").use {
            it.setObject(1, cutoff); it.setObject(2, study); it.executeUpdate()
        }
    }

    private fun addClosedWindow(connection: Connection, study: UUID, start: OffsetDateTime, end: OffsetDateTime) {
        connection.prepareStatement(
            "UPDATE study_participants SET closed_capture_windows = tstzmultirange(tstzrange(?, ?)) WHERE study_id = ?",
        ).use { it.setObject(1, start); it.setObject(2, end); it.setObject(3, study); it.executeUpdate() }
    }

    private fun assertUnarchivedCutoff(connection: Connection, study: UUID) {
        connection.prepareStatement("SELECT collection_closed_at FROM studies WHERE study_id = ?").use {
            it.setObject(1, study)
            it.executeQuery().use { rows -> assertTrue(rows.next()); assertEquals(null, rows.getObject(1)) }
        }
    }
}

abstract class MobileCaptureClockTestFixture : ServerSweepTestFixture() {
    protected val statusMapper = JacksonSecurityConfig().secureObjectMapper()

    protected fun assertUploadRetriesWhileClocksDisagree(storage: StorageResolver, study: UUID, participant: String) {
        val refused = assertThrows(ResponseStatusException::class.java) {
            ParticipantCollectionAcknowledgmentService(storage).withCollectionUploadRecheck(
                CollectionUploadRequest(study, participant, UUID.randomUUID(), null, null), emptySet(),
                allowPartial = false, allowQueuedCaptures = true) { error("Disputed upload reached the write transaction") }
        }
        assertEquals(503, refused.statusCode.value())
    }

    protected fun mobileStatusReader(
        storage: StorageResolver, study: UUID, participant: String, token: ApiKeyAuthenticationToken? = null,
    ): () -> MockHttpServletResponse {
        val enrollment = EnrollmentService(storage, Mockito.mock(HazelcastIdGenerationService::class.java),
            Mockito.mock(CandidateManager::class.java))
        val key = UUID.randomUUID()
        val authentication = token ?: ApiKeyAuthenticationToken("apikey:$key", key, study, participant, UUID.randomUUID(),
            ApiKeyScope.READ_ONLY, listOf(SimpleGrantedAuthority("ROLE_API_KEY")))
        val mvc = MockMvcBuilders.standaloneSetup(MobileReminderController(enrollment, studyService(storage),
            Mockito.mock(SurveysManager::class.java), ParticipantCollectionAcknowledgmentService(storage)))
            .setMessageConverters(MappingJackson2HttpMessageConverter(statusMapper)).build()
        return {
            mvc.perform(get("/v4/study/$study/participant/$participant/status").principal(authentication))
                .andReturn().response
        }
    }

    protected fun readMobileStatus(response: MockHttpServletResponse): MobileParticipationStatus {
        assertEquals(response.contentAsString, 200, response.status)
        return statusMapper.readValue(response.contentAsString, MobileParticipationStatus::class.java)
    }

    protected fun assertAcquisitionPaused(hds: HikariDataSource, study: UUID, participant: String) {
        hds.connection.use { connection ->
            connection.isReadOnly = true
            val gate = ParticipantCollectionGate(connection)
            assertFalse(gate.isActive(study, participant, checkConsent = false))
            assertTrue(gate.isActive(study, participant, allowQueuedCaptures = true, checkConsent = false))
        }
    }

    protected fun withProjectedProcessTime(reading: OffsetDateTime, action: () -> Unit) {
        val vm = Mockito.mock(RuntimeMXBean::class.java)
        Mockito.`when`(vm.startTime).thenReturn(reading.minusHours(2).toInstant().toEpochMilli())
        Mockito.`when`(vm.uptime).thenReturn(java.time.Duration.ofHours(2).toMillis())
        Mockito.mockStatic(ManagementFactory::class.java, Mockito.CALLS_REAL_METHODS).use { management ->
            management.`when`<RuntimeMXBean> { ManagementFactory.getRuntimeMXBean() }.thenReturn(vm)
            action()
        }
    }

    protected fun lifecycle(hds: HikariDataSource, study: UUID): String = hds.connection.use { connection ->
        connection.prepareStatement("SELECT lifecycle_status FROM studies WHERE study_id = ?").use {
            it.setObject(1, study)
            it.executeQuery().use { rows -> assertTrue(rows.next()); rows.getString(1) }
        }
    }

    protected fun lifecycleService(
        storage: StorageResolver, audit: AuditingManager = Mockito.mock(AuditingManager::class.java),
    ): StudyLifecycleService {
        val ids = Mockito.mock(HazelcastIdGenerationService::class.java)
        Mockito.`when`(ids.getNextId()).thenAnswer { UUID.randomUUID() }
        return StudyLifecycleService(storage, studyService(storage), Mockito.mock(AuthorizationManager::class.java),
            ids, audit, Mockito.mock(DataDeletionOrchestrator::class.java),
            Mockito.mock(WebhookService::class.java), Mockito.mock(StudyLimitsManager::class.java))
    }

    protected fun serverNow(connection: Connection): OffsetDateTime = connection.prepareStatement("SELECT now()").use {
        it.executeQuery().use { rows -> assertTrue(rows.next()); rows.getObject(1, OffsetDateTime::class.java) }
    }

    protected fun revision(hds: HikariDataSource, study: UUID): Long = hds.connection.use { connection ->
        connection.prepareStatement("SELECT status_revision FROM study_participants WHERE study_id = ?").use {
            it.setObject(1, study)
            it.executeQuery().use { rows -> assertTrue(rows.next()); rows.getLong(1) }
        }
    }
}
