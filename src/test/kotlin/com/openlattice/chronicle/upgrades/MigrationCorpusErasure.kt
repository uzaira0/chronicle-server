package com.openlattice.chronicle.upgrades

import com.openlattice.chronicle.contract.seedCandidate

import com.geekbeast.mappers.mappers.ObjectMappers
import com.openlattice.chronicle.auditing.AuditEventType
import com.openlattice.chronicle.auditing.AuditableEvent
import com.openlattice.chronicle.auditing.AuditingManager
import com.openlattice.chronicle.auditing.AuditObservation
import com.openlattice.chronicle.data.ParticipationStatus
import com.openlattice.chronicle.controllers.TestSecurityUtils
import com.openlattice.chronicle.ids.HazelcastIdGenerationService
import com.openlattice.chronicle.services.apikeys.ApiKeyService
import com.openlattice.chronicle.services.delete.DataDeletionMode
import com.openlattice.chronicle.services.delete.DataDeletionOrchestrator
import com.openlattice.chronicle.services.delete.quarantineStudy
import com.openlattice.chronicle.services.delete.MobileSelfWithdrawalResult
import com.openlattice.chronicle.services.delete.ParticipantPurgeService
import com.openlattice.chronicle.storage.rls.RLSRequestContext
import com.openlattice.chronicle.study.StudySettingType
import com.openlattice.chronicle.study.StudySettings
import com.openlattice.chronicle.study.WithdrawalMode
import java.sql.Connection
import java.sql.SQLException
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.mockito.Mockito

internal fun readStudyParticipants(rows: java.sql.ResultSet): Set<Pair<UUID, String>> = buildSet {
    while (rows.next()) {
        add(rows.getObject("study_id", UUID::class.java) to rows.getString("participant_id"))
    }
}

internal fun createParticipantPurgeService(auditingManager: AuditingManager): ParticipantPurgeService {
    val apiKeyService = ApiKeyService(
        storageResolver,
        Mockito.mock(HazelcastIdGenerationService::class.java),
        auditingManager,
    )
    return ParticipantPurgeService(
        storageResolver,
        DataDeletionOrchestrator(storageResolver, auditingManager),
        apiKeyService,
        auditingManager,
    )
}

internal fun seedConcurrentWithdrawalFixture(fixture: ConcurrentWithdrawalFixture,
    withdrawalMode: com.openlattice.chronicle.study.WithdrawalMode? = com.openlattice.chronicle.study.WithdrawalMode.ERASE) {
    getConnection().use { connection ->
        executeSingleUpdate(connection, "INSERT INTO studies (study_id, title) VALUES (?, ?)") { statement ->
            statement.setObject(1, fixture.studyId)
            statement.setString(2, "concurrent-withdrawal-${fixture.studyId}")
        }
        withdrawalMode?.let { mode ->
            executeSingleUpdate(connection, "UPDATE studies SET settings = ?::jsonb WHERE study_id = ?") { statement ->
                statement.setString(1, ObjectMappers.getJsonMapper().writeValueAsString(
                    StudySettings(mapOf(StudySettingType.Withdrawal to com.openlattice.chronicle.study.StudyWithdrawalSetting(mode)))))
                statement.setObject(2, fixture.studyId)
            }
        }
        executeSingleUpdate(
            connection,
            """
            INSERT INTO study_participants (study_id, participant_id, candidate_id, participation_status)
            VALUES (?, ?, ?, 'ENROLLED')
            """.trimIndent(),
        ) { statement ->
            statement.setObject(1, fixture.studyId)
            statement.setString(2, fixture.participantId)
            statement.setObject(3, seedCandidate(connection))
        }
        fixture.devices.forEachIndexed { index, device ->
            executeSingleUpdate(
                connection,
                """
                INSERT INTO api_keys (
                    key_id, study_id, key_hash, key_prefix, name, scope, created_by,
                    expires_at, revoked, participant_id, random_device_id
                ) VALUES (?, ?, ?, ?, ?, 'WRITE', 'migration-test',
                          now() + interval '1 day', false, ?, ?)
                """.trimIndent(),
            ) { statement ->
                statement.setObject(1, device.keyId)
                statement.setObject(2, fixture.studyId)
                statement.setString(3, device.keyId.toString().replace("-", "").repeat(2))
                statement.setString(4, "device-$index")
                statement.setString(5, "withdrawal-device-$index")
                statement.setString(6, fixture.participantId)
                statement.setObject(7, device.randomDeviceId)
            }
        }
    }
}

