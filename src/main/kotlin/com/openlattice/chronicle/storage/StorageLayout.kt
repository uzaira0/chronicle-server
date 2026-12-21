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

    // The original pg19-1 marker predates separated types. Check the schema once at startup, before serving traffic.
    private const val MISSING_SEPARATED_TYPES = """
        SELECT * FROM (VALUES
            ('android_usage_events', 'standby_bucket'),
            ('android_usage_events', 'service_class'),
            ('android_system_events', 'event_type'),
            ('android_in_app_sections', 'activity_class'),
            ('android_shared_device_use', 'answer'),
            ('android_notifications', 'event_type'),
            ('ios_screen_time_captures', 'selection_changed_at'),
            ('export_ios_screen_time_usage', 'selection_changed_at')
        ) AS required(relation, field)
        WHERE NOT EXISTS (
            SELECT FROM pg_catalog.pg_attribute
            WHERE attrelid = to_regclass('public.' || required.relation)
              AND attname = required.field AND NOT attisdropped
        )
    """

    fun verifyForStartup(connection: Connection): Boolean {
        if (!isModern(connection)) return false
        connection.createStatement().use { sql ->
            sql.executeQuery(MISSING_SEPARATED_TYPES).use { rows ->
                check(!rows.next()) {
                    "Incompatible PostgreSQL 19 storage: missing ${rows.getString(1)}.${rows.getString(2)}. " +
                        "Keep this database intact and use a fresh installation with an empty database. " +
                        "This release cannot upgrade earlier PostgreSQL 19 layouts in place."
                }
            }
        }
        return true
    }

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
