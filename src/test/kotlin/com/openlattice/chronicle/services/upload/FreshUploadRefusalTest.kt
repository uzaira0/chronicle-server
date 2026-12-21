package com.openlattice.chronicle.services.upload

import com.openlattice.chronicle.data.ParticipationStatus
import com.openlattice.chronicle.services.enrollment.EnrollmentService
import com.openlattice.chronicle.services.studies.ParticipantAlerts
import com.openlattice.chronicle.services.upload.UploadRefusalRecorder.Device
import com.openlattice.chronicle.storage.StorageLayout
import com.openlattice.chronicle.storage.StorageResolver
import com.openlattice.chronicle.storage.rls.RLSDataSources
import com.openlattice.chronicle.storage.rls.RLSRequestContext
import com.openlattice.chronicle.storage.withTransaction
import com.openlattice.chronicle.study.UploadRefusalSummary
import com.zaxxer.hikari.HikariDataSource
import java.time.Instant
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNotNull
import org.junit.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

/**
 * run-fresh.sh supplies a disposable encrypted PG19 instance. The recorder writes through the pool wrapper the
 * server uses, so the system context it asks for is the one the database functions check.
 */
internal class FreshUploadRefusalTest {
    private val storageResolver = mock<StorageResolver>()
    private val study = UUID.randomUUID()
    private val waiting = Device(study, "waits-for-update", UUID.randomUUID())
    private val refused = Device(study, "refused", UUID.randomUUID())
    private val tablet = refused.copy(randomDeviceId = UUID.randomUUID())

    @Test
    fun refusedUploadsAreKeptForEachDeviceAndRouteUntilThatDeviceIsAccepted() {
        val port = System.getenv("STORAGE_FRESH_PORT")
        assumeNotNull(port)
        HikariDataSource().use { raw ->
            raw.jdbcUrl = "jdbc:postgresql://127.0.0.1:${port.toInt()}/chronicle_fresh"
            raw.username = "fresh_owner"
            raw.password = System.getenv("POSTGRES_PASSWORD")
            raw.maximumPoolSize = 2
            val pool = RLSDataSources.wrapUncachedRequestScoped(raw)
            whenever(storageResolver.getPlatformStorage()).thenReturn(pool)
            enrollRefusalParticipants(pool)
            val recorder = UploadRefusalRecorder(storageResolver)
            val alerts = ParticipantAlerts(storageResolver)

            assertEquals(UploadRefusalSummary("2026.12.4", 0, null, 0, "0", null, emptyList()), notice(alerts))

            val started = Instant.now().minusSeconds(5)
            recordRefusals(recorder)
            checkOpenNotice(notice(alerts), started)
            checkAlertPage(alerts)
            checkReleaseOrdering(alerts)
            checkAcceptedUploadsResolve(recorder, alerts)
        }
    }

    // The dashboard reads as a researcher of the study; the system context stands in for that here.
    private fun notice(alerts: ParticipantAlerts, release: String? = "2026.12.4"): UploadRefusalSummary =
        RLSRequestContext.withSystemContext { alerts.uploadRefusals(study, release) }

    private fun enrollRefusalParticipants(pool: HikariDataSource) {
        RLSRequestContext.withSystemContext {
            pool.connection.use { db ->
                check(StorageLayout.isModern(db))
                db.withTransaction {
                    val candidates = List(2) { UUID.randomUUID() }
                    db.createStatement().use { sql ->
                        sql.execute("INSERT INTO studies (study_id, title) VALUES ('$study', 'Refused uploads')")
                        candidates.forEach { sql.execute("INSERT INTO candidates (candidate_id) VALUES ('$it')") }
                    }
                    val enrollment = EnrollmentService(storageResolver, mock(), mock())
                    enrollment.registerParticipant(db, study, waiting.participantId, candidates[0], ParticipationStatus.ENROLLED)
                    enrollment.registerParticipant(db, study, refused.participantId, candidates[1], ParticipationStatus.ENROLLED)
                }
            }
        }
    }

    private fun recordRefusals(recorder: UploadRefusalRecorder) {
        recorder.serverUpdateRequired(waiting, "android/107", "2026.12.6", "2026.12.4")
        recorder.serverUpdateRequired(waiting, "android/108", "2026.12.7", "2026.12.4")
        recorder.uploadRefused(refused, "android", UploadRefusalRecorder.BODY_UNREADABLE, "error-1", "android/106")
        recorder.uploadRefused(refused, "android", UploadRefusalRecorder.BODY_UNREADABLE, "error-2", "android/106")
        recorder.uploadRefused(refused, "android/device-settings", UploadRefusalRecorder.BAD_REQUEST, null, null)
        recorder.uploadRefused(tablet, "android", UploadRefusalRecorder.BODY_UNREADABLE, "error-3", "android/105")
        // A key whose participant is not enrolled in the study leaves nothing and fails nothing.
        recorder.uploadRefused(Device(study, "nobody", UUID.randomUUID()), "android", UploadRefusalRecorder.BAD_REQUEST, "error-4", null)
        recorder.uploadRefused(Device(UUID.randomUUID(), refused.participantId, UUID.randomUUID()), "android",
            UploadRefusalRecorder.BAD_REQUEST, "error-5", null)
    }

