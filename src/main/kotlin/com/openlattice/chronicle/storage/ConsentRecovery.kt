package com.openlattice.chronicle.storage

import java.sql.Connection
import java.time.OffsetDateTime
import java.util.UUID

internal class ConsentCopyPending : RuntimeException("Required consent copy pending")

internal object ConsentRecovery {
    /** Caller already locked the unrevoked invitation and authenticated its entire binding. */
    fun activate(connection: Connection, attempt: UUID, replayExpiresAt: OffsetDateTime): Boolean {
        if (!StorageLayout.isModern(connection)) return true
        // The trigger suppresses the pending update until the required writer acknowledges it.
        // A finite receipt is a replay or a V17 grant. Never extend its deadline.
        return connection.prepareStatement(
            """
            WITH activated AS (
                UPDATE participant_form_access_codes SET enrollment_replay_expires_at = ?
                WHERE enrollment_attempt_id = ? AND revoked_at IS NULL AND enrollment_replay_expires_at = 'infinity'
                RETURNING 1
            )
            SELECT EXISTS (SELECT FROM activated) OR EXISTS (
                SELECT FROM participant_form_access_codes WHERE enrollment_attempt_id = ?
                AND revoked_at IS NULL AND isfinite(enrollment_replay_expires_at)
            )
            """.trimIndent(),
        ).use { statement ->
            statement.setObject(1, replayExpiresAt)
            statement.setObject(2, attempt)
            statement.setObject(3, attempt)
            statement.executeQuery().use { rows -> check(rows.next()); rows.getBoolean(1) }
        }
    }

    fun requireWithdrawalCopy(connection: Connection, requestId: UUID, keyId: UUID) {
        if (!StorageLayout.isModern(connection)) return
        connection.prepareStatement("SELECT public.chronicle_withdrawal_durable(?, ?)").use { statement ->
            statement.setObject(1, requestId)
            statement.setObject(2, keyId)
            statement.executeQuery().use { rows ->
                if (!rows.next() || !rows.getBoolean(1)) throw ConsentCopyPending()
            }
        }
    }

    fun eraseStorage(connection: Connection, operationId: UUID, leaseToken: UUID) {
        if (!StorageLayout.isModern(connection)) return
        check(!connection.autoCommit)
        val trims = sensorPurgeTrims(connection, operationId, leaseToken)
        connection.prepareStatement("SELECT public.chronicle_erase_durable_storage(?, ?, ?::jsonb)").use { statement ->
            statement.setObject(1, operationId)
            statement.setObject(2, leaseToken)
            statement.setString(3, trims)
            statement.executeQuery().use { rows -> check(rows.next() && rows.getString(1) != null) }
        }
    }
}

/** Only fixed server SQL passes here. Values are bound separately. */
internal fun Connection.prepareCredentialStatement(sql: String) = prepareStatement(
    if (StorageLayout.isModern(this)) sql.replace(Regex("\\brevoked\\b"), "is_revoked")
        .replace("already_withdrawn", "is_already_withdrawn")
        .replace("acknowledgment.recorded_at", "acknowledgment.received_at")
    else sql,
)