internal fun assertStudyWithdrawalPolicy(mode: WithdrawalMode?) {
    val fixture = ConcurrentWithdrawalFixture()
    val erase = mode == WithdrawalMode.ERASE
    TestSecurityUtils.setupSecurityContext()
    try {
        seedConcurrentWithdrawalFixture(fixture, mode)
        val audit = Mockito.mock(AuditingManager::class.java)
        val service = createParticipantPurgeService(audit)
        val device = fixture.devices.first()
        val result = service.executeSelfWithdrawal(fixture.studyId, fixture.participantId,
            device.randomDeviceId, device.keyId, device.requestId)
        assertFalse(result.alreadyWithdrawn)
        if (erase) assertNotNull("ERASE withdrawal creates an operation", result.deletionOperationId)
        else assertNull("KEEP_PRIOR_DATA withdrawal creates no operation", result.deletionOperationId)
        assertEquals(result, service.executeSelfWithdrawal(fixture.studyId, fixture.participantId,
            device.randomDeviceId, device.keyId, device.requestId))
        assertEquals(if (erase) 1L else 0L, sweepCount(fixture, "data_deletion_operations"))
        assertEquals(1L, sweepCount(fixture, "mobile_withdrawal_requests"))
        assertFalse("Withdrawal revokes the device credential",
            apiKeys().listApiKeys(fixture.studyId).any { it.keyId == device.keyId })
        assertWithdrawalPriorDataVisibility(fixture, erase)
        result.deletionOperationId?.let {
            processDeletion(DataDeletionOrchestrator(storageResolver, audit), it)
        }
        asDeviceApplication(fixture, device.keyId) { resolver ->
            val enrollment = com.openlattice.chronicle.services.enrollment.EnrollmentService(resolver,
                Mockito.mock(HazelcastIdGenerationService::class.java),
                Mockito.mock(com.openlattice.chronicle.services.candidates.CandidateManager::class.java))
            val participant = enrollment.getStudyParticipants(fixture.studyId).single()
            assertEquals(fixture.participantId, participant.participantId)
            assertEquals(com.openlattice.chronicle.data.ParticipationStatus.NOT_ENROLLED, participant.participationStatus)
            assertNotNull(participant.withdrawnAt)
        }
        assertWithdrawalAudits(audit, fixture, result)
    } finally {
        cleanupConcurrentWithdrawalFixture(fixture)
        TestSecurityUtils.clearSecurityContext()
    }
}

internal fun assertWithdrawalPriorDataVisibility(fixture: ConcurrentWithdrawalFixture, erase: Boolean) {
    getConnection().use { connection ->
        connection.prepareStatement("SELECT chronicle_participant_data_visible(?, ?)").use { statement ->
            statement.setObject(1, fixture.studyId)
            statement.setString(2, fixture.participantId)
            statement.executeQuery().use { rows ->
                assertTrue(rows.next())
                assertEquals("Only ERASE withdrawal quarantines prior data", !erase, rows.getBoolean(1))
            }
        }
        assertThrows(SQLException::class.java) {
            executeSingleUpdate(
                connection,
                "UPDATE study_participants SET participation_status = ? WHERE study_id = ?",
            ) {
                it.setString(1, ParticipationStatus.ENROLLED.name)
                it.setObject(2, fixture.studyId)
            }
        }
    }
}

