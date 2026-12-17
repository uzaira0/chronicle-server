package com.openlattice.chronicle.services.enrollment

import com.geekbeast.controllers.exceptions.ResourceNotFoundException

import com.geekbeast.mappers.mappers.ObjectMappers
import com.openlattice.chronicle.auditing.AuditingManager
import com.openlattice.chronicle.configuration.ErrorSanitizationConfig
import com.openlattice.chronicle.controllers.ChronicleServerExceptionHandler
import com.openlattice.chronicle.data.ParticipationStatus
import com.openlattice.chronicle.generated.ParticipantProcessingContracts
import com.openlattice.chronicle.ids.HazelcastIdGenerationService
import com.openlattice.chronicle.services.candidates.CandidateManager
import com.openlattice.chronicle.sources.AndroidDevice
import com.openlattice.chronicle.sources.IOSDevice
import com.openlattice.chronicle.sources.SourceDevice
import com.openlattice.chronicle.storage.StorageResolver
import com.openlattice.chronicle.util.ChronicleStorageException
import com.zaxxer.hikari.HikariDataSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import com.openlattice.chronicle.services.studies.ParticipationStatusNotWritable
import org.mockito.Mockito
import com.openlattice.chronicle.controllers.kEq
import com.openlattice.chronicle.controllers.kAnyString
import org.mockito.Mockito.`when`
import org.mockito.Mockito.verify
import org.springframework.security.access.AccessDeniedException
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.SQLException
import java.util.*
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RestController

class EnrollmentServiceTest {

    private lateinit var storageResolver: StorageResolver
    private lateinit var idGenerationService: HazelcastIdGenerationService
    private lateinit var candidateManager: CandidateManager
    private lateinit var service: EnrollmentService
    private lateinit var mockHds: HikariDataSource
    private lateinit var mockConnection: Connection
    private lateinit var mockPs: PreparedStatement
    private lateinit var mockRs: ResultSet

    @Before
    fun setUp() {
        storageResolver = Mockito.mock(StorageResolver::class.java)
        idGenerationService = Mockito.mock(HazelcastIdGenerationService::class.java)
        candidateManager = Mockito.mock(CandidateManager::class.java)
        mockHds = Mockito.mock(HikariDataSource::class.java)
        mockConnection = Mockito.mock(Connection::class.java)
        mockPs = Mockito.mock(PreparedStatement::class.java)
        mockRs = Mockito.mock(ResultSet::class.java)

        `when`(storageResolver.getPlatformStorage()).thenReturn(mockHds)
        `when`(mockHds.connection).thenReturn(mockConnection)
        `when`(mockConnection.prepareStatement(kAnyString())).thenReturn(mockPs)
        `when`(mockPs.executeQuery()).thenReturn(mockRs)

        allowReuse(mockConnection)
        service = EnrollmentService(storageResolver, idGenerationService, candidateManager)
    }

    private fun allowReuse(connection: Connection) {
        com.openlattice.chronicle.services.upload.stubLegacyDatabase(connection)
        val fence = Mockito.mock(PreparedStatement::class.java)
        val rows = Mockito.mock(ResultSet::class.java)
        `when`(rows.next()).thenReturn(true)
        `when`(fence.executeQuery()).thenReturn(rows)
        `when`(rows.getString("lifecycle_status")).thenReturn("ACTIVE")
        com.openlattice.chronicle.services.upload.stubNoClosedCaptureWindows(rows)
        `when`(connection.prepareStatement(Mockito.argThat { sql: String? -> sql != null && (sql.contains("AS erased") || sql.contains(
            "pg_advisory_xact_lock") || sql.contains("SELECT lifecycle_status")) })).thenReturn(fence)
    }

    @Test
    fun testServiceConstructsSuccessfully() {
        assertNotNull(service)
    }

    // --- registerParticipant tests ---

    @Test
    fun testRegisterParticipantExecutesInsert() {
        val studyId = UUID.randomUUID()
        val participantId = "participant-1"
        val candidateId = UUID.randomUUID()
        `when`(mockPs.executeUpdate()).thenReturn(1)

        service.registerParticipant(
            mockConnection, studyId, participantId, candidateId, ParticipationStatus.ENROLLED
        )

        verify(mockPs).setObject(1, studyId)
        verify(mockPs).setString(2, participantId)
        verify(mockPs).setObject(3, candidateId)
        verify(mockPs).setString(4, ParticipationStatus.ENROLLED.name)
        verify(mockPs).executeUpdate()
    }

