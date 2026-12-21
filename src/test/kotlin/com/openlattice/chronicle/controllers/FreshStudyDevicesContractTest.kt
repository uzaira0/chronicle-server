package com.openlattice.chronicle.controllers

import com.openlattice.chronicle.testing.executeFixture
import com.openlattice.chronicle.data.ParticipationStatus
import com.openlattice.chronicle.services.enrollment.EnrollmentAttemptDigest
import com.openlattice.chronicle.services.enrollment.EnrollmentService
import com.openlattice.chronicle.sources.IOSDevice
import com.openlattice.chronicle.util.RandomDeviceIdUtils
import com.openlattice.chronicle.util.tests.TestDataFactory
import com.openlattice.chronicle.storage.PinnedPlatformConnection
import com.openlattice.chronicle.storage.StorageLayout
import com.openlattice.chronicle.storage.withTransaction
import com.zaxxer.hikari.HikariDataSource
import java.util.UUID
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assume.assumeNotNull
import org.junit.Test
import org.mockito.kotlin.mock
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.web.context.request.RequestContextHolder
import org.springframework.web.context.request.ServletRequestAttributes
import org.mockito.kotlin.whenever

/** run-fresh.sh supplies the encrypted PG19 schema. All test rows share one rollback-only transaction. */
internal class FreshStudyDevicesContractTest : StudyControllerFixture() {
    @After fun clear() = TestSecurityUtils.clearSecurityContext()

    @Test fun registeredAndroidDeviceMatchesWebGolden() = withParticipant { enrollment, study ->
        StudyDeviceGolden.register(enrollment, study)
        StudyDeviceGolden.assertMatches(controller.getStudyDevices(study))
    }

    @Test fun androidEnrollmentHashesAndStoresOnlySanitizedMetadata() = withParticipant { enrollment, study ->
        val sourceId = UUID.randomUUID().toString()
        val id = RandomDeviceIdUtils.deriveRandomDeviceId(study, StudyDeviceGolden.PARTICIPANT, sourceId)
        val sent = TestDataFactory.androidDevice().copy(
            device = sourceId, model = sourceId, brand = "brand", product = "product$sourceId",
            additionalInfo = mapOf("screen" to listOf(440, mapOf("label" to sourceId, "width" to 1080, sourceId to "secret"))),
        )
        val retry = sent.copy(device = "unknown")
        val metadata = sent.enrollmentMetadata(sourceId)
        assertEquals(EnrollmentAttemptDigest.canonicalSourceDeviceHash(metadata),
            EnrollmentAttemptDigest.canonicalSourceDeviceHash(retry.enrollmentMetadata(sourceId)))
        assertEquals(id, enrollment.registerDevice(study, StudyDeviceGolden.PARTICIPANT, id, metadata))
        val row = controller.getStudyDevices(study).getValue(StudyDeviceGolden.PARTICIPANT).single()
        assertEquals(id, row.getValue("randomDeviceId"))
        val stored = row.getValue("sourceDevice") as com.fasterxml.jackson.databind.JsonNode
        assertFalse(stored.toString().contains(sourceId))
        assertEquals("unknown", stored.path("model").asText())
        assertEquals("unknown", stored.path("product").asText())
        assertEquals("brand", stored.path("brand").asText())
        val screen = stored.path("additionalInfo").path("screen")
        assertEquals(440, screen[0].asInt())
        assertEquals(1080, screen[1].path("width").asInt())
        assertEquals("unknown", screen[1].path("label").asText())
    }

    @Test fun iosEnrollmentRetainsModelAndScrubsInstallationId() = withParticipant { enrollment, study ->
        val sourceId = UUID.randomUUID().toString()
        val id = RandomDeviceIdUtils.deriveRandomDeviceId(study, StudyDeviceGolden.PARTICIPANT, sourceId)
        val sent = IOSDevice("iOS", "iPhone", "label-${sourceId.uppercase()}", sourceId)
        val metadata = sent.enrollmentMetadata(sourceId)
        assertEquals(EnrollmentAttemptDigest.canonicalSourceDeviceHash(IOSDevice("iOS", "iPhone", "unknown", "unknown")),
            EnrollmentAttemptDigest.canonicalSourceDeviceHash(metadata))
        // iOS enrollment writes a receipt using the HTTP body length.
        val previous = RequestContextHolder.getRequestAttributes()
        val request = MockHttpServletRequest().apply {
            setContent(com.fasterxml.jackson.databind.ObjectMapper().writeValueAsBytes(sent))
        }
        try {
            RequestContextHolder.setRequestAttributes(ServletRequestAttributes(request))
            assertEquals(id, enrollment.registerDevice(study, StudyDeviceGolden.PARTICIPANT, id, metadata))
        } finally {
            RequestContextHolder.setRequestAttributes(previous)
        }
        val devices = controller.getStudyDevices(study)
        StudyDeviceGolden.assertMatches(devices, id)
        val row = devices.getValue(StudyDeviceGolden.PARTICIPANT).single()
        val stored = row.getValue("sourceDevice") as com.fasterxml.jackson.databind.JsonNode
        assertFalse(stored.toString().contains(sourceId, ignoreCase = true))
        assertEquals("iPhone", stored.path("model").asText())
        assertEquals("unknown", stored.path("localizedModel").asText())
        assertEquals("unknown", stored.path("version").asText())
    }

    private fun withParticipant(checkParticipant: (EnrollmentService, UUID) -> Unit) {
        val port = System.getenv("STORAGE_FRESH_PORT")
        assumeNotNull(port)
        TestSecurityUtils.setupAuthorizedResearcher(authorizationManager)
        val study = UUID.randomUUID()
        val candidate = UUID.randomUUID()
        HikariDataSource().use { pool ->
            pool.jdbcUrl = "jdbc:postgresql://127.0.0.1:${port.toInt()}/chronicle_fresh"
            pool.username = "fresh_owner"
            pool.password = System.getenv("POSTGRES_PASSWORD")
            pool.maximumPoolSize = 1
            pool.connection.use { db ->
                db.withTransaction(rollbackOnSuccess = true) {
                    check(StorageLayout.isModern(db))
                    db.createStatement().use { sql ->
                        sql.executeQuery("SELECT baseline FROM chronicle_storage_history").use { rows ->
                            check(rows.next() && rows.getString(1) == "pg19-1" && !rows.next())
                        }
                        sql.executeFixture("""
                            INSERT INTO studies (study_id, title) VALUES (?, 'Device contract');
                            INSERT INTO candidates (candidate_id) VALUES (?);
                            SELECT set_config('app.authorized_studies', ?, true);
                            SET LOCAL app.is_admin = 'false';
                            SET LOCAL ROLE chronicle_app;
                        """, study, candidate, study)
                    }
                    PinnedPlatformConnection.pinning(pool, db) {
                        whenever(storageResolver.getPlatformStorage()).thenReturn(PinnedPlatformConnection.resolve(pool))
                        val enrollment = EnrollmentService(storageResolver, idGenerationService, mock())
                        enrollment.registerParticipant(db, study, StudyDeviceGolden.PARTICIPANT, candidate, ParticipationStatus.ENROLLED)
                        checkParticipant(enrollment, study)
                    }
                }
            }
        }
    }
}
