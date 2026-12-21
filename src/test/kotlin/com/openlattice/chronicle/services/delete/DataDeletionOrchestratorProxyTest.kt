package com.openlattice.chronicle.services.delete

import com.geekbeast.jdbc.SqlFailures
import com.openlattice.chronicle.auditing.AuditingManager
import com.openlattice.chronicle.storage.ConsentCopyPending
import com.openlattice.chronicle.storage.StorageResolver
import com.zaxxer.hikari.HikariDataSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import org.mockito.ArgumentMatchers.contains
import org.mockito.Mockito
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.springframework.aop.framework.ProxyFactory
import java.sql.Connection
import java.sql.DatabaseMetaData
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.SQLException
import java.sql.Statement
import java.time.OffsetDateTime
import java.util.UUID

class DataDeletionOrchestratorProxyTest {
    @Test
    fun ownerPurgeReleasesLeaseAndRetriesOnlyPendingConsentAsServiceUnavailable() {
        val study = UUID.randomUUID()
        val operation = UUID.randomUUID()
        val storage = mock<StorageResolver>()
        val source = mock<HikariDataSource>()
        val connection = mock<Connection>()
        val metadata = mock<DatabaseMetaData>()
        val catalog = mock<Statement>()
        val statement = mock<PreparedStatement>()
        val erase = mock<PreparedStatement>()
        val operations = mock<PreparedStatement>()
        val retry = mock<PreparedStatement>()
        val rows = mock<ResultSet>()
        Mockito.`when`(storage.getPlatformStorage()).thenReturn(source)
        Mockito.`when`(source.connection).thenReturn(connection)
        Mockito.`when`(connection.metaData).thenReturn(metadata)
        Mockito.`when`(metadata.databaseMajorVersion).thenReturn(19)
        Mockito.`when`(connection.createStatement()).thenReturn(catalog)
        Mockito.`when`(catalog.executeQuery(any())).thenReturn(rows)
        Mockito.`when`(rows.next()).thenReturn(true)
        Mockito.`when`(rows.getBoolean(1)).thenReturn(true)
        Mockito.`when`(rows.getBoolean(3)).thenReturn(true)
        Mockito.`when`(rows.getInt(1)).thenReturn(1)
        Mockito.`when`(rows.getInt(4)).thenReturn(1)
        Mockito.`when`(rows.getObject("operation_id", UUID::class.java)).thenReturn(operation)
        Mockito.`when`(rows.getObject("study_id", UUID::class.java)).thenReturn(study)
        Mockito.`when`(rows.getString("mode")).thenReturn("COLLECTED_DATA_PURGE")
        Mockito.`when`(rows.getString("status")).thenReturn("QUARANTINED", "QUARANTINED", "QUARANTINED", "FAILED")
        Mockito.`when`(rows.getObject("created_at", OffsetDateTime::class.java)).thenReturn(OffsetDateTime.now())
        Mockito.`when`(connection.prepareStatement(any())).thenReturn(statement)
        val empty = mock<ResultSet>()
        Mockito.`when`(statement.executeQuery()).thenReturn(empty)
        Mockito.`when`(statement.executeUpdate()).thenReturn(1)
        Mockito.`when`(connection.prepareStatement(contains("FROM data_deletion_operations operation"))).thenReturn(operations)
        Mockito.`when`(operations.executeQuery()).thenReturn(rows)
        Mockito.`when`(connection.prepareStatement(contains("chronicle_erase_durable_storage"))).thenReturn(erase)
        Mockito.`when`(connection.prepareStatement(contains("worker_lease_token = NULL"))).thenReturn(retry)
        Mockito.`when`(retry.executeUpdate()).thenReturn(1)
        val other = SQLException("constraint failed", "23514")
        Mockito.`when`(erase.executeQuery()).thenThrow(SQLException("copy pending", "CB017"), other)
        val target = DataDeletionOrchestrator(storage, mock<AuditingManager>())
        val proxy = ProxyFactory(target).apply { isProxyTargetClass = true }.proxy as DataDeletionOrchestrator
        assertThrows(ConsentCopyPending::class.java) { proxy.eraseNow(operation, study, "owner") }
        Mockito.verify(connection).rollback()
        Mockito.verify(retry).setString(1, "ConsentCopyPending")
        Mockito.verify(retry).setInt(2, 5)
        Mockito.verify(retry).setObject(3, operation)
        Mockito.verify(retry).executeUpdate()
        Mockito.verify(connection, Mockito.never()).prepareStatement(contains("data_deletion_steps"))
        val failure = assertThrows(SqlFailures.StorageFailure::class.java) { proxy.eraseNow(operation, study, "owner") }
        assertEquals(other.sqlState, failure.sqlState)
        assertEquals(other.javaClass.simpleName, failure.category)
        assertFalse(failure.message.orEmpty().contains(other.message!!))
        assertNull(failure.cause)
        Mockito.verify(retry).setInt(2, 3600)
    }

    @Test
    fun restoredStudyErasureDelegatesThroughSpringProxy() {
        val storage = Mockito.mock(StorageResolver::class.java)
        val source = Mockito.mock(HikariDataSource::class.java)
        val connection = Mockito.mock(Connection::class.java)
        val statement = Mockito.mock(PreparedStatement::class.java)
        val rows = Mockito.mock(ResultSet::class.java)
        Mockito.`when`(storage.getPlatformStorage()).thenReturn(source)
        Mockito.`when`(source.connection).thenReturn(connection)
        Mockito.`when`(connection.prepareStatement(any())).thenReturn(statement)
        Mockito.`when`(statement.executeQuery()).thenReturn(rows)
        Mockito.`when`(rows.next()).thenReturn(true, false)
        Mockito.`when`(rows.getBoolean(1)).thenReturn(true)
        Mockito.`when`(statement.executeUpdate()).thenReturn(1)
        val target = DataDeletionOrchestrator(storage, Mockito.mock(AuditingManager::class.java))
        val proxy = ProxyFactory(target).apply { isProxyTargetClass = true }.proxy as DataDeletionOrchestrator
        val operation = RestoredDeletionOperation(
            UUID.randomUUID(), UUID.randomUUID(), null, null, null, DataDeletionMode.STUDY_ERASURE,
            "CANCELLED", "researcher", UUID.randomUUID(), "researcher", java.time.OffsetDateTime.now(), false,
        )
        Mockito.`when`(rows.getObject("operation_id", UUID::class.java)).thenReturn(operation.operationId)
        Mockito.`when`(rows.getObject("study_id", UUID::class.java)).thenReturn(operation.studyId)
        Mockito.`when`(rows.getString("mode")).thenReturn(operation.mode.name)
        Mockito.`when`(rows.getObject("idempotency_key", UUID::class.java)).thenReturn(operation.idempotencyKey)
        assertFalse(proxy.reconcileRestoredOperation(operation))
        Mockito.verify(storage).requireDeletionStorageColocated(operation.studyId)
        Mockito.verify(connection).commit()
    }
}