    private fun checkOpenNotice(open: UploadRefusalSummary, started: Instant) {
        assertEquals("2026.12.4", open.serverRelease)
        assertEquals(1, open.serverUpdateDevices)
        assertEquals("2026.12.7", open.requiredServerRelease)
        assertEquals(2, open.refusedDevices)
        assertEquals("4", open.refusedUploads)
        assertTrue(open.refusedSince, Instant.parse(open.refusedSince).let { it > started && it <= Instant.now().plusSeconds(5) })
        assertEquals(4, open.entries.size)
        val update = open.entries.single { it.kind == UploadRefusalRecorder.SERVER_UPDATE_REQUIRED }
        assertEquals(listOf(waiting.participantId, waiting.randomDeviceId.toString(), null, null, "android/108", "2026.12.7", null, "2"),
            listOf(update.participantId, update.deviceId, update.route, update.code, update.appBuild, update.minServerRelease,
                update.errorId, update.uploads))
        val usage = open.entries.single { it.deviceId == refused.randomDeviceId.toString() && it.route == "android" }
        assertEquals(listOf(refused.participantId, UploadRefusalRecorder.UPLOAD_REQUEST_REFUSED,
            UploadRefusalRecorder.BODY_UNREADABLE, "android/106", null, "error-2", "2"),
            listOf(usage.participantId, usage.kind, usage.code, usage.appBuild, usage.minServerRelease, usage.errorId, usage.uploads))
        assertTrue(Instant.parse(usage.firstRefusedAt) <= Instant.parse(usage.lastRefusedAt))
        val settings = open.entries.single { it.route == "android/device-settings" }
        assertEquals(listOf(UploadRefusalRecorder.BAD_REQUEST, null, null, "1"),
            listOf(settings.code, settings.appBuild, settings.errorId, settings.uploads))
        assertEquals("1", open.entries.single { it.deviceId == tablet.randomDeviceId.toString() }.uploads)
    }

    // The participant list's alert rows carry the same entries.
    private fun checkAlertPage(alerts: ParticipantAlerts) {
        val page = RLSRequestContext.withSystemContext { requireNotNull(alerts.page(study, 50, 0)) }
        val kinds = page.participants.associate { row -> row.participantId to row.alerts.map { it.kind }.toSet() }
        assertEquals(setOf(UploadRefusalRecorder.SERVER_UPDATE_REQUIRED), kinds[waiting.participantId])
        assertEquals(setOf(UploadRefusalRecorder.UPLOAD_REQUEST_REFUSED), kinds[refused.participantId])
        val shown = page.participants.single { it.participantId == refused.participantId }.alerts.single().details
        assertEquals(setOf("android" to "2", "android/device-settings" to "1", "android" to "1"),
            shown.map { it.route to it.occurrenceCount }.toSet())
        assertEquals(setOf(refused.randomDeviceId.toString(), tablet.randomDeviceId.toString()), shown.map { it.device }.toSet())
    }

    // Once this server names the release the app needs, the notice stops counting the device at once;
    // the entry itself closes at that device's next request.
    private fun checkReleaseOrdering(alerts: ParticipantAlerts) {
        assertEquals(0, notice(alerts, "2026.12.7").serverUpdateDevices)
        assertNull(notice(alerts, "2026.12.7").requiredServerRelease)
        assertEquals(1, notice(alerts, "2026.12.6").serverUpdateDevices)
        // A release name that does not order hides nothing.
        assertEquals(1, notice(alerts, "development").serverUpdateDevices)
        assertEquals(1, notice(alerts, null).serverUpdateDevices)
    }

    // An accepted upload resolves that device's entry for that route and nothing else.
    private fun checkAcceptedUploadsResolve(recorder: UploadRefusalRecorder, alerts: ParticipantAlerts) {
        recorder.uploadAccepted(refused, "android")
        notice(alerts).let { left ->
            assertEquals(2, left.refusedDevices)
            assertEquals("2", left.refusedUploads)
            assertEquals(setOf(refused.randomDeviceId.toString() to "android/device-settings", tablet.randomDeviceId.toString() to "android"),
                left.entries.filter { it.kind == UploadRefusalRecorder.UPLOAD_REQUEST_REFUSED }.map { it.deviceId to it.route }.toSet())
        }
        recorder.uploadAccepted(refused, "android/device-settings")
        // A server process started later still resolves what an earlier one recorded.
        UploadRefusalRecorder(storageResolver).uploadAccepted(tablet, "android")
        assertEquals(0, notice(alerts).refusedDevices)
        assertEquals("0", notice(alerts).refusedUploads)
        assertNull(notice(alerts).refusedSince)
        UploadRefusalRecorder(storageResolver).serverCanServe(waiting)
        assertEquals(emptyList<Any>(), notice(alerts).entries)
        assertEquals(emptyList<Any>(), RLSRequestContext.withSystemContext { requireNotNull(alerts.page(study, 50, 0)) }
            .participants.flatMap { it.alerts })
    }
}
