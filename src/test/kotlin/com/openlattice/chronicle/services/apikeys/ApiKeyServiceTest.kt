package com.openlattice.chronicle.services.apikeys

import org.junit.Assert.assertThrows

import com.openlattice.chronicle.apikey.ApiKeyCreateRequest
import com.openlattice.chronicle.apikey.ApiKeyScope
import com.openlattice.chronicle.auditing.AuditingManager
import com.openlattice.chronicle.controllers.TestSecurityUtils
import com.openlattice.chronicle.ids.HazelcastIdGenerationService
import com.openlattice.chronicle.storage.StorageResolver
import com.zaxxer.hikari.HikariDataSource
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.Mockito
import com.openlattice.chronicle.controllers.kAnyString
import org.mockito.Mockito.`when`
import org.mockito.Mockito.verify
import org.mockito.Mockito.never
import org.mockito.ArgumentCaptor
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.Statement
import java.time.OffsetDateTime
import java.util.*

class ApiKeyServiceTest {

    private lateinit var storageResolver: StorageResolver
    private lateinit var idGenerationService: HazelcastIdGenerationService
    private lateinit var auditingManager: AuditingManager
    private lateinit var service: ApiKeyService
    private lateinit var mockHds: HikariDataSource
    private lateinit var mockConnection: Connection
    private lateinit var mockPs: PreparedStatement
    private lateinit var mockRs: ResultSet
    private lateinit var mockStatement: Statement

    @Before
    fun setUp() {
        TestSecurityUtils.setupSecurityContext()
        storageResolver = Mockito.mock(StorageResolver::class.java)
        idGenerationService = Mockito.mock(HazelcastIdGenerationService::class.java)
        auditingManager = Mockito.mock(AuditingManager::class.java)
        mockHds = Mockito.mock(HikariDataSource::class.java)
        mockConnection = Mockito.mock(Connection::class.java)
        mockPs = Mockito.mock(PreparedStatement::class.java)
        mockRs = Mockito.mock(ResultSet::class.java)
        mockStatement = Mockito.mock(Statement::class.java)

        `when`(storageResolver.getPlatformStorage()).thenReturn(mockHds)
        `when`(mockHds.connection).thenReturn(mockConnection)
        `when`(mockConnection.createStatement()).thenReturn(mockStatement)
        `when`(mockConnection.prepareStatement(kAnyString())).thenReturn(mockPs)
        val erasure = Mockito.mock(PreparedStatement::class.java)
        val erasureRows = Mockito.mock(ResultSet::class.java)
        `when`(erasureRows.next()).thenReturn(true)
        `when`(erasure.executeQuery()).thenReturn(erasureRows)
        `when`(mockConnection.prepareStatement(Mockito.argThat { sql: String -> sql.contains("AS erased") || sql.contains(
            "pg_advisory_xact_lock") })).thenReturn(erasure)
        `when`(mockPs.executeQuery()).thenReturn(mockRs)
        `when`(mockPs.executeUpdate()).thenReturn(1)
        `when`(mockConnection.autoCommit).thenReturn(false)

        service = ApiKeyService(storageResolver, idGenerationService, auditingManager)
    }

    @After
    fun tearDown() {
        TestSecurityUtils.clearSecurityContext()
    }

    @Test
    fun testServiceConstructsSuccessfully() {
        assertNotNull(service)
    }

    // --- createApiKey tests ---

    @Test
    fun testCreateApiKeyReturnsResponse() {
        val studyId = UUID.randomUUID()
        val keyId = UUID.randomUUID()
        `when`(idGenerationService.getNextId()).thenReturn(keyId)

        val request = ApiKeyCreateRequest(
            name = "Test Key",
            scope = ApiKeyScope.READ_ONLY,
            expiresInDays = 90
        )

        val result = service.createApiKey(studyId, "user-1", request)

        assertNotNull(result)
        assertEquals(keyId, result.keyId)
        assertTrue(result.rawKey.startsWith("ck_"))
        assertEquals("Test Key", result.info.name)
        assertEquals(ApiKeyScope.READ_ONLY, result.info.scope)
        assertEquals(studyId, result.info.studyId)
    }