internal fun assertWithdrawalAudits(
    audit: AuditingManager, fixture: ConcurrentWithdrawalFixture, result: MobileSelfWithdrawalResult,
) {
    val erase = result.deletionOperationId != null
    val expectedMode = if (erase) DataDeletionMode.WITHDRAW_AND_ERASE.name else WithdrawalMode.KEEP_PRIOR_DATA.name
    val recorded = Mockito.mockingDetails(audit).invocations.flatMap { invocation ->
        when (val argument = invocation.arguments.lastOrNull()) {
            is AuditObservation -> argument.events
            is List<*> -> argument.filterIsInstance<AuditableEvent>()
            else -> emptyList()
        }
    }
    assertTrue(recorded.any { it.eventType == AuditEventType.UPDATE_PARTICIPATION_STATUS && it.study == fixture.studyId })
    assertTrue(recorded.any { it.study == fixture.studyId && it.data["mode"] == expectedMode &&
        (erase || ("operationId" !in it.data && it.description.contains("without erasure"))) })
}

internal fun cleanupConcurrentWithdrawalFixture(fixture: ConcurrentWithdrawalFixture) {
    getConnection().use { connection ->
        executeSingleUpdate(connection, "DELETE FROM data_deletion_audit_outbox WHERE study_id = ?", expected = null) {
            it.setObject(1, fixture.studyId)
        }
        executeSingleUpdate(
            connection,
            "DELETE FROM data_deletion_operations WHERE study_id = ?",
            expected = null,
        ) { it.setObject(1, fixture.studyId) }
        executeSingleUpdate(
            connection,
            "DELETE FROM mobile_withdrawal_requests WHERE study_id = ?",
            expected = null,
        ) { it.setObject(1, fixture.studyId) }
        executeSingleUpdate(connection, "DELETE FROM api_keys WHERE study_id = ?", expected = null) {
            it.setObject(1, fixture.studyId)
        }
        executeSingleUpdate(connection, "DELETE FROM study_participants WHERE study_id = ?", expected = null) {
            it.setObject(1, fixture.studyId)
        }
        studyFixture.deleteStudyRow(fixture.studyId)
    }
}

internal data class ConcurrentWithdrawalFixture(
    val studyId: UUID = UUID.randomUUID(),
    val participantId: String = "concurrent-withdrawal-${UUID.randomUUID()}",
    val devices: List<ConcurrentWithdrawalDevice> = List(2) {
        ConcurrentWithdrawalDevice(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID())
    },
)

internal data class ConcurrentWithdrawalDevice(
    val randomDeviceId: UUID,
    val keyId: UUID,
    val requestId: UUID,
)

internal fun seedErasureRetentionFixture(fixture: ErasureRetentionFixture) {
    getConnection().use { connection ->
        seedErasureRetentionSubject(connection, fixture)
        seedErasureRetentionCredentials(connection, fixture)
        seedErasureRetentionEvidence(connection, fixture)
    }
}

internal fun seedErasureRetentionSubject(connection: Connection, fixture: ErasureRetentionFixture) {
    executeSingleUpdate(connection, "INSERT INTO studies (study_id, title) VALUES (?, ?)") { statement ->
        statement.setObject(1, fixture.studyId)
        statement.setString(2, "withdrawal-retention-${fixture.studyId}")
    }
    executeSingleUpdate(
        connection,
        """
        INSERT INTO study_participants (study_id, participant_id, candidate_id, participation_status)
        VALUES (?, ?, ?, 'ENROLLED')
        """.trimIndent(),
    ) { statement ->
        statement.setObject(1, fixture.studyId)
        statement.setString(2, fixture.participantId)
        statement.setObject(3, seedCandidate(connection))
    }
}

