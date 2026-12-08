package com.openlattice.chronicle.services.delete

import com.openlattice.chronicle.services.participantaccess.EnrollmentAccessCodeRepository
import com.openlattice.chronicle.services.participantaccess.ParticipantAccessCodeRevocationScope
import com.openlattice.chronicle.storage.rls.RLSConnectionCustomizer
import java.sql.Connection
import java.time.OffsetDateTime
import java.util.UUID

internal fun revokeParticipantFormAccess(
    connection: Connection,
    studyId: UUID,
    participantId: String,
    revokedAt: OffsetDateTime,
    mode: DataDeletionMode,
) {
    // A purge leaves the device enrolled; revoking its enrollment code would fail every later acknowledgment.
    val scope = if (mode == DataDeletionMode.COLLECTED_DATA_PURGE) {
        ParticipantAccessCodeRevocationScope.KeepExchangedEnrollment
    } else {
        ParticipantAccessCodeRevocationScope.All
    }
    EnrollmentAccessCodeRepository(connection).revoke(
        studyId, participantId, revokedAt, scope,
    )
    connection.prepareStatement(
        """
        UPDATE participant_form_sessions
        SET revoked_at = COALESCE(revoked_at, ?)
        WHERE study_id = ? AND participant_id = ? AND revoked_at IS NULL
        """.trimIndent()
    ).use { statement ->
        statement.setObject(1, revokedAt)
        statement.setObject(2, studyId)
        statement.setString(3, participantId)
        statement.executeUpdate()
    }
}

internal fun revokeStudyFormAccess(
    connection: Connection,
    operationId: UUID,
    studyId: UUID,
    revokedAt: OffsetDateTime,
) = RLSConnectionCustomizer.withRestoredAdminTransactionContext(connection) {
    // Existing quarantines hide form credentials even from ordinary admins. Each overlapping
    // operation must record its own claims before cancellation can restore workflow changes.
    RLSConnectionCustomizer.setDeletionWorkerContext(connection, transactionLocal = true)
    recordStudyFormAccessRevocations(
        connection,
        operationId,
        studyId,
        "ACCESS_CODE",
        "participant_form_access_codes",
        "access_code_id",
        revokedAt,
    )
    connection.prepareStatement(
        """
        UPDATE participant_form_access_codes
        SET revoked_at = COALESCE(revoked_at, ?)
        WHERE study_id = ? AND revoked_at IS NULL
        """.trimIndent()
    ).use { statement ->
        statement.setObject(1, revokedAt)
        statement.setObject(2, studyId)
        statement.executeUpdate()
    }
    recordStudyFormAccessRevocations(
        connection,
        operationId,
        studyId,
        "SESSION",
        "participant_form_sessions",
        "session_id",
        revokedAt,
    )
    connection.prepareStatement(
        """
        UPDATE participant_form_sessions
        SET revoked_at = COALESCE(revoked_at, ?)
        WHERE study_id = ? AND revoked_at IS NULL
        """.trimIndent()
    ).use { statement ->
        statement.setObject(1, revokedAt)
        statement.setObject(2, studyId)
        statement.executeUpdate()
    }
}

