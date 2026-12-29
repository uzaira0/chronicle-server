package com.openlattice.chronicle.storage

import com.openlattice.chronicle.services.upload.requireUploadRow
import com.openlattice.chronicle.sources.SourceDeviceType
import com.openlattice.chronicle.study.DeviceSharingAnswer
import com.openlattice.chronicle.study.DeviceSharingStatus
import com.openlattice.chronicle.study.SilenceFormAnswer
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.sql.Connection
import java.sql.PreparedStatement
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/**
 * Writes `participant_history` (storage-bootstrap/fresh.sql) in the caller's transaction. Status changes are written
 * by the table's trigger; this class writes what only the server sees: the shared-phone answer at enrollment and
 * later, a different phone model under the same enrollment, and silence form answers.
 */
internal class ParticipantHistoryRepository(private val connection: Connection) {
    /** Read only this enrollment's answer, using the same order as the sharing history export. */
    fun isShared(studyId: UUID, participantId: String, device: UUID): Boolean = connection.prepareStatement(
        """
        WITH sharing_history AS (
            SELECT * FROM participant_history
            WHERE study_id = ? AND participant_id = ? AND random_device_id = ? AND event_kind = 'SHARED_DEVICE'
        ), $SHARING_TIMES_SQL
        SELECT value_after FROM sharing_times
        ORDER BY effective_at DESC, recorded_at DESC, history_id DESC LIMIT 1
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, studyId)
        statement.setString(2, participantId)
        statement.setObject(3, device)
        statement.executeQuery().use { it.next() && it.getString(1) == DeviceSharingStatus.SHARED.wireValue }
    }

    fun recordSharedDevice(
        studyId: UUID, participantId: String, randomDeviceId: UUID?, platform: SourceDeviceType?, sharedDevice: Boolean,
        answeredAt: OffsetDateTime,
    ) {
        val after = (if (sharedDevice) DeviceSharingStatus.SHARED else DeviceSharingStatus.NON_SHARED).wireValue
        connection.prepareStatement(INSERT_SHARED_DEVICE_SQL).use { ps ->
            ps.setObject(1, studyId)
            ps.setString(2, participantId)
            ps.setObject(3, randomDeviceId)
            ps.setObject(4, answeredAt)
            ps.setString(5, platform?.let(::platformName))
            ps.setString(6, after)
            ps.setObject(7, studyId)
            ps.setString(8, participantId)
            // Settings has no form ID. Keep different answers even when the phone reports the same time.
            ps.setObject(9, historyId(studyId, participantId, randomDeviceId, "sharing:$platform:${answeredAt.toInstant()}:$after"))
            ps.executeUpdate()
        }
    }

    fun recordDeviceSharing(studyId: UUID, participantId: String, randomDeviceId: UUID, answer: DeviceSharingAnswer) =
        recordSharedDevice(studyId, participantId, randomDeviceId, null, answer.sharedDevice, answer.answeredAt)

    fun recordSilenceForm(studyId: UUID, participantId: String, randomDeviceId: UUID, answer: SilenceFormAnswer) {
        requireUploadRow(answer.formId.codePointCount(0, answer.formId.length) <= MAX_FORM_ID_LENGTH) { "formId is too long" }
        val id = historyId(studyId, participantId, randomDeviceId, "silence:${answer.formId}")
        fun PreparedStatement.bindAnswer() {
            setObject(1, studyId)
            setString(2, participantId)
            setObject(3, randomDeviceId)
            setObject(4, answer.answeredAt)
            setString(5, answer.silentSince.withOffsetSameInstant(ZoneOffset.UTC).toString())
            setString(6, answer.detail?.takeIf { it.isNotBlank() }?.let { "${answer.reason.name}: $it" } ?: answer.reason.name)
            setObject(7, id)
        }
        val inserted = connection.prepareStatement(INSERT_SILENCE_FORM_SQL).use { ps ->
            ps.bindAnswer()
            ps.executeUpdate()
        }
        // A concurrent insert can win after the INSERT snapshot. Read the committed answer in a new statement.
        if (inserted == 0) connection.prepareStatement(MATCH_SILENCE_FORM_SQL).use { ps ->
            ps.bindAnswer()
            requireUploadRow(ps.executeQuery().use { it.next() }) { "Different answer for an existing silence form" }
        }
    }

    /**
     * Records [model] (the `X-Chronicle-Device-Model` header) as the device's model. A model that differs from the one
     * the device last reported is a different phone under the same enrollment (a restored backup); the first model a
     * device reports is only stored, also when enrollment recorded a generic name such as the iPhone's "iPhone".
     */
    fun recordDeviceModel(studyId: UUID, participantId: String, randomDeviceId: UUID, model: String) {
        connection.prepareStatement(RECORD_DEVICE_MODEL_SQL).use { ps ->
            ps.setObject(1, studyId)
            ps.setString(2, participantId)
            ps.setObject(3, randomDeviceId)
            ps.setString(4, model)
            ps.setString(5, model)
            ps.setString(6, model)
            ps.setString(7, model)
            ps.executeUpdate()
        }
    }

    companion object {
        const val MAX_DEVICE_MODEL_LENGTH = 128
        private const val MAX_FORM_ID_LENGTH = 128

        private fun historyId(studyId: UUID, participantId: String, device: UUID?, key: String): UUID {
            val scope = "$studyId:$device:${participantId.length}:$participantId:$key"
            val bytes = ByteBuffer.wrap(MessageDigest.getInstance("SHA-256").digest(scope.toByteArray()))
            return UUID(bytes.long, bytes.long)
        }

        private fun platformName(type: SourceDeviceType) = when (type) {
            SourceDeviceType.Android -> "android"
            SourceDeviceType.Ios -> "ios"
            SourceDeviceType.None -> null
        }

        /**
         * Both history writes and period downloads use these effective times for the scoped sharing_history rows.
         * Phones send changes in order. A future-dated answer must already have happened by upload and by any
         * subsequent correction from that phone. Keep the reported time in history and adjust only this projection.
         * Only enrollment carries a platform. A phone using the whole-second HTTP Date can report its first
         * change a fraction before enrollment, so floor changes in that second to the preceding enrollment time.
         */
        val SHARING_TIMES_SQL = """
            reported AS (
                SELECT h.participant_id, h.random_device_id, h.recorded_at, h.history_id, h.value_after,
                       greatest(h.occurred_at, max(h.occurred_at) FILTER (WHERE h.platform IS NOT NULL) OVER (
                           PARTITION BY h.participant_id, h.random_device_id, date_trunc('second', h.occurred_at)
                           ORDER BY h.recorded_at, h.history_id
                       )) AS answered_at
                FROM sharing_history h
            ),
            sharing_times AS (
                SELECT participant_id, recorded_at, history_id, value_after,
                       CASE WHEN answered_at <= recorded_at THEN answered_at
                            ELSE min(least(answered_at, recorded_at)) OVER (
                                PARTITION BY participant_id, random_device_id
                                ORDER BY recorded_at DESC, history_id DESC ROWS UNBOUNDED PRECEDING
                            ) END AS effective_at
                FROM reported
            )
        """.trimIndent()

        /** The previous answer of the participant is the value before. */
        private val INSERT_SHARED_DEVICE_SQL = """
            INSERT INTO participant_history (study_id, participant_id, random_device_id, occurred_at, event_kind, platform,
                                             value_after, value_before, history_id)
            VALUES (?, ?, ?, ?, 'SHARED_DEVICE', ?, ?, (
                WITH sharing_history AS (
                    SELECT * FROM participant_history
                    WHERE study_id = ? AND participant_id = ? AND event_kind = 'SHARED_DEVICE'
                ), $SHARING_TIMES_SQL
                SELECT value_after FROM sharing_times
                ORDER BY effective_at DESC, recorded_at DESC, history_id DESC LIMIT 1
            ), ?)
            ON CONFLICT (history_id) DO NOTHING
        """.trimIndent()

        private val INSERT_SILENCE_FORM_SQL = """
            INSERT INTO participant_history (study_id, participant_id, random_device_id, occurred_at, event_kind,
                                             value_before, value_after, history_id)
            VALUES (?, ?, ?, ?, 'SILENCE_FORM', ?, ?, ?)
            ON CONFLICT (history_id) DO NOTHING
        """.trimIndent()

        private val MATCH_SILENCE_FORM_SQL = """
            SELECT FROM participant_history
            WHERE study_id = ? AND participant_id = ? AND random_device_id = ? AND occurred_at = ?
              AND event_kind = 'SILENCE_FORM' AND value_before = ? AND value_after = ? AND history_id = ?
        """.trimIndent()

        /** Every statement in one WITH reads the same snapshot, so the new model is bound again for the history row. */
        private val RECORD_DEVICE_MODEL_SQL = """
            WITH previous AS (
                SELECT study_id, participant_id, random_device_id, reported_model, device_type FROM devices
                WHERE study_id = ? AND participant_id = ? AND random_device_id = ? FOR UPDATE
            ), changed AS (
                UPDATE devices d SET model = ?, reported_model = ? FROM previous p
                WHERE d.study_id = p.study_id AND d.random_device_id = p.random_device_id
                  AND p.reported_model IS DISTINCT FROM ?
                RETURNING p.study_id, p.participant_id, p.random_device_id, p.reported_model AS model, p.device_type
            )
            INSERT INTO participant_history (study_id, participant_id, random_device_id, occurred_at, event_kind, platform,
                                             value_before, value_after)
            SELECT study_id, participant_id, random_device_id, clock_timestamp(), 'DEVICE_MODEL',
                   CASE device_type WHEN 'Android' THEN 'android' WHEN 'Ios' THEN 'ios' END, model, ?
            FROM changed WHERE model IS NOT NULL
        """.trimIndent()
    }
}