    @Test
    fun testRegistrationRejectsReadOnlyStatusBeforeUsingTheDatabase() {
        Mockito.clearInvocations(mockConnection, mockPs)
        for (status in listOf(ParticipationStatus.UNKNOWN, ParticipationStatus.ERASED)) {
            assertThrows(ParticipationStatusNotWritable::class.java) {
                service.registerParticipant(mockConnection, UUID.randomUUID(), "participant-2", UUID.randomUUID(), status)
            }
        }
        Mockito.verifyNoInteractions(mockConnection, mockPs)
    }

    @Test
    fun testRegisterParticipantWithNotEnrolledStatus() {
        val studyId = UUID.randomUUID()
        `when`(mockPs.executeUpdate()).thenReturn(1)

        service.registerParticipant(
            mockConnection, studyId, "p3", UUID.randomUUID(), ParticipationStatus.NOT_ENROLLED
        )

        verify(mockPs).setString(4, ParticipationStatus.NOT_ENROLLED.name)
    }

    /** Rethrows what the service threw, so the advice sees exactly that exception. */
    @RestController
    class Rethrowing(private val failure: Throwable) {
        @PostMapping("/register") fun register(): Unit = throw failure
    }

    // Someone registered the id first (a colleague, or after the dashboard's list loaded). The dashboard acts on the
    // code, so the answer is a coded 409, and the database detail stays in the sanitized cause, never in the body.
    @Test
    fun duplicateRegistrationAnswersCodedConflictWithoutDatabaseText() {
        val duplicate = SQLException("duplicate key value violates unique constraint study_participants_pkey", "23505")
        `when`(mockPs.executeUpdate()).thenThrow(duplicate)

        val thrown = runCatching {
            service.registerParticipant(
                mockConnection, UUID.randomUUID(), "participant-duplicate", UUID.randomUUID(), ParticipationStatus.ENROLLED
            )
        }.exceptionOrNull() ?: throw AssertionError("A duplicate registration must fail")
        val safeCause = thrown.cause as ChronicleStorageException
        assertEquals(duplicate.sqlState, safeCause.sqlState)
        assertNull(safeCause.cause)
        assertFalse(safeCause.toString().contains("study_participants"))

        val handler = ChronicleServerExceptionHandler(
            Mockito.mock(AuditingManager::class.java),
            ErrorSanitizationConfig(sanitizeErrors = true, includeErrorId = true, logFullErrors = false),
        )
        val response = MockMvcBuilders.standaloneSetup(Rethrowing(thrown)).setControllerAdvice(handler).build()
            .perform(post("/register")).andReturn().response
        assertEquals(409, response.status)
        val body = ObjectMappers.getJsonMapper().readTree(response.contentAsString)
        assertEquals(ParticipantProcessingContracts.PARTICIPANT_ALREADY_REGISTERED_CODE, body.path("code").asText())
        assertEquals("Participant is already registered for this study", body.path("message").asText())
        for (internal in listOf("study_participants", "23505", "duplicate key")) {
            assertFalse(response.contentAsString, response.contentAsString.contains(internal))
        }
    }

    @Test
    fun testRegisterParticipantPreservesOtherSqlFailures() {
        val databaseFailure = SQLException("database unavailable", "08006")
        `when`(mockPs.executeUpdate()).thenThrow(databaseFailure)

        val thrown = assertThrows(ChronicleStorageException::class.java) {
            service.registerParticipant(
                mockConnection,
                UUID.randomUUID(),
                "participant-new",
                UUID.randomUUID(),
                ParticipationStatus.ENROLLED
            )
        }

        assertEquals(databaseFailure.sqlState, thrown.sqlState)
        assertNull(thrown.cause)
        assertFalse(thrown.toString().contains("database unavailable"))
    }

    // --- isKnownParticipant tests ---