    @Test
    fun testCreateApiKeyWithWriteScope() {
        val keyId = UUID.randomUUID()
        `when`(idGenerationService.getNextId()).thenReturn(keyId)

        val request = ApiKeyCreateRequest(
            name = "Write Key",
            scope = ApiKeyScope.WRITE,
            expiresInDays = 30
        )

        val result = service.createApiKey(UUID.randomUUID(), "admin", request)

        assertEquals(ApiKeyScope.WRITE, result.info.scope)
    }

    @Test
    fun testCreateApiKeyWithAdminScope() {
        val keyId = UUID.randomUUID()
        `when`(idGenerationService.getNextId()).thenReturn(keyId)

        val request = ApiKeyCreateRequest(
            name = "Admin Key",
            scope = ApiKeyScope.ADMIN,
            expiresInDays = 30
        )

        val result = service.createApiKey(UUID.randomUUID(), "superadmin", request)

        assertEquals(ApiKeyScope.ADMIN, result.info.scope)
    }

    @Test
    fun testCreateApiKeyGeneratesUniqueKeys() {
        `when`(idGenerationService.getNextId())
            .thenReturn(UUID.randomUUID())
            .thenReturn(UUID.randomUUID())

        val request = ApiKeyCreateRequest(name = "Key", scope = ApiKeyScope.READ_ONLY)

        val result1 = service.createApiKey(UUID.randomUUID(), "user", request)
        val result2 = service.createApiKey(UUID.randomUUID(), "user", request)

        assertNotEquals(result1.rawKey, result2.rawKey)
        assertNotEquals(result1.keyId, result2.keyId)
    }

    @Test
    fun testCreateApiKeyPrefixMatchesRawKey() {
        `when`(idGenerationService.getNextId()).thenReturn(UUID.randomUUID())

        val request = ApiKeyCreateRequest(name = "Key", scope = ApiKeyScope.READ_ONLY)
        val result = service.createApiKey(UUID.randomUUID(), "user", request)

        // Prefix should be first 8 chars of the raw part (after "ck_XXXXXXXX_")
        val prefix = result.info.prefix
        assertNotNull(prefix)
        assertEquals(8, prefix.length)
    }

    @Test
    fun testCreateApiKeyExpiresAtIsFuture() {
        `when`(idGenerationService.getNextId()).thenReturn(UUID.randomUUID())

        val request = ApiKeyCreateRequest(name = "Key", scope = ApiKeyScope.READ_ONLY, expiresInDays = 90)
        val result = service.createApiKey(UUID.randomUUID(), "user", request)

        assertTrue(result.info.expiresAt.isAfter(OffsetDateTime.now()))
    }

    // --- listApiKeys tests ---

    @Test
    fun testListApiKeysReturnsEmptyList() {
        `when`(mockRs.next()).thenReturn(false)

        val result = service.listApiKeys(UUID.randomUUID())

        assertTrue(result.isEmpty())
    }

    @Test
    fun testListApiKeysSetsStudyIdParameter() {
        val studyId = UUID.randomUUID()
        `when`(mockRs.next()).thenReturn(false)

        service.listApiKeys(studyId)

        verify(mockPs).setObject(1, studyId)
    }

    // --- revokeApiKey tests ---

    @Test
    fun testRevokeApiKeySucceeds() {
        val studyId = UUID.randomUUID()
        val keyId = UUID.randomUUID()

        service.revokeApiKey(studyId, keyId, "user-1")

        // Verify the revocation SQL was executed
        verify(mockPs).executeUpdate()
    }

    @Test
    fun testRevokeApiKeyThrowsWhenNotFound() {
        `when`(mockPs.executeUpdate()).thenReturn(0)

        assertThrows(IllegalStateException::class.java) {
            service.revokeApiKey(UUID.randomUUID(), UUID.randomUUID(), "user-1")
        }
    }

