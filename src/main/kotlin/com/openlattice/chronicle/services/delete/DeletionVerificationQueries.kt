package com.openlattice.chronicle.services.delete

import com.openlattice.chronicle.services.apikeys.ApiKeyService
import com.openlattice.chronicle.storage.ChroniclePostgresTables.Companion.UPLOAD_BUFFER
import com.openlattice.chronicle.storage.DeletionTableLockOrder
import com.openlattice.chronicle.storage.PostgresColumns
import java.sql.Connection
import java.sql.PreparedStatement
import java.time.OffsetDateTime
import java.util.UUID

internal val SQL_IDENTIFIER = Regex("^[a-z][a-z0-9_]*$")

// How long an erased device key can still learn ERASED, counted from erasure.
internal const val ERASED_DEVICE_KEY_TOMBSTONE_DAYS = 365

internal const val DELETION_LEASE_MINUTES = 30L

private val STUDY_ERASURE_EXCLUSIONS = setOf(
    "consent_recovery_outbox",
    "audit",
    "audit_buffer",
    "study_settings_audit",
    "participant_collection_acknowledgment",
    "study_lifecycle_events",
    "data_deletion_operations",
    "data_deletion_steps",
    "data_deletion_tombstones",
    "data_deletion_form_access_revocations",
    "data_deletion_audit_outbox",
)

internal fun nextStepOrdinal(connection: Connection, operationId: UUID): Int =
    connection.prepareStatement(
        "SELECT COALESCE(MAX(ordinal), -1) + 1 FROM data_deletion_steps WHERE operation_id = ?",
    ).use { statement ->
        statement.setObject(1, operationId)
        statement.executeQuery().use { resultSet ->
            check(resultSet.next()) { "Unable to allocate study erasure step ordinals" }
            resultSet.getInt(1)
        }
    }

private fun deleteEnrollment(connection: Connection, studyId: UUID, participantId: String) {
    connection.prepareStatement(
        "DELETE FROM study_participants WHERE study_id = ? AND participant_id = ?"
    ).use { statement ->
        statement.setObject(1, studyId)
        statement.setString(2, participantId)
        statement.executeUpdate()
    }
}

/**
 * Re-run the physical sweep and live counts immediately before the proof
 * transaction commits. The V68 mutation barrier prevents inserts/updates
 * while an operation is ERASING/VERIFYING, so these observations cannot be
 * invalidated behind the tombstone.
 */
internal fun refreshFinalVerification(
    connection: Connection,
    claim: ClaimedDeletion,
    participantId: String?,
    studyTables: List<String>?,
) {
    val operation = claim.operation
    if (operation.mode == DataDeletionMode.STUDY_ERASURE) {
        val tables = requireNotNull(studyTables)
        tables.forEach { tableName ->
            renewDeletionLease(connection, claim)
            val assetId = "study-table:$tableName"
            val deletedRows = deleteStudyRows(connection, tableName, operation.studyId)
            val residualRows = countStudyRowsForErasure(connection, tableName, operation.studyId)
            check(residualRows == 0L) { "Residual rows remain for study asset $tableName" }
            recordFinalVerification(
                connection,
                operation.operationId,
                assetId,
                deletedRows,
                residualRows,
            )
        }
        renewDeletionLease(connection, claim)
        return
    }

    val subjectId = requireNotNull(participantId)
    val cutoff = purgeCutoff(connection, operation)
    ChronicleDataAssetRegistry.assetsFor(operation.mode, connection).forEach { asset ->
        renewDeletionLease(connection, claim)
        val deletedRows = deleteParticipantRows(connection, asset, operation.studyId, subjectId, cutoff)
        val residualRows = countParticipantRows(connection, asset, operation.studyId, subjectId, cutoff)
        check(residualRows == 0L) { "Residual rows remain for registered asset ${asset.id}" }
        recordFinalVerification(
            connection,
            operation.operationId,
            asset.id,
            deletedRows,
            residualRows,
        )
    }
    renewDeletionLease(connection, claim)
    if (operation.mode == DataDeletionMode.WITHDRAW_AND_ERASE) {
        deleteEnrollment(connection, operation.studyId, subjectId)
        tombstoneDeviceKeys(connection, operation.studyId, subjectId, operation.mode)
        connection.prepareStatement("DELETE FROM api_keys WHERE study_id = ? AND participant_id = ?").use { statement ->
            statement.setObject(1, operation.studyId)
            statement.setString(2, subjectId)
            statement.executeUpdate()
        }
    }
}