    @Test
    fun testIsKnownParticipantReturnsTrue() {
        `when`(mockRs.next()).thenReturn(true)
        `when`(mockRs.getLong("count")).thenReturn(1L)

        val result = service.isKnownParticipant(UUID.randomUUID(), "p1")

        assertTrue(result)
    }

    @Test
    fun testIsKnownParticipantReturnsFalse() {
        `when`(mockRs.next()).thenReturn(true)
        `when`(mockRs.getLong("count")).thenReturn(0L)

        val result = service.isKnownParticipant(UUID.randomUUID(), "p1")

        assertFalse(result)
    }

    @Test
    fun testIsKnownParticipantThrowsWhenNoCountReturned() {
        `when`(mockRs.next()).thenReturn(false)

        assertThrows(IllegalStateException::class.java) {
            service.isKnownParticipant(UUID.randomUUID(), "p1")
        }
    }

    // --- isKnownDatasource tests ---

    @Test
    fun testIsKnownDatasourceReturnsTrue() {
        `when`(mockRs.next()).thenReturn(true)
        `when`(mockRs.getLong("count")).thenReturn(1L)

        val result = service.isKnownDatasource(UUID.randomUUID(), "p1", UUID.randomUUID())

        assertTrue(result)
    }

    @Test
    fun testIsKnownDatasourceReturnsFalse() {
        `when`(mockRs.next()).thenReturn(true)
        `when`(mockRs.getLong("count")).thenReturn(0L)

        val result = service.isKnownDatasource(UUID.randomUUID(), "p1", UUID.randomUUID())

        assertFalse(result)
    }

    @Test
    fun testIsKnownDatasourceThrowsWhenNoCountReturned() {
        `when`(mockRs.next()).thenReturn(false)

        assertThrows(IllegalStateException::class.java) {
            service.isKnownDatasource(UUID.randomUUID(), "p1", UUID.randomUUID())
        }
    }

    // --- studyExists tests ---

    @Test
    fun testStudyExistsReturnsTrue() {
        `when`(mockRs.next()).thenReturn(true)
        `when`(mockRs.getLong("count")).thenReturn(1L)

        assertTrue(service.studyExists(UUID.randomUUID()))
    }

    @Test
    fun testStudyExistsReturnsFalse() {
        `when`(mockRs.next()).thenReturn(true)
        `when`(mockRs.getLong("count")).thenReturn(0L)

        assertFalse(service.studyExists(UUID.randomUUID()))
    }

    @Test
    fun testStudyExistsThrowsWhenNoCountReturned() {
        `when`(mockRs.next()).thenReturn(false)

        assertThrows(IllegalStateException::class.java) {
            service.studyExists(UUID.randomUUID())
        }
    }

    // --- getOrganizationIdForStudy tests ---

    @Test
    fun testGetOrganizationIdForStudyReturnsId() {
        val orgId = UUID.randomUUID()
        `when`(mockRs.next()).thenReturn(true)
        `when`(mockRs.getObject(kAnyString(), kEq(UUID::class.java))).thenReturn(orgId)

        val result = service.getOrganizationIdForStudy(UUID.randomUUID())

        assertEquals(orgId, result)
    }

    @Test
    fun testGetOrganizationIdForStudyThrowsWhenNotFound() {
        `when`(mockRs.next()).thenReturn(false)

        assertThrows(ResourceNotFoundException::class.java) {
            service.getOrganizationIdForStudy(UUID.randomUUID())
        }
    }

    // --- registerDevice tests ---

    @Test
    fun testRegisterDeviceThrowsForUnknownParticipant() {
        // isKnownParticipant returns false
        `when`(mockRs.next()).thenReturn(true)
        `when`(mockRs.getLong("count")).thenReturn(0L)

        val device = AndroidDevice("dev", "model", "code", "brand", "11", "30", "product", fcmRegistrationToken = "tok")
        assertThrows(AccessDeniedException::class.java) {
            service.registerDevice(UUID.randomUUID(), "unknown-p", UUID.randomUUID(), device)
        }
    }