    // --- rotateApiKey tests ---

    @Test
    fun rotatingAMobileKeyRejectsBeforeRevocationOrReplacement() {
        val studyId = UUID.randomUUID()
        val keyId = UUID.randomUUID()
        `when`(mockRs.next()).thenReturn(true)
        `when`(mockRs.getString("participant_id")).thenReturn("participant-1")
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            service.rotateApiKey(studyId, keyId, "user-1")
        }
        verify(mockPs, never()).executeUpdate()
        Mockito.verifyNoInteractions(idGenerationService)
    }

    @Test
    fun testRotateApiKeyThrowsWhenKeyNotFound() {
        // listApiKeys returns empty
        `when`(mockRs.next()).thenReturn(false)

        assertThrows(IllegalArgumentException::class.java) {
            service.rotateApiKey(UUID.randomUUID(), UUID.randomUUID(), "user-1")
        }
    }

    // --- authenticateApiKey tests ---

    @Test
    fun testAuthenticateApiKeyReturnsNullWhenNotFound() {
        `when`(mockRs.next()).thenReturn(false)

        val result = service.authenticateApiKey("ck_invalid_key")

        assertNull(result)
    }

    @Test
    fun testAuthenticateApiKeyUpdatesUsageOnSuccess() {
        val keyId = UUID.randomUUID()
        val studyId = UUID.randomUUID()
        val now = OffsetDateTime.now()

        `when`(mockRs.next()).thenReturn(true)
        `when`(mockRs.getObject("key_id", UUID::class.java)).thenReturn(keyId)
        `when`(mockRs.getObject("study_id", UUID::class.java)).thenReturn(studyId)
        `when`(mockRs.getString("key_prefix")).thenReturn("abcdefgh")
        `when`(mockRs.getString("name")).thenReturn("Test Key")
        `when`(mockRs.getString("scope")).thenReturn(ApiKeyScope.READ_ONLY.name)
        `when`(mockRs.getObject("created_at", OffsetDateTime::class.java)).thenReturn(now)
        `when`(mockRs.getObject("expires_at", OffsetDateTime::class.java)).thenReturn(now.plusDays(90))
        `when`(mockRs.getObject("last_used_at", OffsetDateTime::class.java)).thenReturn(null)
        `when`(mockRs.getLong("usage_count")).thenReturn(0L)
        `when`(mockRs.getString("created_by")).thenReturn("key-creator")

        val result = service.authenticateApiKey("ck_test_rawkey")

        assertNotNull(result)
        assertEquals(keyId, result!!.keyId)
        // The filter caps the key at its creator's current study access, so the lookup must carry who that is.
        assertEquals("key-creator", result.createdBy)
    }

    @Test
    fun withdrawalAuthenticationRejectsSupersededMobileCredentialsInSql() {
        `when`(mockRs.next()).thenReturn(false)
        val sql = ArgumentCaptor.forClass(String::class.java)

        assertNull(service.authenticateWithdrawalApiKey("ck_withdrawal_retry", UUID.randomUUID()))

        verify(mockConnection).prepareStatement(sql.capture())
        assertTrue(sql.value.contains("participant_id IS NOT NULL"))
        assertTrue(sql.value.contains("random_device_id IS NOT NULL"))
        assertTrue(sql.value.contains("mobile_withdrawal_requests"))
        assertTrue(sql.value.contains("request_id = ?"))
        assertTrue(sql.value.contains("candidate.revoked = false"))
        assertTrue(sql.value.contains("NOT EXISTS"))
        assertTrue(sql.value.contains("active.revoked = false"))
    }

    @Test
    fun firstWithdrawalClaimsParticipantInsideTheReceiptTransaction() {
        val studyId = UUID.randomUUID()
        val participantId = "participant-claim"
        val randomDeviceId = UUID.randomUUID()
        val keyId = UUID.randomUUID()
        val requestId = UUID.randomUUID()
        `when`(mockConnection.autoCommit).thenReturn(false)
        `when`(mockRs.next()).thenReturn(true, false, true)
        `when`(mockRs.getBoolean("revoked")).thenReturn(false)
        `when`(mockRs.getString("participation_status")).thenReturn("ENROLLED")
        // The database clocks agree with this process, so the claim records no capture clock dispute.
        val now = OffsetDateTime.now()
        `when`(mockRs.getObject(1, OffsetDateTime::class.java)).thenReturn(now)
        `when`(mockRs.getObject(2, OffsetDateTime::class.java)).thenReturn(now)

        val intent = service.bindWithdrawalIntent(mockConnection, studyId, participantId, randomDeviceId, keyId, requestId)

        assertFalse(intent.alreadyWithdrawn)
        val sql = ArgumentCaptor.forClass(String::class.java)
        verify(mockConnection, Mockito.atLeastOnce()).prepareStatement(sql.capture())
        val statements = sql.allValues.filterNot { it.contains("current_setting(") || it.contains("set_config(") }
        assertTrue(statements[0].contains("pg_advisory_xact_lock"))
        assertTrue(statements[0].contains("|| ':' ||"))
        assertTrue(statements[1].contains("FROM api_keys"))
        assertTrue(statements[2].contains("mobile_withdrawal_requests"))
        assertTrue(statements[3].contains("FROM data_deletion_operations"))
        assertTrue(statements[4].contains("FROM mobile_withdrawal_requests"))
        assertTrue(statements[5].contains("FROM study_participants"))
        assertTrue(statements[6].contains("INSERT INTO mobile_withdrawal_requests"))
        assertEquals("SELECT clock_timestamp()", statements[7])
        assertTrue(statements[8].contains("SET participation_status = 'NOT_ENROLLED'"))
        assertTrue(statements[9].contains("SET revoked = true"))
    }

    @Test
    fun losingWithdrawalPersistsReplayReceiptWithoutClaimingAnotherPurge() {
        val studyId = UUID.randomUUID()
        val participantId = "participant-loser"
        val randomDeviceId = UUID.randomUUID()
        val keyId = UUID.randomUUID()
        val requestId = UUID.randomUUID()
        `when`(mockConnection.autoCommit).thenReturn(false)
        `when`(mockRs.next()).thenReturn(true, false, true)
        `when`(mockRs.getBoolean("revoked")).thenReturn(false)
        `when`(mockRs.getString("participation_status")).thenReturn("NOT_ENROLLED")
        `when`(mockRs.getBoolean(1)).thenReturn(true) // Existing durable erasure, not status alone.

        val intent = service.bindWithdrawalIntent(mockConnection, studyId, participantId, randomDeviceId, keyId, requestId)

        assertTrue(intent.alreadyWithdrawn)
        val sql = ArgumentCaptor.forClass(String::class.java)
        verify(mockConnection, Mockito.atLeastOnce()).prepareStatement(sql.capture())
        assertTrue(sql.allValues.none { it.contains("SET participation_status = 'NOT_ENROLLED'") })
        assertTrue(sql.allValues.last().contains("SET revoked = true"))
    }

    @Test
    fun exactWithdrawalReceiptReplaySkipsStatusSnapshotAndReturnsOriginalOwnership() {
        val studyId = UUID.randomUUID()
        val participantId = "participant-replay"
        val randomDeviceId = UUID.randomUUID()
        val keyId = UUID.randomUUID()
        val requestId = UUID.randomUUID()
        `when`(mockConnection.autoCommit).thenReturn(false)
        `when`(mockRs.next()).thenReturn(true, true)
        `when`(mockRs.getBoolean("revoked")).thenReturn(true)
        `when`(mockRs.getObject("request_id", UUID::class.java)).thenReturn(requestId)
        `when`(mockRs.getObject("study_id", UUID::class.java)).thenReturn(studyId)
        `when`(mockRs.getString("participant_id")).thenReturn(participantId)
        `when`(mockRs.getObject("random_device_id", UUID::class.java)).thenReturn(randomDeviceId)
        `when`(mockRs.getBoolean("already_withdrawn")).thenReturn(false)

        val intent = service.bindWithdrawalIntent(mockConnection, studyId, participantId, randomDeviceId, keyId, requestId)

        assertFalse(intent.alreadyWithdrawn)
        val sql = ArgumentCaptor.forClass(String::class.java)
        verify(mockConnection, Mockito.times(4)).prepareStatement(sql.capture())
        assertTrue(sql.allValues.none { it.contains("FROM study_participants") })
        assertTrue(sql.allValues.last().contains("SET revoked = true"))
    }

    // --- Key format tests ---

    @Test
    fun testCreateApiKeyRawKeyHasExpectedFormat() {
        `when`(idGenerationService.getNextId()).thenReturn(UUID.randomUUID())

        val request = ApiKeyCreateRequest(name = "Format Test", scope = ApiKeyScope.READ_ONLY)
        val result = service.createApiKey(UUID.randomUUID(), "user", request)

        // Raw key format: "ck_<8-char-prefix>_<32-char-random>"
        assertTrue(result.rawKey.startsWith("ck_"))
        val parts = result.rawKey.split("_")
        assertEquals(3, parts.size)
        assertEquals("ck", parts[0])
        assertEquals(8, parts[1].length)
    }

    @Test
    fun testCreateApiKeyDefaultExpiration() {
        `when`(idGenerationService.getNextId()).thenReturn(UUID.randomUUID())

        val request = ApiKeyCreateRequest(name = "Default Exp", scope = ApiKeyScope.READ_ONLY)
        val result = service.createApiKey(UUID.randomUUID(), "user", request)

        // Default 90 days
        val expectedMinExpiry = OffsetDateTime.now().plusDays(89)
        assertTrue(result.info.expiresAt.isAfter(expectedMinExpiry))
    }

    @Test
    fun testCreateApiKeyRejectsBlankNameAtServiceLayer() {
        assertThrows(IllegalArgumentException::class.java) {
            service.createApiKey(
                UUID.randomUUID(),
                "user",
                ApiKeyCreateRequest(name = " ", scope = ApiKeyScope.READ_ONLY)
            )
        }
    }

    @Test
    fun testCreateApiKeyRejectsOversizedNameAtServiceLayer() {
        assertThrows(IllegalArgumentException::class.java) {
            service.createApiKey(
                UUID.randomUUID(),
                "user",
                ApiKeyCreateRequest(name = "x".repeat(256), scope = ApiKeyScope.READ_ONLY)
            )
        }
    }

    @Test
    fun testCreateApiKeyRejectsNonPositiveExpirationAtServiceLayer() {
        assertThrows(IllegalArgumentException::class.java) {
            service.createApiKey(
                UUID.randomUUID(),
                "user",
                ApiKeyCreateRequest(name = "Key", scope = ApiKeyScope.READ_ONLY, expiresInDays = 0)
            )
        }
    }

    @Test
    fun testCreateApiKeyRejectsWriteExpirationOverNinetyDays() {
        assertThrows(IllegalArgumentException::class.java) {
            service.createApiKey(
                UUID.randomUUID(),
                "user",
                ApiKeyCreateRequest(name = "Write Key", scope = ApiKeyScope.WRITE, expiresInDays = 91)
            )
        }
    }

    @Test
    fun testCreateApiKeyRejectsAdminExpirationOverThirtyDays() {
        assertThrows(IllegalArgumentException::class.java) {
            service.createApiKey(
                UUID.randomUUID(),
                "user",
                ApiKeyCreateRequest(name = "Admin Key", scope = ApiKeyScope.ADMIN, expiresInDays = 31)
            )
        }
    }

    @Test
    fun installedMobileKeyRejectsExpirationOverOneYear() {
        val proposed = "ck_01234567_0123456789ABCDEFGHIJKLMNOPQRSTUV"
        assertThrows(IllegalArgumentException::class.java) {
            service.installMobileApiKey(
                studyId = UUID.randomUUID(),
                participantId = "participant-1",
                randomDeviceId = UUID.randomUUID(),
                enrollmentAttemptId = UUID.randomUUID(),
                proposedApiKey = proposed,
                expiresInDays = 366,
            )
        }
    }

    @Test
    fun proposedMobileKeyMustUseTheCompatibleHighEntropyFormat() {
        assertTrue(ApiKeyService.isValidProposedMobileApiKey("ck_01234567_0123456789ABCDEFGHIJKLMNOPQRSTUV"))
        assertTrue(!ApiKeyService.isValidProposedMobileApiKey("ck_76543210_0123456789ABCDEFGHIJKLMNOPQRSTUV"))
        assertTrue(!ApiKeyService.isValidProposedMobileApiKey("ck_01234567_short"))
        assertTrue(!ApiKeyService.isValidProposedMobileApiKey("ck_01234567_0123456789ABCDEFGHIJKLMNOPQRSTU-"))
    }

    @Test
    fun proposedMobileKeyIsReturnedExactlyButNeverPersistedInPlaintext() {
        val studyId = UUID.randomUUID()
        val randomDeviceId = UUID.randomUUID()
        val attemptId = UUID.randomUUID()
        val keyId = UUID.randomUUID()
        val proposed = "ck_01234567_0123456789ABCDEFGHIJKLMNOPQRSTUV"
        `when`(idGenerationService.getNextId()).thenReturn(keyId)
        `when`(mockRs.next()).thenReturn(true, false)
        `when`(mockRs.getBoolean(1)).thenReturn(true)

        val result = service.installMobileApiKey(studyId, "participant-1", randomDeviceId, attemptId, proposed)

        assertEquals(proposed, result.rawKey)
        assertEquals(keyId, result.keyId)
        verify(mockPs, never()).setString(Mockito.anyInt(), Mockito.eq(proposed))
    }

    @Test
    fun lostResponseReplayReturnsTheAlreadyInstalledProposedKeyWithoutRotatingIt() {
        val studyId = UUID.randomUUID()
        val randomDeviceId = UUID.randomUUID()
        val attemptId = UUID.randomUUID()
        val keyId = UUID.randomUUID()
        val proposed = "ck_01234567_0123456789ABCDEFGHIJKLMNOPQRSTUV"
        stubExistingMobileKey(
            studyId,
            "participant-1",
            randomDeviceId,
            keyId,
            checkNotNull(ApiKeyService.proposedMobileApiKeyHash(proposed)),
        )
        `when`(mockRs.next()).thenReturn(true, true)
        `when`(mockRs.getBoolean(1)).thenReturn(true)

        val result = service.installMobileApiKey(studyId, "participant-1", randomDeviceId, attemptId, proposed)

        assertEquals(keyId, result.keyId)
        assertEquals(proposed, result.rawKey)
        verify(mockPs, never()).executeUpdate()
        verify(idGenerationService, never()).getNextId()
    }

    @Test
    fun freshInvitationCanReplaceAnOrphanedKeyForTheSameDevice() {
        val studyId = UUID.randomUUID()
        val randomDeviceId = UUID.randomUUID()
        val attemptId = UUID.randomUUID()
        val replacementKeyId = UUID.randomUUID()
        val proposed = "ck_01234567_0123456789ABCDEFGHIJKLMNOPQRSTUV"
        stubExistingMobileKey(
            studyId,
            "participant-1",
            randomDeviceId,
            UUID.randomUUID(),
            "f".repeat(64),
        )
        `when`(mockRs.next()).thenReturn(true, true)
        // The attempt is authorized; the proposed key material was never used before.
        `when`(mockRs.getBoolean(1)).thenReturn(true, false)
        `when`(idGenerationService.getNextId()).thenReturn(replacementKeyId)

        val result = service.installMobileApiKey(studyId, "participant-1", randomDeviceId, attemptId, proposed)

        assertEquals(replacementKeyId, result.keyId)
        assertEquals(proposed, result.rawKey)
        verify(mockPs, Mockito.times(2)).executeUpdate()
        verify(mockPs, never()).setString(Mockito.anyInt(), Mockito.eq(proposed))
    }

    @Test
    fun supersededEnrollmentAttemptCannotInstallItsProposedKey() {
        val proposed = "ck_01234567_0123456789ABCDEFGHIJKLMNOPQRSTUV"
        `when`(mockRs.next()).thenReturn(true)
        `when`(mockRs.getBoolean(1)).thenReturn(false)

        try {
            service.installMobileApiKey(
                UUID.randomUUID(),
                "participant-1",
                UUID.randomUUID(),
                UUID.randomUUID(),
                proposed,
            )
            throw AssertionError("Expected the superseded attempt to be rejected")
        } catch (_: InvalidEnrollmentAttemptException) {
            // Expected: the receipt is no longer active at key-install time.
        }

        verify(mockPs, never()).executeUpdate()
        verify(mockPs, never()).setString(Mockito.anyInt(), Mockito.eq(proposed))
    }

    private fun stubExistingMobileKey(
        studyId: UUID,
        participantId: String,
        randomDeviceId: UUID,
        keyId: UUID,
        keyHash: String,
    ) {
        val now = OffsetDateTime.now()
        `when`(mockRs.getString("key_hash")).thenReturn(keyHash)
        `when`(mockRs.getObject("key_id", UUID::class.java)).thenReturn(keyId)
        `when`(mockRs.getObject("study_id", UUID::class.java)).thenReturn(studyId)
        `when`(mockRs.getString("key_prefix")).thenReturn("01234567")
        `when`(mockRs.getString("name")).thenReturn("device-${randomDeviceId.toString().take(8)}")
        `when`(mockRs.getString("scope")).thenReturn(ApiKeyScope.WRITE.name)
        `when`(mockRs.getObject("created_at", OffsetDateTime::class.java)).thenReturn(now)
        `when`(mockRs.getObject("expires_at", OffsetDateTime::class.java)).thenReturn(now.plusDays(365))
        `when`(mockRs.getObject("last_used_at", OffsetDateTime::class.java)).thenReturn(null)
        `when`(mockRs.getLong("usage_count")).thenReturn(0L)
        `when`(mockRs.getString("participant_id")).thenReturn(participantId)
        `when`(mockRs.getObject("random_device_id", UUID::class.java)).thenReturn(randomDeviceId)
    }

    // Regression: nothing renews a device key, so its fixed 365-day expiry stopped every
    // upload on day 366. A successful lookup slides only device-bound keys forward.
    @Test
    fun successfulLookupSlidesOnlyDeviceBoundKeyExpiry() {
        `when`(mockRs.next()).thenReturn(false)
        val sql = ArgumentCaptor.forClass(String::class.java)

        service.authenticateApiKey("ck_device_key")

        verify(mockConnection, Mockito.atLeastOnce()).prepareStatement(sql.capture())
        val normalized = sql.allValues.single { it.contains("UPDATE api_keys") }.replace(Regex("\\s+"), " ")
        assertTrue(
            normalized.contains(
                "expires_at = CASE WHEN participant_id IS NOT NULL AND random_device_id IS NOT NULL AND EXISTS ( " +
                    "SELECT 1 FROM study_participants sp WHERE sp.study_id = api_keys.study_id " +
                    "AND sp.participant_id = api_keys.participant_id " +
                    "AND sp.participation_status IN ('ENROLLED', 'PAUSED') ) AND NOT chronicle_has_participant_erasure( " +
                    "api_keys.study_id, api_keys.participant_id )",
            ),
        )
        // A later expiry already on the key is kept.
        assertTrue(normalized.contains("THEN GREATEST(expires_at, now() + interval '365 days') ELSE expires_at END"))
    }
}
