package com.openlattice.chronicle.services.delete

import com.openlattice.chronicle.storage.StorageResolver
import com.openlattice.chronicle.util.hmacSha256
import com.zaxxer.hikari.HikariDataSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.mockito.Mockito.anyString
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.Statement
import java.util.UUID

class RestoreSubjectResolutionTest {
    @Test
    fun completedPurgesResolveAbsenceBeforePendingChecksEvenWhenCheckpointRetainsTheId() {
        val storage = mock(StorageResolver::class.java)
        val pool = mock(HikariDataSource::class.java)
        val connection = mock(Connection::class.java)
        com.openlattice.chronicle.services.upload.stubLegacyDatabase(connection)
        val query = mock(PreparedStatement::class.java)
        val rows = mock(ResultSet::class.java)
        `when`(storage.getPlatformStorage()).thenReturn(pool)
        `when`(pool.connection).thenReturn(connection)
        `when`(connection.createStatement()).thenReturn(mock(Statement::class.java))
        `when`(connection.prepareStatement(anyString())).thenReturn(query)
        `when`(query.executeQuery()).thenReturn(rows)
        val study = UUID.randomUUID()
        val participant = "P-1"
        // Same shape as chronicle_participant_block_token: hex HMAC-SHA256 of "study:participant" (fixture key here).
        val token = hmacSha256("fixture-token-key".toByteArray(), "$study:$participant").joinToString("") { "%02x".format(it) }
        val completed = RestoredDeletionOperation(UUID.randomUUID(), study, "original-proof-reference", participant, token,
            DataDeletionMode.COLLECTED_DATA_PURGE, "COMPLETED", "fixture", UUID.randomUUID(), null, null, true)
        val reconciler = RestoreContinuityReconciler(
            storage, mock(DataDeletionOrchestrator::class.java), mock(RestoreCheckpointRepository::class.java),
        )
        fun resolve(operation: RestoredDeletionOperation) = reconciler.withRestoredSubject(operation)
        assertNull("an absent completion needs proof restoration, not physical replay", resolve(completed).participantId)
        assertEquals("pending operations keep their subject", participant, resolve(completed.copy(status = "QUARANTINED", hasSourceTombstone =
            false)).participantId)
        `when`(rows.next()).thenReturn(true, false)
        `when`(rows.getString(1)).thenReturn(participant)
        assertEquals("physical replay stays subject-bound", participant, resolve(completed).participantId)
    }
}