internal fun seedErasureRetentionCredentials(connection: Connection, fixture: ErasureRetentionFixture) {
    executeSingleUpdate(
        connection,
        """
        INSERT INTO participant_form_access_codes (
            access_code_id, token_hash, study_id, participant_id, form_kind,
            issuer_type, issued_by, expires_at
        ) VALUES (?, ?, ?, ?, 'ENROLLMENT', 'RESEARCHER', 'migration-test', now() + interval '1 day')
        """.trimIndent(),
    ) { statement ->
        statement.setObject(1, fixture.accessCodeId)
        statement.setBytes(2, UUID.randomUUID().toString().toByteArray())
        statement.setObject(3, fixture.studyId)
        statement.setString(4, fixture.participantId)
    }
    executeSingleUpdate(
        connection,
        """
        INSERT INTO api_keys (
            key_id, study_id, key_hash, key_prefix, name, scope, created_by,
            expires_at, revoked, participant_id, random_device_id
        ) VALUES (?, ?, ?, ?, 'withdrawal-retention', 'WRITE', 'migration-test',
                  now() + interval '1 day', true, ?, ?)
        """.trimIndent(),
    ) { statement ->
        statement.setObject(1, fixture.apiKeyId)
        statement.setObject(2, fixture.studyId)
        statement.setString(3, UUID.randomUUID().toString().replace("-", "").repeat(2))
        statement.setString(4, "ck_test_")
        statement.setString(5, fixture.participantId)
        statement.setObject(6, fixture.randomDeviceId)
    }
}

internal fun seedErasureRetentionEvidence(connection: Connection, fixture: ErasureRetentionFixture) {
    executeSingleUpdate(
        connection,
        """
        INSERT INTO mobile_withdrawal_requests (
            request_id, api_key_id, study_id, participant_id, random_device_id, already_withdrawn
        ) VALUES (?, ?, ?, ?, ?, false)
        """.trimIndent(),
    ) { statement ->
        statement.setObject(1, fixture.withdrawalRequestId)
        statement.setObject(2, fixture.apiKeyId)
        statement.setObject(3, fixture.studyId)
        statement.setString(4, fixture.participantId)
        statement.setObject(5, fixture.randomDeviceId)
    }
    executeSingleUpdate(
        connection,
        """
        INSERT INTO participant_collection_acknowledgment (
            id, platform, build, study_id, participant_id, source_random_device_id, acknowledged_modules,
            acknowledged_at, settings_version, disclosure_version, manifest_digest,
            evidence_access_code_id, evidence_api_key_id, decision_seq
        ) VALUES (?, 'android', 'research', ?, ?, ?, '[]'::jsonb, now(), 1, 'v1', ?, ?, ?, 1)
        """.trimIndent(),
    ) { statement ->
        statement.setObject(1, fixture.acknowledgmentId)
        statement.setObject(2, fixture.studyId)
        statement.setString(3, fixture.participantId)
        statement.setString(4, fixture.randomDeviceId.toString())
        statement.setString(5, "a".repeat(64))
        statement.setObject(6, fixture.accessCodeId)
        statement.setObject(7, fixture.apiKeyId)
    }
}

internal fun processParticipantErasure(
    orchestrator: DataDeletionOrchestrator,
    fixture: ErasureRetentionFixture,
): UUID {
    val operationId = orchestrator.quarantineParticipant(
        fixture.studyId,
        fixture.participantId,
        DataDeletionMode.WITHDRAW_AND_ERASE,
        "migration-test",
        UUID.randomUUID(),
    )
    processDeletion(orchestrator, operationId)
    return operationId
}

internal fun processStudyErasure(
    orchestrator: DataDeletionOrchestrator,
    fixture: ErasureRetentionFixture,
): UUID {
    val operationId = orchestrator.quarantineStudy(fixture.studyId, "migration-test", UUID.randomUUID())
    processDeletion(orchestrator, operationId)
    return operationId
}

internal fun processDeletion(orchestrator: DataDeletionOrchestrator, operationId: UUID) =
    RLSRequestContext.withDeletionWorkerContext {
        val studyId = orchestrator.getOperation(operationId).studyId
        assertEquals("COMPLETED", orchestrator.eraseNow(operationId, studyId, "migration-test").status)
    }

