package com.openlattice.chronicle.services.upload

import com.openlattice.chronicle.storage.withTransaction
import com.openlattice.chronicle.storage.ParticipantCollectionGate
import com.openlattice.chronicle.storage.ParticipantPurgeCutoff

import com.openlattice.chronicle.android.UploadReceipt
import com.openlattice.chronicle.collection.AndroidCaptureHoldReason
import com.openlattice.chronicle.collection.AndroidReleaseDiagnostics
import com.openlattice.chronicle.collection.AndroidUploadDiagnosticEvent
import com.openlattice.chronicle.collection.CollectionPlatform
import com.openlattice.chronicle.collection.IosUploadDiagnostics
import com.openlattice.chronicle.collection.UploadDiagnosticEvent
import com.openlattice.chronicle.collection.UploadLossCount
import com.openlattice.chronicle.collection.UploadReleaseSpan
import com.openlattice.chronicle.services.studies.CollectionHaltedException
import com.openlattice.chronicle.storage.StorageResolver
import com.openlattice.chronicle.storage.DeletionStudyFence
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.Types
import java.time.OffsetDateTime
import java.util.UUID

/** Durable, idempotent storage for redacted point events and interval aggregates. */
public open class UploadDiagnosticsUploadService(
    private val storageResolver: StorageResolver,
) {
    internal companion object {
        public const val TABLE: String = "upload_diagnostics"
        /** Ten times the phone's diagnostics batch (500 rows). */
        const val MAX_EVENTS: Int = 5_000
        private val UPSERT_SQL = """
            INSERT INTO $TABLE (
                study_id, participant_id, random_device_id, event_id, diagnostic_day,
                module_family, issue_code, occurrence_count, first_occurred_at,
                last_occurred_at, http_status, error_type, capture_hold_reason, uploaded_at
            ) SELECT ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, now()
            WHERE NOT EXISTS (
                SELECT 1 FROM upload_diagnostic_erasures
                WHERE study_id = ?
                  AND participant_block_token = chronicle_participant_block_token(?::uuid, ?::text)
                  AND event_id = ?::uuid
            )
            ON CONFLICT (study_id, participant_id, random_device_id, event_id)
            DO UPDATE SET
                occurrence_count = GREATEST($TABLE.occurrence_count, EXCLUDED.occurrence_count),
                first_occurred_at = LEAST($TABLE.first_occurred_at, EXCLUDED.first_occurred_at),
                last_occurred_at = GREATEST($TABLE.last_occurred_at, EXCLUDED.last_occurred_at),
                http_status = EXCLUDED.http_status,
                error_type = EXCLUDED.error_type
        """.trimIndent()

        /**
         * Start of the latest completed erasure for this participant; older history stays erased.
         * Completion clears participant_id, so the operation is matched by its block token.
         */
        private val ERASURE_CUTOFF_SQL = """
            WITH subject AS (SELECT ?::uuid AS study_id, chronicle_participant_block_token(?::uuid, ?::text) AS token)
            SELECT max(cutoff) FROM (
                SELECT COALESCE(operation.started_at, operation.completed_at) AS cutoff
                FROM data_deletion_operations operation JOIN subject USING (study_id)
                WHERE operation.participant_block_token = subject.token AND operation.status = 'COMPLETED'
                UNION ALL
                SELECT purge.cutoff FROM participant_purge_cutoffs purge JOIN subject USING (study_id)
                WHERE purge.participant_block_token = subject.token
            ) erasures
        """.trimIndent()

        private const val ERASED_IDS_SQL = """
            SELECT count(*) FROM upload_diagnostic_erasures
            WHERE study_id = ? AND participant_block_token = chronicle_participant_block_token(?::uuid, ?::text)
              AND event_id = ANY(?)
        """

        /** Exception class names only (binary names allow `$` for nested classes). */
        private val ERROR_TYPE = Regex("^[A-Za-z_$][A-Za-z0-9_$]*(\\.[A-Za-z_$][A-Za-z0-9_$]*)*$")
    }

    /**
     * Accepted IDs were persisted. Erased IDs have durable tombstones and are discarded.
     * A cutoff dispute without an erased-ID tombstone refuses the entire request for retry.
     */
    public fun upload(
        studyId: UUID,
        participantId: String,
        randomDeviceId: UUID,
        data: List<AndroidUploadDiagnosticEvent>,
    ): UploadReceipt {
        val submitted = data.mapTo(linkedSetOf()) { UUID.fromString(it.id) }
        if (data.isEmpty()) return UploadReceipt(emptySet(), emptySet(), 0)
        require(data.size <= MAX_EVENTS) { "Upload diagnostics batch too large" }
        require(submitted.size == data.size) {
            "Upload diagnostics batch contains duplicate event IDs"
        }
        val stored = storageResolver.getPlatformStorage().connection.use { connection ->
            // Inside withCollectionUploadRecheck this is the pinned guard connection with
            // autocommit already off; forcing it back on here made the guard's own commit()
            // throw and every non-empty batch answer 500. Restore what we found instead.
            connection.withTransaction {
                // Serialize the cutoff read and insert against completion of a study purge.
                DeletionStudyFence.shared(connection, studyId)
                val cutoff = erasureCutoff(connection, studyId, participantId)
                // Keep the cutoff for unseen events; the upsert also fences erased IDs regardless of device time.
                ParticipantCollectionGate(connection).requireCollectionAvailable(studyId, participantId)
                val (retained, uncertain) = data.partition { ParticipantPurgeCutoff.permits(cutoff, it.firstOccurredAt) }
                if (uncertain.isNotEmpty()) {
                    val erased = countErasedIds(connection, studyId, participantId, uncertain)
                    ParticipantPurgeCutoff.requireResolvedCutoff(uncertain.size - erased, "upload_diagnostics")
                }
                // Diagnostics are not research data: they never refresh the dashboard's last upload.
                val persisted = if (retained.isEmpty()) emptyList() else persistBatch(connection, studyId, participantId, randomDeviceId, retained)
                connection.commit()
                persisted
            }
        }
        val accepted = stored.mapTo(linkedSetOf()) { UUID.fromString(it.id) }
        return UploadReceipt(accepted, submitted - accepted, 0)
    }

    internal fun uploadModern(ingest: StorageIngest, data: List<AndroidUploadDiagnosticEvent>): UploadReceipt {
        val submitted = data.mapTo(linkedSetOf()) { UUID.fromString(it.id) }
        require(data.size <= MAX_EVENTS && data.size == submitted.size)
        val (study, participant) = ingest.request
        val erased = ingest.query("""
            SELECT event_id FROM upload_diagnostic_erasures WHERE study_id = ?
            AND participant_block_token = chronicle_participant_block_token(?::uuid, ?::text) AND event_id = ANY(?)
        """, study, study, participant, submitted.toTypedArray()) { it.getObject(1, UUID::class.java) }.toSet()
        val retained = data.filterNot { UUID.fromString(it.id) in erased }
        val cutoff = ingest.query(ERASURE_CUTOFF_SQL.replace("purge.cutoff", "purge.cutoff_at"), study, study, participant) {
            it.getObject(1, OffsetDateTime::class.java)
        }.single()
        ParticipantPurgeCutoff.requireResolvedCutoff(retained.count {
            !ParticipantPurgeCutoff.permits(cutoff, it.firstOccurredAt)
        }, "upload_diagnostics")
        ingest.write(24, "android_upload_diagnostics", TABLE, retained.map { e ->
            IngestRow(e.id, e.firstOccurredAt).apply {
                fields.remove("offset_seconds")
                clock("first_occurred", e.firstOccurredAt, offset = false)
                clock("last_occurred", e.lastOccurredAt, offset = false)
                fields["build_id"] = ingest.build("android", null)
                fields["diagnostic_day"] = e.day.toString()
                fields["occurrence_count"] = e.count
                fields["module_family"] = ingest.code("V17DiagnosticModule", e.moduleFamily)
                fields["issue_code"] = ingest.code("V17DiagnosticIssue", e.recognizedIssueCode().name)
                fields["http_status"] = e.httpStatus
                fields["error_type"] = e.errorType?.takeIf { ERROR_TYPE.matches(it) }
                fields["capture_hold_reason"] = ingest.code("V17DiagnosticHold",
                    e.captureHoldReason?.takeUnless { it == AndroidCaptureHoldReason.CAPTURE_CLOCK_DISPUTED }?.name)
                // Each detail field is set exactly on its issue code (the model checks it).
                fields["exit_reason"] = e.exitReason
                fields["version_before"] = e.appVersionBefore
                fields["version_after"] = e.appVersionAfter
                clock("read_window_start", e.readWindowStart, offset = false)
                clock("read_window_end", e.readWindowEnd, offset = false)
                fields["rows_returned"] = e.rowsReturned
                fields["standby_bucket"] = e.standbyBucket
                fields["is_background_restricted"] = e.backgroundRestricted
                fields["prompt_id"] = e.promptId
                fields["prompt_outcome"] = ingest.code("upload_diagnostics.prompt_outcome", e.promptOutcome?.name)
            }
        }, data.size)
        return UploadReceipt(submitted - erased, erased, 0)
    }

    internal fun uploadIos(ingest: StorageIngest, data: IosUploadDiagnostics): UploadReceipt =
        uploadOperational(ingest, CollectionPlatform.ios, data.events, data.lossCounts, data.releaseSpans)

    internal fun uploadAndroidRelease(ingest: StorageIngest, data: AndroidReleaseDiagnostics): UploadReceipt =
        uploadOperational(ingest, CollectionPlatform.android, emptyList(), data.lossCounts, data.releaseSpans)

    private fun uploadOperational(
        ingest: StorageIngest, platform: CollectionPlatform, events: List<UploadDiagnosticEvent>,
        lossCounts: List<UploadLossCount>, releaseSpans: List<UploadReleaseSpan>,
    ): UploadReceipt {
        val (study, participant) = ingest.request
        val activation = ingest.query("""
            SELECT activated_at FROM devices WHERE device_id = ? AND device_type = ?
        """, ingest.device, platform.sourceDeviceType.name) { it.getObject(1, OffsetDateTime::class.java) }.singleOrNull()
            ?: throw CollectionHaltedException(study, participant, ingest.request.randomDeviceId)
        val cutoff = ingest.query(ERASURE_CUTOFF_SQL.replace("purge.cutoff", "purge.cutoff_at"), study, study, participant) {
            it.getObject(1, OffsetDateTime::class.java)
        }.single()
        return ingest.persistDiagnostics(platform, events, lossCounts, releaseSpans, activation, cutoff)
    }

    private fun erasureCutoff(connection: Connection, studyId: UUID, participantId: String): OffsetDateTime? =
        connection.prepareStatement(ERASURE_CUTOFF_SQL).use { statement ->
            statement.setObject(1, studyId)
            statement.setString(2, studyId.toString())
            statement.setString(3, participantId)
            statement.executeQuery().use { rs -> if (rs.next()) rs.getObject(1, OffsetDateTime::class.java) else null }
        }

    private fun countErasedIds(connection: Connection, studyId: UUID, participantId: String, events: List<AndroidUploadDiagnosticEvent>): Int {
        val ids = connection.createArrayOf("uuid", events.map { UUID.fromString(it.id) }.toTypedArray())
        try {
            return connection.prepareStatement(ERASED_IDS_SQL).use { statement ->
                statement.setObject(1, studyId)
                statement.setObject(2, studyId)
                statement.setString(3, participantId)
                statement.setArray(4, ids)
                statement.executeQuery().use { rows -> check(rows.next()); rows.getInt(1) }
            }
        } finally {
            ids.free()
        }
    }

    /** The events a row now holds; an erased event ID inserts nothing. */
    private fun persistBatch(
        connection: Connection,
        studyId: UUID,
        participantId: String,
        randomDeviceId: UUID,
        data: List<AndroidUploadDiagnosticEvent>,
    ): List<AndroidUploadDiagnosticEvent> =
        connection.prepareStatement(UPSERT_SQL).use { statement ->
            data.forEach { event -> addBatchEntry(statement, studyId, participantId, randomDeviceId, event) }
            val counts = statement.executeBatch()
            data.filterIndexed { index, _ -> counts[index] != 0 }
        }

    private fun addBatchEntry(
        statement: PreparedStatement,
        studyId: UUID,
        participantId: String,
        randomDeviceId: UUID,
        event: AndroidUploadDiagnosticEvent,
    ) {
        bind(statement, studyId, participantId, randomDeviceId, event)
        statement.addBatch()
    }

    private fun bind(
        statement: PreparedStatement,
        studyId: UUID,
        participantId: String,
        randomDeviceId: UUID,
        event: AndroidUploadDiagnosticEvent,
    ) {
        statement.setObject(1, studyId)
        statement.setString(2, participantId)
        statement.setObject(3, randomDeviceId)
        statement.setString(4, event.id)
        statement.setObject(5, event.day)
        statement.setString(6, event.moduleFamily)
        statement.setString(7, event.recognizedIssueCode().name)
        statement.setInt(8, event.count)
        statement.setObject(9, event.firstOccurredAt)
        statement.setObject(10, event.lastOccurredAt)
        val httpStatus = event.httpStatus
        if (httpStatus == null) statement.setNull(11, Types.INTEGER) else statement.setInt(11, httpStatus)
        statement.setString(12, event.errorType?.takeIf { ERROR_TYPE.matches(it) })
        val reportableHold = event.captureHoldReason?.takeIf {
            it == AndroidCaptureHoldReason.ORIGINAL_AUTHORIZATION_MISSING || it == AndroidCaptureHoldReason.SERVER_REFUSED_CAPTURE
        }
        statement.setString(13, reportableHold?.name)
        statement.setObject(14, studyId)
        statement.setString(15, studyId.toString())
        statement.setString(16, participantId)
        statement.setString(17, event.id)
    }
}
