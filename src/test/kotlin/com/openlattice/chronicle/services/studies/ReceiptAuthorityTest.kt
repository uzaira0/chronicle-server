package com.openlattice.chronicle.services.studies

import com.openlattice.chronicle.util.ChronicleStorageException
import com.openlattice.chronicle.util.sqlCause
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import org.mockito.Mockito
import java.sql.Connection
import java.sql.SQLException
import java.sql.Statement

class ReceiptAuthorityTest {
    @Test
    fun lockedFenceRemainsRetryable() {
        val failure = assertThrows(ReceiptAuthorityUnavailable::class.java) {
            ReceiptAuthority.fencedIdentity(failingFence("55P03"))
        }
        assertNull(failure.cause)
    }

    @Test
    fun otherFenceFailuresRetainSqlStateWithoutDriverDetails() {
        val failure = assertThrows(ChronicleStorageException::class.java) {
            ReceiptAuthority.fencedIdentity(failingFence("40001"))
        }
        assertEquals("40001", failure.sqlCause()?.sqlState)
        assertNull(failure.cause)
        assertFalse(failure.stackTraceToString().contains("private-detail"))
    }

    private fun failingFence(state: String): Connection {
        val db = Mockito.mock(Connection::class.java)
        val statement = Mockito.mock(Statement::class.java)
        Mockito.`when`(db.createStatement()).thenReturn(statement)
        Mockito.`when`(statement.execute(Mockito.anyString())).thenThrow(
            SQLException("private-detail", state, IllegalStateException("private-detail")),
        )
        return db
    }
}