private fun recordStudyFormAccessRevocations(
    connection: Connection,
    operationId: UUID,
    studyId: UUID,
    resourceKind: String,
    sourceTable: String,
    resourceIdColumn: String,
    revokedAt: OffsetDateTime,
) {
    require(resourceKind == "ACCESS_CODE" || resourceKind == "SESSION")
    require(
        (sourceTable == "participant_form_access_codes" && resourceIdColumn == "access_code_id") ||
            (sourceTable == "participant_form_sessions" && resourceIdColumn == "session_id")
    )
    connection.prepareStatement(
        """
        WITH baseline AS (
            SELECT DISTINCT ON (resource_id) resource_id, original_revoked_at
            FROM data_deletion_form_access_revocations
            WHERE resource_kind = ?
            ORDER BY resource_id, created_at, operation_id
        )
        INSERT INTO data_deletion_form_access_revocations (
            operation_id, study_id, resource_kind, resource_id,
            original_revoked_at, revoked_at
        )
        SELECT ?, ?, ?, source.$resourceIdColumn,
               CASE
                   WHEN baseline.resource_id IS NOT NULL THEN baseline.original_revoked_at
                   ELSE source.revoked_at
               END,
               COALESCE(source.revoked_at, ?)
        FROM $sourceTable AS source
        LEFT JOIN baseline ON baseline.resource_id = source.$resourceIdColumn
        WHERE source.study_id = ?
        ON CONFLICT (operation_id, resource_kind, resource_id) DO NOTHING
        """.trimIndent(),
    ).use { statement ->
        statement.setString(1, resourceKind)
        statement.setObject(2, operationId)
        statement.setObject(3, studyId)
        statement.setString(4, resourceKind)
        statement.setObject(5, revokedAt)
        statement.setObject(6, studyId)
        statement.executeUpdate()
    }
}

internal fun restoreCancelledStudyFormAccess(connection: Connection, studyId: UUID) {
    restoreCancelledStudyFormAccessKind(
        connection,
        studyId,
        "ACCESS_CODE",
        "participant_form_access_codes",
        "access_code_id",
    )
    restoreCancelledStudyFormAccessKind(
        connection,
        studyId,
        "SESSION",
        "participant_form_sessions",
        "session_id",
    )
    connection.prepareStatement(
        """
        DELETE FROM data_deletion_form_access_revocations AS claim
        USING data_deletion_operations AS operation
        WHERE claim.operation_id = operation.operation_id
          AND claim.study_id = ?
          AND operation.mode = 'STUDY_ERASURE'
          AND operation.status = 'CANCELLED'
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, studyId)
        statement.executeUpdate()
    }
}

private fun restoreCancelledStudyFormAccessKind(
    connection: Connection,
    studyId: UUID,
    resourceKind: String,
    targetTable: String,
    resourceIdColumn: String,
) {
    require(resourceKind == "ACCESS_CODE" || resourceKind == "SESSION")
    require(
        (targetTable == "participant_form_access_codes" && resourceIdColumn == "access_code_id") ||
            (targetTable == "participant_form_sessions" && resourceIdColumn == "session_id")
    )
    connection.prepareStatement(
        """
        WITH restorable AS (
            SELECT claim.resource_id,
                   max(claim.original_revoked_at) AS original_revoked_at,
                   min(claim.revoked_at) AS workflow_revoked_at
            FROM data_deletion_form_access_revocations AS claim
            JOIN data_deletion_operations AS operation
              ON operation.operation_id = claim.operation_id
             AND operation.study_id = claim.study_id
            WHERE claim.study_id = ?
              AND claim.resource_kind = ?
              AND operation.mode = 'STUDY_ERASURE'
              AND operation.status = 'CANCELLED'
              AND NOT EXISTS (
                  SELECT 1
                  FROM data_deletion_form_access_revocations AS other_claim
                  JOIN data_deletion_operations AS other_operation
                    ON other_operation.operation_id = other_claim.operation_id
                   AND other_operation.study_id = other_claim.study_id
                  WHERE other_claim.resource_kind = claim.resource_kind
                    AND other_claim.resource_id = claim.resource_id
                    AND other_operation.status <> 'CANCELLED'
              )
            GROUP BY claim.resource_id
        )
        UPDATE $targetTable AS target
        SET revoked_at = restorable.original_revoked_at
        FROM restorable
        WHERE target.$resourceIdColumn = restorable.resource_id
          AND target.study_id = ?
          AND target.revoked_at IS NOT DISTINCT FROM restorable.workflow_revoked_at
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, studyId)
        statement.setString(2, resourceKind)
        statement.setObject(3, studyId)
        statement.executeUpdate()
    }
}