    @Test
    fun testRegisterDeviceThrowsForUnsupportedDeviceType() {
        // isKnownParticipant returns true
        `when`(mockRs.next()).thenReturn(true)
        `when`(mockRs.getLong("count")).thenReturn(1L)

        val unsupportedDevice = Mockito.mock(SourceDevice::class.java)
        assertThrows(UnsupportedOperationException::class.java) {
            service.registerDevice(UUID.randomUUID(), "p1", UUID.randomUUID(), unsupportedDevice)
        }
    }

    @Test
    fun testRegisterDeviceWithAndroidDeviceReturnsNewId() {
        val newRandomDeviceId: UUID = UUID.randomUUID()

        // isKnownParticipant check — returns count > 0
        val countRs = Mockito.mock(ResultSet::class.java)
        allowReuse(mockConnection)
        `when`(countRs.next()).thenReturn(true)
        `when`(countRs.getLong("count")).thenReturn(1L)

        // INSERT ... RETURNING random_device_id
        val insertRs = Mockito.mock(ResultSet::class.java)
        `when`(insertRs.next()).thenReturn(true)
        `when`(insertRs.getObject(kAnyString(), kEq(UUID::class.java))).thenReturn(newRandomDeviceId)

        val insertPs = Mockito.mock(PreparedStatement::class.java)
        `when`(insertPs.executeQuery()).thenReturn(insertRs)

        // Two prepareStatement calls: first for COUNT, second for INSERT
        val countPs = Mockito.mock(PreparedStatement::class.java)
        `when`(countPs.executeQuery()).thenReturn(countRs)

        `when`(mockConnection.prepareStatement(kAnyString()))
            .thenReturn(countPs)
            .thenReturn(insertPs)
        allowReuse(mockConnection)

        val device = AndroidDevice("dev", "model", "code", "brand", "11", "30", "product", fcmRegistrationToken = "fcm-token-123")

        val result = service.registerDevice(UUID.randomUUID(), "p1", UUID.randomUUID(), device)

        assertEquals(newRandomDeviceId, result)
    }

    @Test
    fun testRegisterDeviceWithIosDeviceReturnsNewId() {
        val newRandomDeviceId: UUID = UUID.randomUUID()

        val countRs = Mockito.mock(ResultSet::class.java)
        allowReuse(mockConnection)
        `when`(countRs.next()).thenReturn(true)
        `when`(countRs.getLong("count")).thenReturn(1L)

        // INSERT ... RETURNING random_device_id
        val insertRs = Mockito.mock(ResultSet::class.java)
        `when`(insertRs.next()).thenReturn(true)
        `when`(insertRs.getObject(kAnyString(), kEq(UUID::class.java))).thenReturn(newRandomDeviceId)

        val insertPs = Mockito.mock(PreparedStatement::class.java)
        `when`(insertPs.executeQuery()).thenReturn(insertRs)

        val countPs = Mockito.mock(PreparedStatement::class.java)
        `when`(countPs.executeQuery()).thenReturn(countRs)

        `when`(mockConnection.prepareStatement(kAnyString()))
            .thenReturn(countPs)
            .thenReturn(insertPs)
        allowReuse(mockConnection)

        val device = IOSDevice("iOS", "iPhone13,2", "iPhone", "15.0", apnDeviceToken = "apn-token-456")

        val result = service.registerDevice(UUID.randomUUID(), "p1", UUID.randomUUID(), device)

        assertEquals(newRandomDeviceId, result)
    }

    // --- getParticipationStatus tests ---

    @Test
    fun testGetParticipationStatusReturnsEnrolled() {
        `when`(mockRs.next()).thenReturn(true)
        `when`(mockRs.getString(kAnyString())).thenReturn(ParticipationStatus.ENROLLED.name)

        val result = service.getParticipationStatus(UUID.randomUUID(), "p1")

        assertEquals(ParticipationStatus.ENROLLED, result)
    }

    @Test
    fun testGetParticipationStatusThrowsWhenNotFound() {
        `when`(mockRs.next()).thenReturn(false)

        assertThrows(IllegalStateException::class.java) {
            service.getParticipationStatus(UUID.randomUUID(), "p1")
        }
    }

    // --- getParticipant tests ---

    @Test
    fun testGetParticipantThrowsWhenNotFound() {
        `when`(mockRs.next()).thenReturn(false)

        assertThrows(IllegalStateException::class.java) {
            service.getParticipant(UUID.randomUUID(), "nonexistent")
        }
    }

