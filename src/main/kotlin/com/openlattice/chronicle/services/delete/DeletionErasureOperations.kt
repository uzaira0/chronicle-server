package com.openlattice.chronicle.services.delete

import com.openlattice.chronicle.storage.withTransaction
import com.openlattice.chronicle.storage.ConsentCopyPending
import com.openlattice.chronicle.storage.DeletionStudyFence
import com.openlattice.chronicle.storage.StorageResolver
import com.openlattice.chronicle.util.LogSanitizer
import java.security.MessageDigest
import java.sql.Connection
import java.time.OffsetDateTime
import org.slf4j.Logger

internal class DeletionErasureOperations(
    private val storageResolver: StorageResolver,
    private val now: () -> OffsetDateTime,
    private val logger: Logger,
) {
    fun reconcileParticipantSteps(claim: ClaimedDeletion, participantId: String): List<ParticipantDataAsset> {
        return storageResolver.getPlatformStorage().connection.use { connection ->
            connection.withTransaction {
                DeletionStudyFence.exclusive(connection, claim.operation.studyId)
                renewDeletionLease(connection, claim)
                val existing = connection.prepareStatement(
                    "SELECT asset_id FROM data_deletion_steps WHERE operation_id = ?",
                ).use { statement ->
                    statement.setObject(1, claim.operation.operationId)
                    statement.executeQuery().use { result -> buildSet { while (result.next()) add(result.getString(1)) } }
                }
                val nextOrdinal = nextStepOrdinal(connection, claim.operation.operationId)
                val assets = ChronicleDataAssetRegistry.assetsFor(claim.operation.mode, connection)
                assets.filterNot { it.id in existing }
                    .forEachIndexed { index, asset ->
                        insertStep(connection, claim.operation.operationId, claim.operation.studyId, asset, nextOrdinal + index,
                            countParticipantRows(connection, asset, claim.operation.studyId, participantId))
                    }
                connection.commit()
                assets
            }
        }
    }

    fun eraseStudy(claim: ClaimedDeletion) {
        val operation = claim.operation
        val steps = storageResolver.getPlatformStorage().connection.use { connection ->
            connection.prepareStatement(
                """
                SELECT asset_id
                FROM data_deletion_steps
                WHERE operation_id = ?
                  AND (asset_id LIKE 'storage:%' AND status = 'VERIFIED' AND residual_rows = 0) IS NOT TRUE
                ORDER BY ordinal
                """.trimIndent()
            ).use { statement ->
                statement.setObject(1, operation.operationId)
                statement.executeQuery().use { resultSet ->
                    buildList {
                        while (resultSet.next()) add(resultSet.getString("asset_id"))
                    }
                }
            }
        }
        steps.forEach { assetId ->
            check(assetId.startsWith("study-table:")) { "Invalid study erasure asset" }
            requireTrustedStudyTable(assetId.removePrefix("study-table:"))
        }
        steps.forEach { assetId ->
            eraseStudyTable(claim, assetId, assetId.removePrefix("study-table:"))
        }
    }

    private fun eraseStudyTable(
        claim: ClaimedDeletion,
        assetId: String,
        tableName: String,
    ) {
        val operation = claim.operation
        storageResolver.getPlatformStorage().connection.use { connection ->
            connection.withTransaction {
                renewDeletionLease(connection, claim)
                val alreadyVerified = connection.prepareStatement(
                    "SELECT status FROM data_deletion_steps WHERE operation_id = ? AND asset_id = ? FOR UPDATE"
                ).use { statement ->
                    statement.setObject(1, operation.operationId)
                    statement.setString(2, assetId)
                    statement.executeQuery().use { resultSet ->
                        check(resultSet.next()) { "Missing deletion step for $assetId" }
                        resultSet.getString(1) == "VERIFIED"
                    }
                }
                if (!alreadyVerified) {
                    connection.prepareStatement(
                        """
                        UPDATE data_deletion_steps
                        SET status = 'RUNNING', attempt_count = attempt_count + 1,
                            last_attempt_at = now(), error_code = NULL
                        WHERE operation_id = ? AND asset_id = ?
                        """.trimIndent()
                    ).use { statement ->
                        statement.setObject(1, operation.operationId)
                        statement.setString(2, assetId)
                        check(statement.executeUpdate() == 1)
                    }
                    val deletedRows = deleteStudyRows(connection, tableName, operation.studyId)
                    val residualRows = countStudyRowsForErasure(connection, tableName, operation.studyId)
                    check(residualRows == 0L) { "Residual rows remain for study asset $tableName" }
                    connection.prepareStatement(
                        """
                        UPDATE data_deletion_steps
                        SET status = 'VERIFIED', deleted_rows = COALESCE(deleted_rows, 0) + ?,
                            residual_rows = ?, verified_at = now()
                        WHERE operation_id = ? AND asset_id = ?
                        """.trimIndent()
                    ).use { statement ->
                        statement.setLong(1, deletedRows)
                        statement.setLong(2, residualRows)
                        statement.setObject(3, operation.operationId)
                        statement.setString(4, assetId)
                        check(statement.executeUpdate() == 1)
                    }
                }
                renewDeletionLease(connection, claim)
                connection.commit()
            }
        }
    }

    fun eraseAsset(
        claim: ClaimedDeletion,
        participantId: String,
        asset: ParticipantDataAsset,
    ) {
        val operation = claim.operation
        storageResolver.getPlatformStorage().connection.use { connection ->
            connection.withTransaction {
                renewDeletionLease(connection, claim)
                val alreadyVerified = connection.prepareStatement(
                    "SELECT status FROM data_deletion_steps WHERE operation_id = ? AND asset_id = ? FOR UPDATE"
                ).use { statement ->
                    statement.setObject(1, operation.operationId)
                    statement.setString(2, asset.id)
                    statement.executeQuery().use { resultSet ->
                        check(resultSet.next()) { "Missing deletion step for ${asset.id}" }
                        resultSet.getString(1) == "VERIFIED"
                    }
                }
                if (!alreadyVerified) {
                    connection.prepareStatement(
                        """
                        UPDATE data_deletion_steps
                        SET status = 'RUNNING', attempt_count = attempt_count + 1, last_attempt_at = now(),
                            error_code = NULL
                        WHERE operation_id = ? AND asset_id = ?
                        """.trimIndent()
                    ).use { statement ->
                        statement.setObject(1, operation.operationId)
                        statement.setString(2, asset.id)
                        check(statement.executeUpdate() == 1)
                    }
                    val cutoff = purgeCutoff(connection, operation)
                    val deletedRows = deleteParticipantRows(connection, asset, operation.studyId, participantId, cutoff)
                    val residualRows = countParticipantRows(connection, asset, operation.studyId, participantId, cutoff)
                    check(residualRows == 0L) { "Residual rows remain for registered asset ${asset.id}" }
                    connection.prepareStatement(
                        """
                        UPDATE data_deletion_steps
                        SET status = 'VERIFIED', deleted_rows = COALESCE(deleted_rows, 0) + ?,
                            residual_rows = ?, verified_at = now()
                        WHERE operation_id = ? AND asset_id = ?
                        """.trimIndent()
                    ).use { statement ->
                        statement.setLong(1, deletedRows)
                        statement.setLong(2, residualRows)
                        statement.setObject(3, operation.operationId)
                        statement.setString(4, asset.id)
                        check(statement.executeUpdate() == 1)
                    }
                }
                renewDeletionLease(connection, claim)
                connection.commit()
            }
        }
    }

    fun completeOperation(claim: ClaimedDeletion, participantId: String?) {
        val operation = claim.operation
        storageResolver.requireDeletionStorageColocated(operation.studyId)
        storageResolver.getPlatformStorage().connection.use { connection ->
            connection.withTransaction {
                DeletionStudyFence.exclusive(connection, operation.studyId)
                renewDeletionLease(connection, claim)
                val studyTables = if (operation.mode == DataDeletionMode.STUDY_ERASURE) {
                    reconcileAndLockStudyInventory(connection, claim)
                } else null
                connection.prepareStatement(
                    """
                    UPDATE data_deletion_operations
                    SET status = 'VERIFYING', updated_at = now(),
                        worker_lease_expires_at = now() + (? * interval '1 minute')
                    WHERE operation_id = ? AND status IN ('ERASING', 'VERIFYING')
                      AND worker_lease_token = ?
                    """.trimIndent(),
                ).use { statement ->
                    statement.setLong(1, DELETION_LEASE_MINUTES)
                    statement.setObject(2, operation.operationId)
                    statement.setObject(3, claim.leaseToken)
                    check(statement.executeUpdate() == 1) { "Deletion operation is not finalizable" }
                }
                refreshFinalVerification(connection, claim, participantId, studyTables)
                if (operation.mode == DataDeletionMode.STUDY_ERASURE) {
                    requireStudyInventoryUnchanged(
                        connection,
                        operation.operationId,
                        operation.studyId,
                    )
                }
                recordCompletion(connection, claim, participantId)
                connection.commit()
                logger.info(
                    "data_deletion outcome=completed operation_id={} mode={}",
                    operation.operationId,
                    operation.mode.name,
                )
            }
        }
    }

    private fun markFailed(claim: ClaimedDeletion, exception: Exception) {
        val operationId = claim.operation.operationId
        val failureCode = exception::class.simpleName?.take(120) ?: "DeletionFailure"
        val retrySeconds = if (exception is ConsentCopyPending) 5 else 3600
        storageResolver.getPlatformStorage().connection.use { connection ->
            connection.prepareStatement(
                """
                UPDATE data_deletion_operations
                SET status = 'FAILED', failure_code = ?, updated_at = now(),
                    next_attempt_at = now() + (? * interval '1 second'),
                    worker_lease_token = NULL, worker_lease_expires_at = NULL
                WHERE operation_id = ? AND worker_lease_token = ?
                """.trimIndent()
            ).use { statement ->
                statement.setString(1, failureCode)
                statement.setInt(2, retrySeconds)
                statement.setObject(3, operationId)
                statement.setObject(4, claim.leaseToken)
                if (statement.executeUpdate() != 1) {
                    throw DeletionLeaseLostException(operationId)
                }
            }
        }
        if (exception is ConsentCopyPending) {
            logger.info("data_deletion outcome=consent_copy_pending operation_id={} retry_seconds={}", operationId, retrySeconds)
            return
        }
        logger.error(
            "data_deletion outcome=failed operation_id={} failure_code={} retry_delay=PT1H",
            operationId,
            failureCode,
            exception,
        )
    }

    private fun sha256(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8))
        .joinToString("") { byte -> "%02x".format(byte) }

    private fun recordCompletion(
        connection: Connection,
        claim: ClaimedDeletion,
        participantId: String?,
    ) {
        val operation = claim.operation
        val proofHash = proofHash(connection, operation)
        val completedAt = now()
        connection.prepareStatement(
            """
            INSERT INTO data_deletion_tombstones
                (operation_id, study_ref, participant_ref, mode, registry_version, completed_at, proof_hash)
            VALUES (?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT (operation_id) DO NOTHING
            """.trimIndent()
        ).use { statement ->
            statement.setObject(1, operation.operationId)
            statement.setString(2, LogSanitizer.stableFingerprint(operation.studyId.toString(), "study"))
            statement.setString(3, participantId?.let {
                LogSanitizer.stableFingerprint(it, "participant")
            })
            statement.setString(4, operation.mode.name)
            statement.setInt(5, DataDeletionOrchestrator.REGISTRY_VERSION)
            statement.setObject(6, completedAt)
            statement.setString(7, proofHash)
            statement.executeUpdate()
        }
        connection.prepareStatement(
            """
            UPDATE data_deletion_operations
            SET status = 'COMPLETED', participant_id = NULL, proof_hash = ?,
                completed_at = ?, updated_at = now(), failure_code = NULL,
                worker_lease_token = NULL, worker_lease_expires_at = NULL
            WHERE operation_id = ? AND worker_lease_token = ?
            """.trimIndent()
        ).use { statement ->
            statement.setString(1, proofHash)
            statement.setObject(2, completedAt)
            statement.setObject(3, operation.operationId)
            statement.setObject(4, claim.leaseToken)
            check(statement.executeUpdate() == 1)
        }
    }

    private fun proofHash(connection: Connection, operation: DataDeletionOperation): String {
        val proofMaterial = connection.prepareStatement(
            """
            SELECT asset_id, status, expected_rows, deleted_rows, residual_rows
            FROM data_deletion_steps
            WHERE operation_id = ?
            ORDER BY ordinal
            """.trimIndent()
        ).use { statement ->
            statement.setObject(1, operation.operationId)
            statement.executeQuery().use { resultSet ->
                buildString {
                    append(operation.operationId).append('|')
                    append(operation.studyId).append('|')
                    append(operation.mode.name).append('|').append(DataDeletionOrchestrator.REGISTRY_VERSION)
                    while (resultSet.next()) {
                        val residualRows = resultSet.getObject("residual_rows")
                            ?.let { (it as Number).toLong() }
                        check(
                            resultSet.getString("status") == "VERIFIED"
                                && residualRows != null
                                && residualRows == 0L
                        ) {
                            "Deletion verification is incomplete"
                        }
                        append('|').append(resultSet.getString("asset_id"))
                            .append(':').append(resultSet.getLong("expected_rows"))
                            .append(':').append(resultSet.getLong("deleted_rows"))
                            .append(':').append(residualRows)
                    }
                }
            }
        }
        return sha256(proofMaterial)
    }

    fun persistFailure(claim: ClaimedDeletion, deletionFailure: Exception) {
        val persistenceFailure = runCatching { markFailed(claim, deletionFailure) }.exceptionOrNull() ?: return
        when (persistenceFailure) {
            is DeletionLeaseLostException -> {
                deletionFailure.addSuppressed(persistenceFailure)
                throw persistenceFailure
            }
            is Exception -> throw DeletionRetryStatePersistenceException(
                claim.operation.operationId, persistenceFailure, deletionFailure,
            )
            else -> throw persistenceFailure
        }
    }
}
