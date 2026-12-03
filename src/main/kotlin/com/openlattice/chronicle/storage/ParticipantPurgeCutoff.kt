package com.openlattice.chronicle.storage

import com.geekbeast.mappers.mappers.ObjectMappers
import com.fasterxml.jackson.databind.JsonNode
import com.openlattice.chronicle.android.RejectedUploadRow
import com.openlattice.chronicle.android.UploadRowRejectionReason
import com.openlattice.chronicle.observability.ChronicleMetrics
import com.openlattice.chronicle.services.upload.UploadRowRejectedException
import com.openlattice.chronicle.services.upload.UploadType
import com.openlattice.chronicle.util.JsonFields
import com.zaxxer.hikari.HikariDataSource
import java.sql.Connection
import java.time.OffsetDateTime
import java.util.UUID

/** Batch admission and buffer materialization share the same durable collection watermark. */
internal object ParticipantPurgeCutoff {
    val LOAD_QUERY = """
        SELECT subject.study_id, subject.participant_id, erased.cutoff
        FROM jsonb_to_recordset(?::jsonb) AS subject(study_id uuid, participant_id text)
        JOIN participant_purge_cutoffs erased ON erased.study_id = subject.study_id
          AND erased.participant_block_token = chronicle_participant_block_token(subject.study_id, subject.participant_id)
    """.trimIndent()
    data class Subject(val studyId: UUID, val participantId: String)
    private val mapper = ObjectMappers.newJsonMapper()

    fun load(connection: Connection, subjects: Collection<Subject>): Map<Subject, OffsetDateTime> {
        if (subjects.isEmpty()) return emptyMap()
        return connection.prepareStatement(LOAD_QUERY).use { statement ->
            statement.setString(1, mapper.writeValueAsString(subjects.distinct().map {
                mapOf("study_id" to it.studyId, "participant_id" to it.participantId)
            }))
            statement.executeQuery().use { rows -> buildMap {
                while (rows.next()) put(
                    Subject(rows.getObject(1, UUID::class.java), rows.getString(2)),
                    rows.getObject(3, OffsetDateTime::class.java),
                )
            } }
        }
    }

    fun load(connection: Connection, studyId: UUID, participantId: String): OffsetDateTime? =
        load(connection, listOf(Subject(studyId, participantId)))[Subject(studyId, participantId)]

    // Accepted limitation: device clock skew can admit erased samples from a fast clock or
    // discard fresh samples from a slow clock. This release uses observation-time cutoffs,
    // without record fingerprints or collection generations.
    // An undated payload cannot prove it was collected after a purge. Receipt time is never a substitute.
    fun permits(cutoff: OffsetDateTime?, collectedAt: OffsetDateTime?): Boolean =
        cutoff == null || (collectedAt != null && !collectedAt.isBefore(cutoff))

    fun bufferedCollectionTime(sample: JsonNode, uploadType: UploadType): OffsetDateTime? = try {
        when (uploadType) {
            UploadType.Android -> sample.path(PostgresEventColumns.TIMESTAMP.name).path(JsonFields.VALUE_FIELD)
                .takeIf { it.isTextual }?.asText()?.let(OffsetDateTime::parse)
            UploadType.AndroidSensor, UploadType.AndroidSensorRejected ->
                sample.get(JsonFields.TIMESTAMP)?.takeIf { it.isTextual }?.asText()?.let(OffsetDateTime::parse)
        }
    } catch (_: java.time.DateTimeException) {
        null
    }

    fun retainBufferedPayload(raw: String, uploadType: UploadType, cutoff: OffsetDateTime): String {
        val payload = requireNotNull(mapper.readTree(raw))
        if (!payload.isArray) return mapper.createArrayNode().toString()
        return mapper.writeValueAsString(payload.filter { permits(cutoff, bufferedCollectionTime(it, uploadType)) })
    }

    fun <T> retainPermitted(connection: Connection, studyId: UUID, participantId: String,
                           data: List<T>, collectedAt: (T) -> OffsetDateTime?): List<T> {
        val cutoff = load(connection, studyId, participantId)
        ParticipantCollectionGate(connection).requireCollectionAvailable(studyId, participantId)
        return data.filter { permits(cutoff, collectedAt(it)) }
    }

    fun <T, R> withPermittedBatch(
        dataSource: HikariDataSource,
        studyId: UUID,
        participantId: String,
        data: List<T>,
        collectedAt: (T) -> OffsetDateTime?,
        persist: (Connection, List<T>) -> R,
    ): R = dataSource.connection.use { connection ->
        val ownsTransaction = connection.autoCommit
        connection.withTransaction(ownsTransaction = ownsTransaction) {
            DeletionStudyFence.shared(connection, studyId)
            val result = persist(connection, retainPermitted(connection, studyId, participantId, data, collectedAt))
            if (ownsTransaction) connection.commit()
            result
        }
    }

    fun <T, R> withFullyPermittedBatch(
        dataSource: HikariDataSource,
        studyId: UUID,
        participantId: String,
        data: List<T>,
        firstObservedAt: (T) -> OffsetDateTime?,
        dataType: String,
        persist: (Connection, List<T>) -> R,
    ): R = withPermittedBatch(dataSource, studyId, participantId, data, firstObservedAt) { connection, retained ->
        requireResolvedCutoff(data.size - retained.size, dataType)
        persist(connection, retained)
    }

    /** A phone timestamp can block server ingestion but cannot authorize deleting the local original. */
    fun requireResolvedCutoff(unconfirmedRows: Int, dataType: String) {
        if (unconfirmedRows > 0) {
            ChronicleMetrics.uploadErrors.labels(dataType, "purge_cutoff_unconfirmed").inc(unconfirmedRows.toDouble())
            throw UploadRowRejectedException(CUTOFF_UNCONFIRMED)
        }
    }

    /**
     * [requireResolvedCutoff] for an exact-receipt upload: the refusal lists every row of [data] that [retained] left
     * out as [UploadRowRejectionReason.BEFORE_ERASURE_CUTOFF], by [rowId], so the phone sets aside only those rows.
     */
    fun <T> requireResolvedCutoff(data: List<T>, retained: List<T>, dataType: String, rowId: (T) -> String) {
        if (retained.size == data.size) return
        val kept = retained.mapTo(HashSet(), rowId)
        val refused = data.map(rowId).filter { it !in kept }.distinct()
            .map { RejectedUploadRow(it, UploadRowRejectionReason.BEFORE_ERASURE_CUTOFF) }
        ChronicleMetrics.uploadErrors.labels(dataType, "purge_cutoff_unconfirmed").inc((data.size - retained.size).toDouble())
        throw UploadRowRejectedException(CUTOFF_UNCONFIRMED, rejectedRows = refused)
    }

    private const val CUTOFF_UNCONFIRMED = "An observation could not be shown to start at or after the participant erasure cutoff"
}
