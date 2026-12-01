package com.openlattice.chronicle.services.apikeys

import com.openlattice.chronicle.audit.AuditService
import com.openlattice.chronicle.auditing.AuditEventType
import com.openlattice.chronicle.auditing.AuditableEvent
import com.openlattice.chronicle.auditing.AuditingComponent
import com.openlattice.chronicle.auditing.AuditingManager
import com.openlattice.chronicle.authorization.AclKey
import com.openlattice.chronicle.data.ParticipationStatus
import com.openlattice.chronicle.storage.PostgresColumns.Companion.REVOKED
import com.openlattice.chronicle.storage.PostgresColumns.Companion.STUDY_ID
import com.openlattice.chronicle.storage.captureClockDisputed
import com.openlattice.chronicle.storage.rls.RLSConnectionCustomizer
import java.sql.Connection
import java.util.UUID

/**
 * Serializes and durably binds mobile withdrawal ownership before credential revocation.
 * Kept separate from general API-key lifecycle operations so this transaction boundary is explicit.
 */
internal class MobileWithdrawalIntentBinder(
    override val auditingManager: AuditingManager,
) : AuditingComponent {
    internal companion object {
        private const val LOCK_MOBILE_WITHDRAWAL_SQL =
            "SELECT pg_advisory_xact_lock(hashtextextended(?::text || ':' || ?, 0))"

        private const val LOCK_WITHDRAWAL_KEY_SQL = """
            SELECT revoked
            FROM api_keys
            WHERE key_id = ? AND study_id = ?
              AND participant_id = ? AND random_device_id = ?
            FOR UPDATE
        """

        private const val LOAD_WITHDRAWAL_INTENT_SQL = """
            SELECT request_id, study_id, participant_id, random_device_id, already_withdrawn
            FROM mobile_withdrawal_requests
            WHERE api_key_id = ?
        """

        private const val INSERT_WITHDRAWAL_INTENT_SQL = """
            INSERT INTO mobile_withdrawal_requests (
                request_id, api_key_id, study_id, participant_id, random_device_id, already_withdrawn
            ) VALUES (?, ?, ?, ?, ?, ?)
        """

        private const val LOCK_PARTICIPATION_STATUS_SQL = """
            SELECT participation_status
            FROM study_participants
            WHERE study_id = ? AND participant_id = ?
            FOR UPDATE
        """

        private const val CLAIM_PARTICIPANT_WITHDRAWAL_SQL = """
            UPDATE study_participants
            SET participation_status = 'NOT_ENROLLED',
                capture_clock_dispute_event_id = coalesce(capture_clock_dispute_event_id, ?)
            WHERE study_id = ? AND participant_id = ?
              AND participation_status IN ('ENROLLED', 'NOT_ENROLLED', 'PAUSED', 'COLLECTION_COMPLETED')
        """

        private const val REVOKE_WITHDRAWAL_KEY_SQL = """
            UPDATE api_keys
            SET revoked = true
            WHERE key_id = ? AND study_id = ? AND participant_id = ? AND random_device_id = ?
        """
    }

    fun bind(
        connection: Connection,
        studyId: UUID,
        participantId: String,
        randomDeviceId: UUID,
        keyId: UUID,
        requestId: UUID,
    ): MobileWithdrawalIntent {
        lockParticipant(connection, studyId, participantId)
        val eventId = UUID.randomUUID()
        val binding = resolveIntent(connection, studyId, participantId, randomDeviceId, keyId, requestId, eventId)
        revokeWithdrawalKey(connection, studyId, participantId, randomDeviceId, keyId)
        auditingManager.recordEvents(connection, withdrawalAudit(binding, studyId, participantId, keyId, eventId))
        return MobileWithdrawalIntent(binding.intent.requestId, binding.intent.alreadyWithdrawn)
    }

    private fun resolveIntent(
        connection: Connection,
        studyId: UUID,
        participantId: String,
        randomDeviceId: UUID,
        keyId: UUID,
        requestId: UUID,
        eventId: UUID,
    ): WithdrawalBindingResult {
        val revoked = requireWithdrawalKey(connection, studyId, participantId, randomDeviceId, keyId)
        resolveExistingIntent(connection, keyId, requestId, studyId, participantId, randomDeviceId)?.let { return it }
        if (revoked) invalidWithdrawal()
        val alreadyWithdrawn = RLSConnectionCustomizer.withWithdrawalEnrollmentContext(connection) {
            classifyParticipation(connection, studyId, participantId)
        }
        val intent = insertIntent(
            connection,
            WithdrawalIntentRecord(requestId, studyId, participantId, randomDeviceId, alreadyWithdrawn),
            keyId,
        )
        val disputed = !alreadyWithdrawn && RLSConnectionCustomizer.withWithdrawalEnrollmentContext(connection) {
            val dispute = captureClockDisputed(connection)
            claimParticipantWithdrawal(connection, studyId, participantId, eventId.takeIf { dispute })
            dispute
        }
        return WithdrawalBindingResult(intent, statusChanged = !alreadyWithdrawn, captureClockDisputed = disputed)
    }

    private fun resolveExistingIntent(
        connection: Connection,
        keyId: UUID,
        requestId: UUID,
        studyId: UUID,
        participantId: String,
        randomDeviceId: UUID,
    ): WithdrawalBindingResult? = loadIntent(connection, keyId)?.let { existing ->
        val exact = existing.takeIf {
            it.requestId == requestId &&
                it.studyId == studyId &&
                it.participantId == participantId &&
                it.randomDeviceId == randomDeviceId
        } ?: invalidWithdrawal()
        WithdrawalBindingResult(exact, statusChanged = false)
    }

    private fun lockParticipant(connection: Connection, studyId: UUID, participantId: String) {
        connection.prepareStatement(LOCK_MOBILE_WITHDRAWAL_SQL).use { statement ->
            statement.setObject(1, studyId)
            statement.setString(2, participantId)
            statement.execute()
        }
    }

    private fun classifyParticipation(connection: Connection, studyId: UUID, participantId: String): Boolean =
        if (hasErasureOperation(connection, studyId, participantId) || hasWithdrawalReceipt(connection, studyId, participantId)) true else when (
            lockParticipationStatus(connection, studyId, participantId)
        ) {
            ParticipationStatus.ENROLLED, ParticipationStatus.NOT_ENROLLED,
            ParticipationStatus.PAUSED, ParticipationStatus.COLLECTION_COMPLETED -> false
            else -> invalidWithdrawal()
        }

    private fun hasWithdrawalReceipt(connection: Connection, studyId: UUID, participantId: String): Boolean =
        connection.prepareStatement("SELECT EXISTS (SELECT 1 FROM mobile_withdrawal_requests WHERE study_id = ? AND participant_id = ?)").use {
            statement ->
            statement.setObject(1, studyId)
            statement.setString(2, participantId)
            statement.executeQuery().use { rows -> check(rows.next()); rows.getBoolean(1) }
        }

    private fun hasErasureOperation(connection: Connection, studyId: UUID, participantId: String): Boolean =
        connection.prepareStatement("""
            SELECT EXISTS (
                SELECT 1 FROM data_deletion_operations
                WHERE study_id = ? AND mode IN ('WITHDRAW_AND_ERASE', 'STUDY_ERASURE')
                  AND status NOT IN ('PREVIEW', 'CANCELLED')
                  AND (mode <> 'STUDY_ERASURE' OR status = 'COMPLETED')
                  AND (mode = 'STUDY_ERASURE' OR participant_id = ?
                       OR participant_block_token = chronicle_participant_block_token(?::uuid, ?::text))
            )
        """.trimIndent()).use { statement ->
            statement.setObject(1, studyId)
            statement.setString(2, participantId)
            statement.setString(3, studyId.toString())
            statement.setString(4, participantId)
            statement.executeQuery().use { result ->
                check(result.next()) { "Withdrawal erasure lookup returned no result" }
                result.getBoolean(1)
            }
        }

    private fun lockParticipationStatus(
        connection: Connection,
        studyId: UUID,
        participantId: String,
    ): ParticipationStatus = connection.prepareStatement(LOCK_PARTICIPATION_STATUS_SQL).use { statement ->
        statement.setObject(1, studyId)
        statement.setString(2, participantId)
        statement.executeQuery().use { resultSet ->
            if (!resultSet.next()) invalidWithdrawal()
            runCatching { ParticipationStatus.valueOf(resultSet.getString("participation_status")) }
                .getOrElse { invalidWithdrawal() }
        }
    }

    private fun claimParticipantWithdrawal(connection: Connection, studyId: UUID, participantId: String, disputeEventId: UUID?) {
        connection.prepareStatement(CLAIM_PARTICIPANT_WITHDRAWAL_SQL).use { statement ->
            statement.setObject(1, disputeEventId)
            statement.setObject(2, studyId)
            statement.setString(3, participantId)
            if (statement.executeUpdate() != 1) invalidWithdrawal()
        }
    }

    private fun withdrawalAudit(
        result: WithdrawalBindingResult,
        studyId: UUID,
        participantId: String,
        keyId: UUID,
        eventId: UUID,
    ): List<AuditableEvent> = buildList {
        if (result.statusChanged) add(
            AuditableEvent(
                aclKey = AclKey(studyId),
                eventType = AuditEventType.UPDATE_PARTICIPATION_STATUS,
                description =
                    "Participant ${AuditService.participantReference(participantId)} withdrew from study $studyId; collection stopped",
                study = studyId,
                data = mapOf("status" to ParticipationStatus.NOT_ENROLLED.name, "requestId" to result.intent.requestId.toString(),
                    "participantRef" to AuditService.participantReference(participantId),
                    "captureClockDisputed" to result.captureClockDisputed),
                eventId = eventId,
            ),
        )
        add(
            AuditableEvent(
                aclKey = AclKey(studyId),
                eventType = AuditEventType.REVOKE_API_KEY,
                description = "Revoked mobile API key $keyId during self-withdrawal",
                study = studyId,
                data = mapOf("keyId" to keyId.toString()),
            ),
        )
    }

    private fun revokeWithdrawalKey(
        connection: Connection,
        studyId: UUID,
        participantId: String,
        randomDeviceId: UUID,
        keyId: UUID,
    ) {
        connection.prepareStatement(REVOKE_WITHDRAWAL_KEY_SQL).use { statement ->
            statement.setObject(1, keyId)
            statement.setObject(2, studyId)
            statement.setString(3, participantId)
            statement.setObject(4, randomDeviceId)
            check(statement.executeUpdate() == 1) { "Withdrawal credential disappeared during revocation" }
        }
    }

    private fun requireWithdrawalKey(
        connection: Connection,
        studyId: UUID,
        participantId: String,
        randomDeviceId: UUID,
        keyId: UUID,
    ): Boolean = connection.prepareStatement(LOCK_WITHDRAWAL_KEY_SQL).use { statement ->
        statement.setObject(1, keyId)
        statement.setObject(2, studyId)
        statement.setString(3, participantId)
        statement.setObject(4, randomDeviceId)
        statement.executeQuery().use { resultSet ->
            if (resultSet.next()) resultSet.getBoolean(REVOKED.name) else invalidWithdrawal()
        }
    }

    private fun loadIntent(connection: Connection, keyId: UUID): WithdrawalIntentRecord? =
        connection.prepareStatement(LOAD_WITHDRAWAL_INTENT_SQL).use { statement ->
            statement.setObject(1, keyId)
            statement.executeQuery().use { resultSet ->
                if (resultSet.next()) {
                    WithdrawalIntentRecord(
                        requestId = resultSet.getObject("request_id", UUID::class.java),
                        studyId = resultSet.getObject(STUDY_ID.name, UUID::class.java),
                        participantId = resultSet.getString("participant_id"),
                        randomDeviceId = resultSet.getObject("random_device_id", UUID::class.java),
                        alreadyWithdrawn = resultSet.getBoolean("already_withdrawn"),
                    )
                } else {
                    null
                }
            }
        }

    private fun insertIntent(
        connection: Connection,
        intent: WithdrawalIntentRecord,
        keyId: UUID,
    ): WithdrawalIntentRecord {
        connection.prepareStatement(INSERT_WITHDRAWAL_INTENT_SQL).use { statement ->
            statement.setObject(1, intent.requestId)
            statement.setObject(2, keyId)
            statement.setObject(3, intent.studyId)
            statement.setString(4, intent.participantId)
            statement.setObject(5, intent.randomDeviceId)
            statement.setBoolean(6, intent.alreadyWithdrawn)
            check(statement.executeUpdate() == 1) { "Withdrawal intent was not persisted" }
        }
        return intent
    }

    private fun invalidWithdrawal(): Nothing = throw InvalidWithdrawalRequestException()
}

private data class WithdrawalIntentRecord(
    val requestId: UUID,
    val studyId: UUID,
    val participantId: String,
    val randomDeviceId: UUID,
    val alreadyWithdrawn: Boolean,
)

private data class WithdrawalBindingResult(
    val intent: WithdrawalIntentRecord,
    val statusChanged: Boolean,
    val captureClockDisputed: Boolean = false,
)
