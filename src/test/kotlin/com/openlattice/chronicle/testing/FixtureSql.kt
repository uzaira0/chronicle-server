package com.openlattice.chronicle.testing

import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.Statement
import java.sql.Types

/** Bind fixture values on the caller's connection, retaining its transaction, role and row-level security. */
private fun <T> Statement.withFixtureStatement(
    sql: String, values: Array<out Any?>, run: (PreparedStatement) -> T,
): T = connection.prepareStatement(sql).use { statement ->
    values.forEachIndexed { index, value ->
        // PostgreSQL infers each former literal's type from its column (including UUID, JSON and timestamptz).
        if (value is Int) statement.setInt(index + 1, value)
        else statement.setObject(index + 1, value?.toString(), Types.OTHER)
    }
    run(statement)
}

internal fun Statement.executeFixture(sql: String, vararg values: Any?): Boolean =
    withFixtureStatement(sql, values) { it.execute() }

internal fun Statement.updateFixture(sql: String, vararg values: Any?): Int =
    withFixtureStatement(sql, values) { it.executeUpdate() }

internal fun <T> Statement.queryFixture(sql: String, vararg values: Any?, read: (ResultSet) -> T): T =
    withFixtureStatement(sql, values) { it.executeQuery().use(read) }