    // --- Multiple UUID tests ---

    @Test
    fun testStudyExistsWithSpecificStudyId() {
        val studyId = UUID.fromString("00000000-0000-0000-0000-000000000001")
        `when`(mockRs.next()).thenReturn(true)
        `when`(mockRs.getLong("count")).thenReturn(1L)

        assertTrue(service.studyExists(studyId))

        verify(mockPs).setObject(1, studyId)
    }

    @Test
    fun testIsKnownParticipantSetsCorrectParameters() {
        val studyId = UUID.randomUUID()
        val participantId = "test-participant"
        `when`(mockRs.next()).thenReturn(true)
        `when`(mockRs.getLong("count")).thenReturn(1L)

        service.isKnownParticipant(studyId, participantId)

        verify(mockPs).setObject(1, studyId)
        verify(mockPs).setString(2, participantId)
    }

    @Test
    fun testIsKnownDatasourceSetsCorrectParameters() {
        val studyId = UUID.randomUUID()
        val participantId = "test-p"
        val randomDeviceId = UUID.randomUUID()
        `when`(mockRs.next()).thenReturn(true)
        `when`(mockRs.getLong("count")).thenReturn(0L)

        service.isKnownDatasource(studyId, participantId, randomDeviceId)

        verify(mockPs).setObject(1, studyId)
        verify(mockPs).setString(2, participantId)
        verify(mockPs).setObject(3, randomDeviceId)
    }

    @Test
    fun testRegisterParticipantUsesProvidedConnection() {
        val conn = Mockito.mock(Connection::class.java)
        val ps = Mockito.mock(PreparedStatement::class.java)
        `when`(conn.prepareStatement(kAnyString())).thenReturn(ps)
        allowReuse(conn)
        `when`(ps.executeUpdate()).thenReturn(1)

        service.registerParticipant(
            conn, UUID.randomUUID(), "p-ext", UUID.randomUUID(), ParticipationStatus.ENROLLED
        )

        // Verify the provided connection was used (not storageResolver)
        verify(conn, Mockito.atLeastOnce()).prepareStatement(kAnyString())
    }

    @Test
    fun testGetOrganizationIdSetsCorrectStudyIdParameter() {
        val studyId = UUID.randomUUID()
        val orgId = UUID.randomUUID()
        `when`(mockRs.next()).thenReturn(true)
        `when`(mockRs.getObject(kAnyString(), kEq(UUID::class.java))).thenReturn(orgId)

        service.getOrganizationIdForStudy(studyId)

        verify(mockPs).setObject(1, studyId)
    }

    @Test
    fun testStudyExistsMultipleCount() {
        `when`(mockRs.next()).thenReturn(true)
        `when`(mockRs.getLong("count")).thenReturn(5L)

        assertTrue(service.studyExists(UUID.randomUUID()))
    }

    @Test fun erasedDeviceStatusPreservesTheErasureSignal() {
        `when`(mockConnection.createStatement()).thenReturn(Mockito.mock(java.sql.Statement::class.java))
        `when`(mockConnection.prepareStatement(Mockito.contains("chronicle_has_participant_erasure"))).thenReturn(mockPs)
        `when`(mockRs.next()).thenReturn(true)
        `when`(mockRs.getBoolean("erased")).thenReturn(true)
        val serverTime = java.time.OffsetDateTime.parse("2026-10-28T12:00:00.123Z")
        `when`(mockRs.getObject("server_time", java.time.OffsetDateTime::class.java)).thenReturn(serverTime)
        assertEquals(ParticipationStatus.ERASED, service.getDeviceParticipationStatus(UUID.randomUUID(), "erased-subject"))
        val collection = service.getDeviceCollectionStatus(UUID.randomUUID(), "erased-subject", UUID.randomUUID())
        assertEquals(ParticipationStatus.ERASED, collection.participationStatus)
        assertEquals(null, collection.purgeCutoff)
        assertEquals("the phone measures its clock against the database's", serverTime, collection.serverTime)
        assertEquals("an erased subject has no windows to apply", emptyList<Any>(), collection.captureWindows)
    }

}
