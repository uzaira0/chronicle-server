package com.openlattice.chronicle.services.delete

import com.openlattice.chronicle.auditing.AuditEventType
import com.openlattice.chronicle.storage.DeletionStudyFence
import com.openlattice.chronicle.util.LogSanitizer
import java.nio.charset.StandardCharsets
import java.sql.Connection
import com.openlattice.chronicle.storage.StorageLayout
import java.time.OffsetDateTime
import java.util.UUID

internal data class ParticipantQuarantineRequest(
    val studyId: UUID,
    val participantId: String,
    val participantRef: String,
    val mode: DataDeletionMode,
    val requestedBy: String,
    val idempotencyKey: UUID,
    val now: OffsetDateTime,
)

internal data class StudyQuarantineResult(
    val operationId: UUID,
    val inserted: Boolean,
)

private data class ExistingStudyOperation(
    val operationId: UUID,
    val status: String,
)

private const val MAX_STUDY_ERASURE_GENERATIONS = 1_000

internal class DeletionOperationQueries(
    private val now: () -> OffsetDateTime,
    private val enqueueDeletionAuditEvent:
        (Connection, UUID, UUID, AuditEventType, String, String, Map<String, Any>) -> Unit,
) {
    fun validateRestoredOperationIdentity(
        connection: Connection,
        operation: RestoredDeletionOperation,
    ) {
        connection.prepareStatement(
            """
            SELECT operation_id, study_id, participant_block_token, mode, idempotency_key
            FROM data_deletion_operations
            WHERE operation_id = ? OR idempotency_key = ?
            """.trimIndent(),
        ).use { statement ->
            statement.setObject(1, operation.operationId)
            statement.setObject(2, operation.idempotencyKey)
            statement.executeQuery().use { resultSet ->
                while (resultSet.next()) {
                    check(resultSet.getObject("operation_id", UUID::class.java) == operation.operationId) {
                        "Restore deletion idempotency key belongs to another operation"
                    }
                    check(resultSet.getObject("study_id", UUID::class.java) == operation.studyId) {
                        "Restore deletion operation belongs to another study"
                    }
                    // Completion clears participant_id; the block token names the subject either way.
                    check(resultSet.getString("participant_block_token") == operation.participantBlockToken) {
                        "Restore deletion operation belongs to another participant"
                    }
                    check(resultSet.getString("mode") == operation.mode.name) {
                        "Restore deletion operation has a conflicting mode"
                    }
                    check(resultSet.getObject("idempotency_key", UUID::class.java) == operation.idempotencyKey) {
                        "Restore deletion operation has a conflicting idempotency key"
                    }
                }
            }
        }
    }

    fun reconcileRestoredCancellation(connection: Connection, operation: RestoredDeletionOperation) {
        require(operation.mode == DataDeletionMode.STUDY_ERASURE) {
            "Only a study erasure can be cancelled"
        }
        val actor = requireNotNull(operation.cancelledBy).trim()
        require(actor.isNotEmpty()) { "Cancelled restore deletion is missing its actor" }
        val cancelledAt = requireNotNull(operation.cancelledAt) {
            "Cancelled restore deletion is missing its timestamp"
        }
        upsertRestoredOperation(connection, operation, "PREVIEW")
        connection.prepareStatement(
            """
            UPDATE data_deletion_operations
            SET status = 'CANCELLED', cancelled_by = ?, cancelled_at = ?, updated_at = now()
            WHERE operation_id = ?
            """.trimIndent(),
        ).use { statement ->
            statement.setString(1, actor)
            statement.setObject(2, cancelledAt)
            statement.setObject(3, operation.operationId)
            check(statement.executeUpdate() == 1)
        }
        restoreCancelledStudyFormAccess(connection, operation.studyId)
        deleteRestoredOperationDependents(connection, operation.operationId)
    }

    fun rearmRestoredOperation(connection: Connection, operation: RestoredDeletionOperation) {
        deleteRestoredOperationDependents(connection, operation.operationId)
        upsertRestoredOperation(connection, operation, "PREVIEW")

        if (operation.mode == DataDeletionMode.STUDY_ERASURE) {
            discoverStudyTables(connection).forEachIndexed { ordinal, tableName ->
                insertStudyStep(
                    connection,
                    operation.operationId,
                    operation.studyId,
                    tableName,
                    ordinal,
                    countStudyRows(connection, tableName, operation.studyId),
                )
            }
            revokeStudyFormAccess(connection, operation.operationId, operation.studyId, now())
        } else {
            val participantId = requireNotNull(operation.participantId)
            ChronicleDataAssetRegistry.assetsFor(operation.mode, connection).forEachIndexed { ordinal, asset ->
                insertStep(
                    connection,
                    operation.operationId,
                    operation.studyId,
                    asset,
                    ordinal,
                    countParticipantRows(connection, asset, operation.studyId, participantId),
                )
            }
            revokeParticipantFormAccess(connection, operation.studyId, participantId, now(), operation.mode)
        }
        activateQuarantine(connection, operation.operationId)
        // An erasure an owner had started before the backup resumes as an interrupted run; a request stays pending.
        if (operation.hasSourceTombstone || operation.startedAt != null ||
            operation.status in setOf("ERASING", "VERIFYING", "FAILED", "COMPLETED")) {
            connection.prepareStatement(
                """
                UPDATE data_deletion_operations
                SET status = 'FAILED', failure_code = 'RestoredFromBackup', started_at = COALESCE(started_at, now()),
                    next_attempt_at = now(), updated_at = now()
                WHERE operation_id = ? AND status = 'QUARANTINED'
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, operation.operationId)
                check(statement.executeUpdate() == 1) { "Restored erasure did not resume" }
            }
        }
    }

    private fun upsertRestoredOperation(
        connection: Connection,
        operation: RestoredDeletionOperation,
        status: String,
    ) {
        connection.prepareStatement(
            """
            INSERT INTO data_deletion_operations (
                operation_id, study_id, participant_ref, participant_id, mode, status,
                requested_by, idempotency_key, registry_version,
                started_at, completed_at, proof_hash, failure_code, operation_attempt_count,
                next_attempt_at, participant_block_token, worker_lease_token,
                worker_lease_expires_at, cancelled_by, cancelled_at
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, NULL, NULL, NULL, 0,
                      NULL, ?, NULL, NULL, NULL, NULL)
            ON CONFLICT (operation_id) DO UPDATE SET
                study_id = EXCLUDED.study_id,
                participant_ref = EXCLUDED.participant_ref,
                participant_id = EXCLUDED.participant_id,
                mode = EXCLUDED.mode,
                status = EXCLUDED.status,
                requested_by = EXCLUDED.requested_by,
                idempotency_key = EXCLUDED.idempotency_key,
                registry_version = EXCLUDED.registry_version,
                started_at = EXCLUDED.started_at,
                completed_at = NULL,
                proof_hash = NULL,
                failure_code = NULL,
                operation_attempt_count = 0,
                next_attempt_at = NULL,
                participant_block_token = EXCLUDED.participant_block_token,
                worker_lease_token = NULL,
                worker_lease_expires_at = NULL,
                cancelled_by = NULL,
                cancelled_at = NULL,
                updated_at = now()
            """.trimIndent(),
        ).use { statement ->
            statement.setObject(1, operation.operationId)
            statement.setObject(2, operation.studyId)
            statement.setString(
                3,
                operation.participantRef ?: operation.participantId?.let {
                    LogSanitizer.stableFingerprint(it, "participant")
                },
            )
            statement.setString(4, operation.participantId)
            statement.setString(5, operation.mode.name)
            statement.setString(6, status)
            statement.setString(7, operation.requestedBy)
            statement.setObject(8, operation.idempotencyKey)
            statement.setInt(9, DataDeletionOrchestrator.REGISTRY_VERSION)
            statement.setObject(10, operation.startedAt)
            statement.setString(11, operation.participantBlockToken)
            check(statement.executeUpdate() == 1)
        }
    }

    private fun deleteRestoredOperationDependents(
        connection: Connection,
        operationId: UUID,
    ) {
        // Study-deletion schedules deliberately remain linked to their original operation;
        // only derived execution rows are rebuilt from the current canonical registry.
        listOf(
            "data_deletion_audit_outbox",
            "data_deletion_form_access_revocations",
            "data_deletion_steps",
            "data_deletion_tombstones",
        ).forEach { tableName ->
            check(SQL_IDENTIFIER.matches(tableName))
            connection.prepareStatement("DELETE FROM $tableName WHERE operation_id = ?").use { statement ->
                statement.setObject(1, operationId)
                statement.executeUpdate()
            }
        }
    }

    fun createParticipantQuarantine(
        connection: Connection,
        request: ParticipantQuarantineRequest,
    ): StudyQuarantineResult {
        // Under the study fence, a repeat request for the same erasure joins the open operation.
        openParticipantOperation(connection, request)?.let { return StudyQuarantineResult(it, inserted = false) }
        val operationId = UUID.randomUUID()
        val inserted = connection.prepareStatement(
            """
            INSERT INTO data_deletion_operations
                (operation_id, study_id, participant_ref, participant_id, mode, status,
                 requested_by, idempotency_key, registry_version)
            VALUES (?, ?, ?, ?, ?, 'PREVIEW', ?, ?, ?)
            ON CONFLICT (idempotency_key) DO NOTHING
            """.trimIndent(),
        ).use { statement ->
            statement.setObject(1, operationId)
            statement.setObject(2, request.studyId)
            statement.setString(3, request.participantRef)
            statement.setString(4, request.participantId)
            statement.setString(5, request.mode.name)
            statement.setString(6, request.requestedBy)
            statement.setObject(7, request.idempotencyKey)
            statement.setInt(8, DataDeletionOrchestrator.REGISTRY_VERSION)
            statement.executeUpdate() == 1
        }
        if (!inserted) {
            return StudyQuarantineResult(
                resolveMatchingOperation(
                    connection,
                    request.idempotencyKey,
                    request.studyId,
                    request.participantId,
                    request.mode,
                ),
                inserted = false,
            )
        }

        ChronicleDataAssetRegistry.assetsFor(request.mode, connection).forEachIndexed { ordinal, asset ->
            insertStep(
                connection,
                operationId,
                request.studyId,
                asset,
                ordinal,
                countParticipantRows(connection, asset, request.studyId, request.participantId),
            )
        }
        revokeParticipantFormAccess(connection, request.studyId, request.participantId, request.now, request.mode)
        activateQuarantine(connection, operationId)
        return StudyQuarantineResult(operationId, inserted = true)
    }

    private fun openParticipantOperation(connection: Connection, request: ParticipantQuarantineRequest): UUID? =
        connection.prepareStatement(
            """
            SELECT operation_id
            FROM data_deletion_operations
            WHERE study_id = ? AND mode = ? AND status NOT IN ('COMPLETED', 'CANCELLED')
              AND (participant_id = ? OR participant_block_token = chronicle_participant_block_token(study_id, ?))
            ORDER BY created_at, operation_id
            LIMIT 1
            """.trimIndent(),
        ).use { statement ->
            statement.setObject(1, request.studyId)
            statement.setString(2, request.mode.name)
            statement.setString(3, request.participantId)
            statement.setString(4, request.participantId)
            statement.executeQuery().use { rows -> if (rows.next()) rows.getObject("operation_id", UUID::class.java) else null }
        }

    fun createStudyQuarantine(
        connection: Connection,
        studyId: UUID,
        requestedBy: String,
        idempotencyKey: UUID,
        now: OffsetDateTime,
    ): StudyQuarantineResult {
        var effectiveIdempotencyKey = idempotencyKey
        var operationId: UUID? = null
        var generation = 0
        while (operationId == null && generation < MAX_STUDY_ERASURE_GENERATIONS) {
            generation += 1
            val candidateOperationId = UUID.randomUUID()
            val inserted = connection.prepareStatement(
                """
                INSERT INTO data_deletion_operations
                    (operation_id, study_id, mode, status, requested_by, idempotency_key, registry_version)
                VALUES (?, ?, 'STUDY_ERASURE', 'PREVIEW', ?, ?, ?)
                ON CONFLICT (idempotency_key) DO NOTHING
                """.trimIndent()
            ).use { statement ->
                statement.setObject(1, candidateOperationId)
                statement.setObject(2, studyId)
                statement.setString(3, requestedBy)
                statement.setObject(4, effectiveIdempotencyKey)
                statement.setInt(5, DataDeletionOrchestrator.REGISTRY_VERSION)
                statement.executeUpdate() == 1
            }
            if (inserted) {
                operationId = candidateOperationId
                break
            }

            val existing = resolveMatchingStudyOperation(connection, effectiveIdempotencyKey, studyId)
            if (existing.status != "CANCELLED") {
                return StudyQuarantineResult(existing.operationId, inserted = false)
            }

            // The base key is stable across uncertain retries, but an explicitly cancelled
            // operation must not reserve that logical request forever. Follow a deterministic
            // successor chain derived from immutable cancelled operation IDs. A retry resolves
            // the same live successor; another cancellation advances exactly one generation.
            effectiveIdempotencyKey = studyErasureSuccessorKey(
                effectiveIdempotencyKey,
                existing.operationId,
            )
        }
        val resolvedOperationId = checkNotNull(operationId) {
            "Study erasure idempotency history exceeded $MAX_STUDY_ERASURE_GENERATIONS generations"
        }

        discoverStudyTables(connection).forEachIndexed { ordinal, tableName ->
            insertStudyStep(
                connection,
                resolvedOperationId,
                studyId,
                tableName,
                ordinal,
                countStudyRows(connection, tableName, studyId),
            )
        }
        revokeStudyFormAccess(connection, resolvedOperationId, studyId, now)
        activateQuarantine(connection, resolvedOperationId)
        return StudyQuarantineResult(resolvedOperationId, inserted = true)
    }

    private fun studyErasureSuccessorKey(currentKey: UUID, cancelledOperationId: UUID): UUID =
        // deterministic idempotency successor key
        // nosemgrep: chronicle-uuid-from-string
        UUID.nameUUIDFromBytes(
            "study-erasure-successor:$currentKey:$cancelledOperationId"
                .toByteArray(StandardCharsets.UTF_8)
        )

    fun cancelStudyErasure(connection: Connection, studyId: UUID, actor: String): List<UUID> {
        val operationIds = connection.prepareStatement(
            """
            UPDATE data_deletion_operations
            SET status = 'CANCELLED', updated_at = now(), failure_code = 'Cancelled',
                next_attempt_at = NULL, worker_lease_token = NULL,
                worker_lease_expires_at = NULL,
                cancelled_by = ?, cancelled_at = now()
            WHERE study_id = ? AND mode = 'STUDY_ERASURE'
              AND status = 'QUARANTINED'
              AND started_at IS NULL
              AND operation_attempt_count = 0
            RETURNING operation_id
            """.trimIndent()
        ).use { statement ->
            statement.setString(1, actor)
            statement.setObject(2, studyId)
            statement.executeQuery().use { resultSet ->
                buildList {
                    while (resultSet.next()) {
                        add(resultSet.getObject("operation_id", UUID::class.java))
                    }
                }
            }
        }
        if (operationIds.isEmpty()) return operationIds

        restoreCancelledStudyFormAccess(connection, studyId)
        operationIds.forEach { operationId ->
            enqueueDeletionAuditEvent(
                connection, operationId, studyId, AuditEventType.CANCEL_DATA_DELETION, actor,
                "Cancelled study erasure before physical deletion", mapOf("cancelledBy" to actor),
            )
        }
        return operationIds
    }

    fun hasUncancelledStudyErasure(connection: Connection, studyId: UUID): Boolean =
        connection.prepareStatement(
            """
            SELECT EXISTS (
                SELECT 1
                FROM data_deletion_operations
                WHERE study_id = ? AND mode = 'STUDY_ERASURE' AND status <> 'CANCELLED'
            )
            """.trimIndent(),
        ).use { statement ->
            statement.setObject(1, studyId)
            statement.executeQuery().use { resultSet ->
                check(resultSet.next()) { "Unable to verify study-erasure cancellation" }
                resultSet.getBoolean(1)
            }
        }

    private fun activateQuarantine(connection: Connection, operationId: UUID) {
        connection.prepareStatement(
            """
            UPDATE data_deletion_operations
            SET status = 'QUARANTINED', updated_at = now()
            WHERE operation_id = ? AND status = 'PREVIEW'
            """.trimIndent(),
        ).use { statement ->
            statement.setObject(1, operationId)
            check(statement.executeUpdate() == 1) { "Deletion preview was not activated" }
        }
    }

    private fun resolveMatchingOperation(
        connection: Connection,
        idempotencyKey: UUID,
        studyId: UUID,
        participantId: String,
        mode: DataDeletionMode,
    ): UUID = connection.prepareStatement(
        """
        SELECT operation_id, study_id, mode,
               (participant_id = ? OR participant_block_token = chronicle_participant_block_token(study_id, ?)) AS same_participant
        FROM data_deletion_operations
        WHERE idempotency_key = ?
        """.trimIndent()
    ).use { statement ->
        statement.setString(1, participantId)
        statement.setString(2, participantId)
        statement.setObject(3, idempotencyKey)
        statement.executeQuery().use { resultSet ->
            check(resultSet.next()) { "Conflicting deletion operation disappeared" }
            check(
                resultSet.getObject("study_id", UUID::class.java) == studyId &&
                    resultSet.getBoolean("same_participant") &&
                    resultSet.getString("mode") == mode.name
            ) { "Idempotency key belongs to a different deletion request" }
            resultSet.getObject("operation_id", UUID::class.java)
        }
    }

    private fun resolveMatchingStudyOperation(
        connection: Connection,
        idempotencyKey: UUID,
        studyId: UUID,
    ): ExistingStudyOperation = connection.prepareStatement(
        """
        SELECT operation_id, study_id, mode, status
        FROM data_deletion_operations
        WHERE idempotency_key = ?
        """.trimIndent()
    ).use { statement ->
        statement.setObject(1, idempotencyKey)
        statement.executeQuery().use { resultSet ->
            check(resultSet.next()) { "Conflicting deletion operation disappeared" }
            check(
                resultSet.getObject("study_id", UUID::class.java) == studyId &&
                    resultSet.getString("mode") == DataDeletionMode.STUDY_ERASURE.name
            ) { "Idempotency key belongs to a different deletion request" }
            ExistingStudyOperation(
                operationId = resultSet.getObject("operation_id", UUID::class.java),
                status = resultSet.getString("status"),
            )
        }
    }

    /** Claims the first eligible operation once its study fence is held; null, rolled back, when there is none. */
    fun claimIn(connection: Connection, predicate: String, requiredOperationId: UUID?, startedBy: String?): ClaimedDeletion? {
        val candidate = nextCandidate(connection, predicate, requiredOperationId)
        candidate?.let { DeletionStudyFence.exclusive(connection, it.studyId) }
        val operation = candidate?.let { lockedOperation(connection, predicate, it.operationId) }
        if (operation == null) {
            connection.rollback()
            return null
        }
        val leaseToken = startErasure(connection, operation, startedBy)
        connection.commit()
        return ClaimedDeletion(operation.copy(status = "ERASING", erasable = false), leaseToken)
    }

    private fun nextCandidate(
        connection: Connection,
        predicate: String,
        requiredOperationId: UUID?,
    ): DataDeletionOperation? = connection.prepareStatement(
        """
        SELECT ${DeletionOperationRepository.COLUMNS}
        FROM data_deletion_operations operation
        WHERE (?::uuid IS NULL OR operation.operation_id = ?::uuid)
          AND $predicate
        ORDER BY COALESCE(operation.worker_lease_expires_at, operation.next_attempt_at), operation.created_at
        LIMIT 1
        """.trimIndent()
    ).use { statement ->
        statement.setObject(1, requiredOperationId)
        statement.setObject(2, requiredOperationId)
        statement.executeQuery().use { resultSet ->
            if (!resultSet.next()) null else DeletionOperationRepository(connection).read(resultSet)
        }
    }

    private fun lockedOperation(connection: Connection, predicate: String, operationId: UUID): DataDeletionOperation? =
        connection.prepareStatement(
            """
            SELECT ${DeletionOperationRepository.COLUMNS}
            FROM data_deletion_operations operation
            WHERE operation.operation_id = ?
              AND $predicate
            FOR UPDATE SKIP LOCKED
            """.trimIndent(),
        ).use { statement ->
            statement.setObject(1, operationId)
            statement.executeQuery().use { resultSet ->
                if (!resultSet.next()) null else DeletionOperationRepository(connection).read(resultSet)
            }
        }

    /** Marks [operation] erasing under a fresh lease, audits who started it and fixes a purge's cutoff. */
    private fun startErasure(connection: Connection, operation: DataDeletionOperation, startedBy: String?): UUID {
        val leaseToken = UUID.randomUUID()
        connection.prepareStatement(
            """
            UPDATE data_deletion_operations
            SET status = 'ERASING', started_at = COALESCE(started_at, now()), updated_at = now(),
                failure_code = NULL, next_attempt_at = NULL,
                operation_attempt_count = operation_attempt_count + 1,
                worker_lease_token = ?,
                worker_lease_expires_at = now() + (? * interval '1 minute')
            WHERE operation_id = ?
            """.trimIndent()
        ).use { statement ->
            statement.setObject(1, leaseToken)
            statement.setLong(2, DELETION_LEASE_MINUTES)
            statement.setObject(3, operation.operationId)
            check(statement.executeUpdate() == 1)
        }
        startedBy?.let { actor ->
            enqueueDeletionAuditEvent(connection, operation.operationId, operation.studyId,
                AuditEventType.START_DATA_DELETION, actor, "Owner started physical erasure", emptyMap())
        }
        if (operation.mode == DataDeletionMode.COLLECTED_DATA_PURGE) {
            recordPurgeCutoff(connection, operation.operationId)
        }
        return leaseToken
    }
}

/** A lease retry or an older replay must never replace the operation paired with the high-water mark. */
internal fun recordPurgeCutoff(connection: Connection, operationId: UUID) {
    val sql = if (StorageLayout.isModern(connection)) {
        """
        INSERT INTO participant_purge_cutoffs AS current_cutoff
            (study_id, participant_block_token, cutoff_at, erasure_operation_id)
        SELECT study_id, chronicle_participant_block_token(study_id, participant_id), started_at, operation_id
        FROM data_deletion_operations WHERE operation_id = ?
        ON CONFLICT (study_id, participant_block_token) DO UPDATE
        SET cutoff_at = GREATEST(current_cutoff.cutoff_at, EXCLUDED.cutoff_at),
            erasure_operation_id = CASE
                WHEN current_cutoff.cutoff_at < EXCLUDED.cutoff_at THEN EXCLUDED.erasure_operation_id
                WHEN current_cutoff.cutoff_at > EXCLUDED.cutoff_at THEN current_cutoff.erasure_operation_id
                ELSE COALESCE(current_cutoff.erasure_operation_id, EXCLUDED.erasure_operation_id)
            END
        WHERE current_cutoff.cutoff_at <> EXCLUDED.cutoff_at OR current_cutoff.erasure_operation_id IS NULL
           OR current_cutoff.erasure_operation_id = EXCLUDED.erasure_operation_id
        """
    } else {
        """
        INSERT INTO participant_purge_cutoffs (study_id, participant_block_token, cutoff)
        SELECT study_id, chronicle_participant_block_token(study_id, participant_id), started_at
        FROM data_deletion_operations WHERE operation_id = ?
        ON CONFLICT (study_id, participant_block_token) DO UPDATE
        SET cutoff = GREATEST(participant_purge_cutoffs.cutoff, EXCLUDED.cutoff)
        """
    }
    connection.prepareStatement(sql.trimIndent()).use { statement ->
        statement.setObject(1, operationId)
        check(statement.executeUpdate() == 1) { "Missing or conflicting purge operation for the same cutoff" }
    }
}
