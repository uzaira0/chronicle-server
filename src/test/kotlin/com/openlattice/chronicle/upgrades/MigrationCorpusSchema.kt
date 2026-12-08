package com.openlattice.chronicle.upgrades


import java.sql.Connection
import java.util.UUID
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertTrue

internal fun getConnection(): Connection = storageResolver.getBootstrapStorage().connection

/** Runs one bound statement on its own bootstrap connection; returns the update count. */
internal fun update(sql: String, vararg params: Any): Int = getConnection().use { connection ->
    connection.prepareStatement(sql).use { statement ->
        params.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
        statement.executeUpdate()
    }
}

/** Asserts [sql] returns a row and runs [check] on the first one. */
internal fun queryRow(sql: String, vararg params: Any, check: (java.sql.ResultSet) -> Unit) = getConnection().use { connection ->
    connection.prepareStatement(sql).use { statement ->
        params.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
        val resultSet = statement.executeQuery() // closed with its statement
        assertTrue(resultSet.next())
        check(resultSet)
    }
}

internal fun tableExists(tableName: String): Boolean {
    getConnection().use { conn ->
        conn.metaData.getTables(null, null, tableName, arrayOf("TABLE")).use { rs -> return rs.next() }
    }
}

internal fun columnExists(tableName: String, columnName: String): Boolean {
    getConnection().use { conn ->
        conn.metaData.getColumns(null, null, tableName, columnName).use { rs -> return rs.next() }
    }
}

internal fun getColumnNames(tableName: String): Set<String> {
    getConnection().use { conn ->
        conn.metaData.getColumns(null, null, tableName, null).use { rs ->
            val cols = mutableSetOf<String>()
            while (rs.next()) cols.add(rs.getString("COLUMN_NAME"))
            return cols
        }
    }
}

internal fun roleHasPrivilege(grantee: String, tableName: String, privilege: String): Boolean {
    getConnection().use { conn ->
        conn.prepareStatement(
            """
            SELECT 1 FROM information_schema.role_table_grants
            WHERE grantee = ? AND table_name = ? AND privilege_type = ?
            """.trimIndent()
        ).use { ps ->
            ps.setString(1, grantee)
            ps.setString(2, tableName)
            ps.setString(3, privilege)
            ps.executeQuery().use { rs -> return rs.next() }
        }
    }
}

internal fun rlsState(tableName: String): Pair<Boolean, Boolean> {
    getConnection().use { conn ->
        conn.prepareStatement(
            "SELECT relrowsecurity, relforcerowsecurity FROM pg_class WHERE relname = ?"
        ).use { ps ->
            ps.setString(1, tableName)
            ps.executeQuery().use { rs ->
                assertTrue("$tableName should exist in pg_class", rs.next())
                return rs.getBoolean("relrowsecurity") to rs.getBoolean("relforcerowsecurity")
            }
        }
    }
}

internal fun policyCount(tableName: String): Int {
    getConnection().use { conn ->
        conn.prepareStatement("SELECT COUNT(*) FROM pg_policies WHERE tablename = ?").use { ps ->
            ps.setString(1, tableName)
            ps.executeQuery().use { rs ->
                rs.next()
                return rs.getInt(1)
            }
        }
    }
}

internal fun functionExists(name: String): Boolean {
    getConnection().use { conn ->
        conn.prepareStatement("SELECT 1 FROM pg_proc WHERE proname = ?").use { ps ->
            ps.setString(1, name)
            ps.executeQuery().use { rs -> return rs.next() }
        }
    }
}

internal data class PersistedJobState(
    val status: String,
    val completedAtIsFinite: Boolean,
    val leaseToken: UUID?,
    val message: String?,
)

internal fun readJobState(jobId: UUID): PersistedJobState? =
    getConnection().use { connection -> readJobState(connection, jobId) }

internal fun readJobState(connection: Connection, jobId: UUID): PersistedJobState? {
    connection.prepareStatement(
        """
        SELECT status, isfinite(completed_at) AS completed_at_is_finite, lease_token, message
        FROM jobs
        WHERE job_id = ?
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, jobId)
        statement.executeQuery().use { resultSet ->
            if (!resultSet.next()) return null
            return PersistedJobState(
                resultSet.getString("status"),
                resultSet.getBoolean("completed_at_is_finite"),
                resultSet.getObject("lease_token", UUID::class.java),
                resultSet.getString("message"),
            )
        }
    }
}

internal fun awaitJobStatus(jobId: UUID, expectedStatus: String): PersistedJobState {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
    var lastState: PersistedJobState? = null
    while (System.nanoTime() < deadline) {
        lastState = readJobState(jobId)
        if (lastState?.status == expectedStatus) return lastState
        Thread.sleep(50)
    }
    throw AssertionError("Job $jobId did not reach $expectedStatus; last state was $lastState")
}

// =========================================================================
// Corpus application + ledger
// =========================================================================