/**
 * Run at erasure, never at quarantine: during the quarantine the phone keeps polling with its live
 * key and learns NOT_ENROLLED. Every device key (live, revoked or expired) of the participant, or of
 * the whole study when [participantId] is null, leaves only its hash, kind and expiry in
 * erased_device_key_tombstones, so a phone offline through the quarantine still reads NOT_ENROLLED.
 * The tombstone lives [ERASED_DEVICE_KEY_TOMBSTONE_DAYS] from erasure, whatever the key's own expiry:
 * a key that expired during the quarantine or a hold still learns its terminal status.
 * The caller deletes the api_keys rows in the same transaction. Each hash is first locked, in hash
 * order, with the lock key installation holds, so no device can take over the material meanwhile.
 */
private fun tombstoneDeviceKeys(connection: Connection, studyId: UUID, participantId: String?, mode: DataDeletionMode) {
    connection.prepareStatement(
        """
        SELECT DISTINCT key_hash FROM api_keys
        WHERE study_id = ? AND (?::text IS NULL OR participant_id = ?::text)
          AND participant_id IS NOT NULL AND random_device_id IS NOT NULL
        ORDER BY key_hash
        """.trimIndent()
    ).use { statement ->
        statement.setObject(1, studyId)
        statement.setString(2, participantId)
        statement.setString(3, participantId)
        statement.executeQuery().use { resultSet -> buildList { while (resultSet.next()) add(resultSet.getString(1)) } }
    }.forEach { keyHash ->
        connection.prepareStatement(ApiKeyService.LOCK_KEY_MATERIAL_SQL).use { statement ->
            statement.setString(1, keyHash)
            statement.execute()
        }
    }
    connection.prepareStatement(
        """
        INSERT INTO erased_device_key_tombstones (key_hash, kind, expires_at)
        SELECT DISTINCT key_hash, ?, now() + interval '$ERASED_DEVICE_KEY_TOMBSTONE_DAYS days'
        FROM api_keys
        WHERE study_id = ? AND (?::text IS NULL OR participant_id = ?::text)
          AND participant_id IS NOT NULL AND random_device_id IS NOT NULL
        ON CONFLICT (key_hash) DO NOTHING
        """.trimIndent()
    ).use { statement ->
        statement.setString(1, mode.name)
        statement.setObject(2, studyId)
        statement.setString(3, participantId)
        statement.setString(4, participantId)
        statement.executeUpdate()
    }
}

internal fun reconcileAndLockStudyInventory(
    connection: Connection,
    claim: ClaimedDeletion,
): List<String> {
    val operation = claim.operation
    val discoveredTables = discoverStudyTablesForErasure(connection, operation.studyId)
    val recordedTables = readStudyStepTables(connection, operation.operationId)
    val disappearedTables = recordedTables - discoveredTables.toSet()
    check(disappearedTables.isEmpty()) {
        "Study erasure inventory lost registered tables: ${disappearedTables.sorted().joinToString(",")}"
    }

    val missingTables = discoveredTables.filterNot(recordedTables::contains)
    if (missingTables.isNotEmpty()) {
        val nextOrdinal = nextStepOrdinal(connection, operation.operationId)
        missingTables.forEachIndexed { index, tableName ->
            insertStudyStep(
                connection,
                operation.operationId,
                operation.studyId,
                tableName,
                nextOrdinal + index,
                countStudyRowsForErasure(connection, tableName, operation.studyId),
            )
        }
    }

    // ACCESS SHARE protects the table inventory from DDL. The exclusive study fence
    // and mutation barrier protect the erased study without blocking other studies' writes.
    discoveredTables.sortedWith(DeletionTableLockOrder.comparator).forEach { tableName ->
        requireTrustedStudyTable(tableName)
        lockStudyTableForErasure(connection, tableName, operation.studyId)
    }

    val lockedInventory = discoverStudyTablesForErasure(connection, operation.studyId)
    check(lockedInventory == discoveredTables) {
        "Study erasure inventory changed while final verification locks were acquired"
    }
    check(readStudyStepTables(connection, operation.operationId) == discoveredTables.toSet()) {
        "Study erasure steps do not exactly match the locked table inventory"
    }
    return discoveredTables
}