internal fun assertParticipantErasureRetention(fixture: ErasureRetentionFixture) {
    getConnection().use { connection ->
        connection.prepareStatement(
            """
            SELECT
                (SELECT count(*) FROM mobile_withdrawal_requests WHERE request_id = ?) AS withdrawals,
                (SELECT count(*) FROM participant_collection_acknowledgment WHERE id = ?) AS acknowledgments,
                (SELECT count(*) FROM participant_form_access_codes WHERE access_code_id = ?) AS access_codes
            """.trimIndent(),
        ).use { statement ->
            statement.setObject(1, fixture.withdrawalRequestId)
            statement.setObject(2, fixture.acknowledgmentId)
            statement.setObject(3, fixture.accessCodeId)
            statement.executeQuery().use { resultSet ->
                assertTrue(resultSet.next())
                assertEquals("withdrawal replay receipt must survive participant erasure", 1, resultSet.getInt("withdrawals"))
                assertEquals("consent evidence must survive participant erasure", 1, resultSet.getInt("acknowledgments"))
                assertEquals("erasable invitation must be removed", 0, resultSet.getInt("access_codes"))
            }
        }
    }
}

internal fun assertStudyErasureRetention(fixture: ErasureRetentionFixture) {
    getConnection().use { connection ->
        connection.prepareStatement(
            """
            SELECT
                (SELECT count(*) FROM studies WHERE study_id = ?) AS studies,
                (SELECT count(*) FROM api_keys WHERE key_id = ?) AS api_keys,
                (SELECT count(*) FROM mobile_withdrawal_requests WHERE request_id = ?) AS withdrawals,
                (SELECT count(*) FROM participant_collection_acknowledgment WHERE id = ?) AS acknowledgments
            """.trimIndent(),
        ).use { statement ->
            statement.setObject(1, fixture.studyId)
            statement.setObject(2, fixture.apiKeyId)
            statement.setObject(3, fixture.withdrawalRequestId)
            statement.setObject(4, fixture.acknowledgmentId)
            statement.executeQuery().use { resultSet ->
                assertTrue(resultSet.next())
                assertEquals(0, resultSet.getInt("studies"))
                assertEquals(0, resultSet.getInt("api_keys"))
                assertEquals("full study erasure must remove the replay receipt", 0, resultSet.getInt("withdrawals"))
                assertEquals("append-only consent evidence is retained without source-row FKs", 1, resultSet.getInt("acknowledgments"))
            }
        }
    }
}

internal fun cleanupErasureRetentionFixture(
    fixture: ErasureRetentionFixture,
    operationIds: List<UUID>,
) {
    getConnection().use { connection ->
        deleteById(connection, "participant_collection_acknowledgment", "id", fixture.acknowledgmentId)
        deleteById(connection, "mobile_withdrawal_requests", "request_id", fixture.withdrawalRequestId)
        deleteById(connection, "api_keys", "key_id", fixture.apiKeyId)
        deleteById(connection, "participant_form_access_codes", "access_code_id", fixture.accessCodeId)
        operationIds.forEach { operationId ->
            deleteById(connection, "data_deletion_tombstones", "operation_id", operationId)
            deleteById(connection, "data_deletion_audit_outbox", "operation_id", operationId)
            deleteById(connection, "data_deletion_operations", "operation_id", operationId)
        }
        executeSingleUpdate(connection, "DELETE FROM study_participants WHERE study_id = ?", expected = null) {
            it.setObject(1, fixture.studyId)
        }
        executeSingleUpdate(connection, "DELETE FROM studies WHERE study_id = ?", expected = null) {
            it.setObject(1, fixture.studyId)
        }
    }
}

internal class ErasureRetentionFixture {
    val studyId: UUID = UUID.randomUUID()
    val participantId: String = "withdrawal-retention-${UUID.randomUUID()}"
    val randomDeviceId: UUID = UUID.randomUUID()
    val apiKeyId: UUID = UUID.randomUUID()
    val accessCodeId: UUID = UUID.randomUUID()
    val acknowledgmentId: UUID = UUID.randomUUID()
    val withdrawalRequestId: UUID = UUID.randomUUID()
}
