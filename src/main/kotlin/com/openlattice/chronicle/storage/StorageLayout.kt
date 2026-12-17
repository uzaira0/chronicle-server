package com.openlattice.chronicle.storage

import java.sql.Connection

/** Inspect the caller's database. A pool may point at a different cluster after a restore. */
internal object StorageLayout {
    private const val CATALOG = """
        SELECT to_regclass('public.chronicle_storage_history') IS NOT NULL,
               to_regnamespace('chronicle_v17') IS NOT NULL,
               to_regclass('public.streams') IS NOT NULL,
               to_regclass('public.chronicle_usage_events') IS NOT NULL,
               to_regclass('public.v17_record_identity') IS NOT NULL
    """
    private const val HISTORY = """
        SELECT count(*) FILTER (WHERE baseline = 'pg19-1'),
               count(*) FILTER (WHERE baseline = 'v17-converted'),
               count(*) FILTER (WHERE baseline = 'v17-cutover-approved'),
               count(*) FROM public.chronicle_storage_history
    """

    fun isModern(connection: Connection): Boolean {
        val major = connection.metaData.databaseMajorVersion
        if (major < 19) return false
        check(major == 19) { "Unsupported PostgreSQL major version" }
        return connection.createStatement().use { statement ->
            val converted = statement.executeQuery(CATALOG).use { row ->
                check(row.next())
                val history = row.getBoolean(1)
                val archive = row.getBoolean(2)
                val streams = row.getBoolean(3)
                val legacy = row.getBoolean(4)
                check(archive == row.getBoolean(5)) { "V17 archive and identity ledger disagree" }
                check(history && streams && !legacy) { "Incomplete Chronicle storage layout" }
                archive
            }
            statement.executeQuery(HISTORY).use { row ->
                val expected = if (converted) 1 else 0
                check(row.next() && row.getInt(1) == 1 && row.getInt(2) == expected &&
                    row.getInt(3) == expected && row.getInt(4) == 1 + 2 * expected) {
                    "Missing storage baseline or incomplete V17 cutover"
                }
            }
            true
        }
    }
}