private fun readStudyStepTables(connection: Connection, operationId: UUID): Set<String> =
    connection.prepareStatement(
        """
        SELECT asset_id
        FROM data_deletion_steps
        WHERE operation_id = ?
          AND (asset_id LIKE 'storage:%' AND status = 'VERIFIED' AND residual_rows = 0) IS NOT TRUE
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, operationId)
        statement.executeQuery().use { resultSet ->
            buildSet {
                while (resultSet.next()) {
                    val assetId = resultSet.getString("asset_id")
                    check(assetId.startsWith("study-table:")) { "Invalid study erasure asset" }
                    val tableName = assetId.removePrefix("study-table:")
                    requireTrustedStudyTable(tableName)
                    add(tableName)
                }
            }
        }
    }

internal fun requireStudyInventoryUnchanged(
    connection: Connection,
    operationId: UUID,
    studyId: UUID,
) {
    val currentTables = discoverStudyTablesForErasure(connection, studyId).toSet()
    check(readStudyStepTables(connection, operationId) == currentTables) {
        "Study erasure inventory changed before proof creation"
    }
}

private fun recordFinalVerification(
    connection: Connection,
    operationId: UUID,
    assetId: String,
    deletedRows: Long,
    residualRows: Long,
) {
    connection.prepareStatement(
        """
        UPDATE data_deletion_steps
        SET status = 'VERIFIED',
            deleted_rows = COALESCE(deleted_rows, 0) + ?,
            residual_rows = ?,
            verified_at = now()
        WHERE operation_id = ? AND asset_id = ?
        """.trimIndent(),
    ).use { statement ->
        statement.setLong(1, deletedRows)
        statement.setLong(2, residualRows)
        statement.setObject(3, operationId)
        statement.setString(4, assetId)
        check(statement.executeUpdate() == 1) { "Missing deletion step for $assetId" }
    }
}

internal fun renewDeletionLease(connection: Connection, claim: ClaimedDeletion) {
    connection.createStatement().use { it.execute("SET LOCAL statement_timeout = 0") }
    connection.prepareStatement(
        """
        UPDATE data_deletion_operations
        SET worker_lease_expires_at = now() + (? * interval '1 minute'),
            updated_at = now()
        WHERE operation_id = ?
          AND worker_lease_token = ?
          AND status IN ('ERASING', 'VERIFYING')
        """.trimIndent(),
    ).use { statement ->
        statement.setLong(1, DELETION_LEASE_MINUTES)
        statement.setObject(2, claim.operation.operationId)
        statement.setObject(3, claim.leaseToken)
        if (statement.executeUpdate() != 1) {
            throw DeletionLeaseLostException(claim.operation.operationId)
        }
    }
}

internal fun insertStep(
    connection: Connection,
    operationId: UUID,
    studyId: UUID,
    asset: ParticipantDataAsset,
    ordinal: Int,
    expectedRows: Long,
) {
    connection.prepareStatement(
        """
        INSERT INTO data_deletion_steps
            (operation_id, study_id, asset_id, ordinal, status, expected_rows)
        VALUES (?, ?, ?, ?, 'PENDING', ?)
        """.trimIndent()
    ).use { statement ->
        statement.setObject(1, operationId)
        statement.setObject(2, studyId)
        statement.setString(3, asset.id)
        statement.setInt(4, ordinal)
        statement.setLong(5, expectedRows)
        check(statement.executeUpdate() == 1)
    }
}

internal fun insertStudyStep(
    connection: Connection,
    operationId: UUID,
    studyId: UUID,
    tableName: String,
    ordinal: Int,
    expectedRows: Long,
) {
    requireTrustedStudyTable(tableName)
    connection.prepareStatement(
        """
        INSERT INTO data_deletion_steps
            (operation_id, study_id, asset_id, ordinal, status, expected_rows)
        VALUES (?, ?, ?, ?, 'PENDING', ?)
        """.trimIndent()
    ).use { statement ->
        statement.setObject(1, operationId)
        statement.setObject(2, studyId)
        statement.setString(3, "study-table:$tableName")
        statement.setInt(4, ordinal)
        statement.setLong(5, expectedRows)
        check(statement.executeUpdate() == 1)
    }
}

internal fun discoverStudyTables(connection: Connection): List<String> =
    connection.prepareStatement(
        """
        SELECT columns.table_name
        FROM information_schema.columns columns
        JOIN information_schema.tables tables
          ON tables.table_schema = columns.table_schema
         AND tables.table_name = columns.table_name
        WHERE columns.table_schema = current_schema()
          AND columns.column_name = 'study_id'
          AND tables.table_type = 'BASE TABLE'
        """.trimIndent()
    ).use { statement ->
        statement.executeQuery().use { resultSet ->
            buildList {
                while (resultSet.next()) {
                    val tableName = resultSet.getString("table_name")
                    if (tableName !in STUDY_ERASURE_EXCLUSIONS) {
                        check(SQL_IDENTIFIER.matches(tableName)) {
                            "Study erasure found an untrusted study-scoped table identifier"
                        }
                        add(tableName)
                    }
                }
            }.distinct().sortedWith(
                compareBy<String> { studyTablePriority(it) }.thenBy { it }
            )
        }
    }

private fun discoverStudyTablesForErasure(
    connection: Connection,
    studyId: UUID,
): List<String> =
    connection.prepareStatement(
        "SELECT table_name FROM chronicle_discover_study_erasure_tables(?)"
    ).use { statement ->
        statement.setObject(1, studyId)
        statement.executeQuery().use { resultSet ->
            buildList {
                while (resultSet.next()) {
                    val tableName = resultSet.getString("table_name")
                    check(SQL_IDENTIFIER.matches(tableName)) {
                        "Study erasure found an untrusted study-scoped table identifier"
                    }
                    add(tableName)
                }
            }.distinct().sortedWith(
                compareBy<String> { studyTablePriority(it) }.thenBy { it }
            )
        }
    }

private fun lockStudyTableForErasure(
    connection: Connection,
    tableName: String,
    studyId: UUID,
) {
    connection.prepareStatement(
        "SELECT chronicle_lock_study_table_for_erasure(?, ?)"
    ).use { statement ->
        statement.setString(1, tableName)
        statement.setObject(2, studyId)
        statement.executeQuery().use { resultSet ->
            check(resultSet.next()) { "Study table lock was not acquired for $tableName" }
        }
    }
}

private fun studyTablePriority(tableName: String): Int = when (tableName) {
    "jobs" -> 90
    "participant_purge_cutoffs" -> 111
    "upload_diagnostic_erasures" -> 110 // Sweep after upload_diagnostics creates its tombstones.
    "participant_form_submission_receipts" -> 470
    "participant_form_sessions" -> 480
    "participant_form_access_codes" -> 490
    "questionnaires" -> 800
    "organization_studies" -> 900
    "study_participants" -> 910
    "study_limits" -> 920
    "studies" -> 1_000
    else -> 100
}

internal fun requireTrustedStudyTable(tableName: String) {
    require(SQL_IDENTIFIER.matches(tableName) && tableName !in STUDY_ERASURE_EXCLUSIONS) {
        "Untrusted or retained study table"
    }
}

internal fun countParticipantRows(
    connection: Connection,
    asset: ParticipantDataAsset,
    studyId: UUID,
    participantId: String,
    cutoff: OffsetDateTime? = null,
): Long {
    return connection.participantErasureStatement(asset, studyId, participantId, ParticipantAssetOperation.COUNT, cutoff).use { statement ->
        statement.executeQuery().use { resultSet ->
            check(resultSet.next()) { "No count returned for registered asset ${asset.id}" }
            resultSet.getLong(1)
        }
    }
}

internal fun deleteParticipantRows(
    connection: Connection,
    asset: ParticipantDataAsset,
    studyId: UUID,
    participantId: String,
    cutoff: OffsetDateTime? = null,
): Long {
    if (cutoff != null && asset.tableName == UPLOAD_BUFFER.name) {
        BufferedUploadPurgeRepository(connection).retain(studyId, participantId, cutoff)
    }
    return connection.participantErasureStatement(asset, studyId, participantId, ParticipantAssetOperation.DELETE, cutoff).use { statement ->
        statement.executeUpdate().toLong()
    }
}

internal fun purgeCutoff(connection: Connection, operation: DataDeletionOperation): OffsetDateTime? {
    if (operation.mode != DataDeletionMode.COLLECTED_DATA_PURGE) return null
    return connection.prepareStatement("SELECT started_at FROM data_deletion_operations WHERE operation_id = ?").use {
        it.setObject(1, operation.operationId)
        it.executeQuery().use { rows ->
            check(rows.next()) { "Purge operation is missing" }
            checkNotNull(rows.getObject(1, OffsetDateTime::class.java)) { "Purge watermark is missing" }
        }
    }
}

private fun Connection.participantErasureStatement(
    asset: ParticipantDataAsset,
    studyId: UUID,
    participantId: String,
    action: ParticipantAssetOperation,
    cutoff: OffsetDateTime?,
): PreparedStatement {
    val captureTime = cutoff?.let { asset.captureTimeSql }
    return prepareStatement(participantErasureSql(asset, action, cutoff)).apply {
        bindErasureStudyId(studyId)
        setString(2, participantId)
        if (captureTime != null) setObject(3, cutoff)
    }
}

/** The erasure SQL for one participant's rows of [asset]: study, participant, then the cutoff when it has a capture time. */
internal fun participantErasureSql(
    asset: ParticipantDataAsset,
    action: ParticipantAssetOperation,
    cutoff: OffsetDateTime?,
): String {
    val captureTime = cutoff?.let { asset.captureTimeSql }
    val purgePredicate = when {
        cutoff != null && asset.tableName == UPLOAD_BUFFER.name ->
            " AND jsonb_array_length(${PostgresColumns.UPLOAD_DATA.name}) = 0"
        captureTime != null -> " AND ($captureTime IS NULL OR $captureTime < ?)"
        else -> ""
    }
    return ChronicleDataAssetRegistry.participantStatement(asset, action) + purgePredicate
}

internal fun studyRowCountSql(tableName: String): String = "SELECT COUNT(*) FROM $tableName WHERE $STUDY_ERASURE_PREDICATE"

internal fun countStudyRows(connection: Connection, tableName: String, studyId: UUID): Long {
    requireTrustedStudyTable(tableName)
    return connection.prepareStatement(studyRowCountSql(tableName)).use { statement ->
        statement.bindErasureStudyId(studyId)
        statement.executeQuery().use { resultSet ->
            check(resultSet.next()) { "No count returned for study asset $tableName" }
            resultSet.getLong(1)
        }
    }
}

internal fun countStudyRowsForErasure(
    connection: Connection,
    tableName: String,
    studyId: UUID,
): Long {
    requireTrustedStudyTable(tableName)
    return connection.prepareStatement(
        "SELECT chronicle_count_study_rows_for_erasure(?, ?)"
    ).use { statement ->
        statement.setString(1, tableName)
        statement.setObject(2, studyId)
        statement.executeQuery().use { resultSet ->
            check(resultSet.next()) { "No verification count returned for study asset $tableName" }
            resultSet.getLong(1)
        }
    }
}

internal fun deleteStudyRows(connection: Connection, tableName: String, studyId: UUID): Long {
    requireTrustedStudyTable(tableName)
    if (tableName == "api_keys") tombstoneDeviceKeys(connection, studyId, null, DataDeletionMode.STUDY_ERASURE)
    return connection.prepareStatement(
        "SELECT chronicle_delete_study_rows(?, ?)"
    ).use { statement ->
        statement.setString(1, tableName)
        statement.setObject(2, studyId)
        statement.executeQuery().use { resultSet ->
            check(resultSet.next()) { "No deletion count returned for study asset $tableName" }
            resultSet.getLong(1)
        }
    }
}
