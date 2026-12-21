package com.openlattice.chronicle.storage

import com.zaxxer.hikari.HikariDataSource
import java.sql.Connection
import java.time.OffsetDateTime
import java.util.UUID

/** Admit an upload batch against the participant's durable erasure cutoff, inside the study deletion fence. */
internal object PurgeCutoffBatches {
    fun <T> retainPermitted(connection: Connection, studyId: UUID, participantId: String,
                           data: List<T>, collectedAt: (T) -> OffsetDateTime?): List<T> {
        val cutoff = ParticipantPurgeCutoff.load(connection, studyId, participantId)
        ParticipantCollectionGate(connection).requireCollectionAvailable(studyId, participantId)
        return data.filter { ParticipantPurgeCutoff.permits(cutoff, collectedAt(it)) }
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
        ParticipantPurgeCutoff.requireResolvedCutoff(data.size - retained.size, dataType)
        persist(connection, retained)
    }
}
