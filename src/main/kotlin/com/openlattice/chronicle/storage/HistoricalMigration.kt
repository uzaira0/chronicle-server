package com.openlattice.chronicle.storage

import com.openlattice.chronicle.storage.storageSql as resource
import com.openlattice.chronicle.upgrades.FlywayMigrationService
import com.zaxxer.hikari.HikariDataSource
import java.sql.Connection
import java.sql.ResultSet
import java.sql.Statement

/**
 * Dedicated connection to an isolated, verified restore. The caller fences ingress and
 * supplies independently authenticated evidence after install. Neither step enables cutover.
 */
public class HistoricalMigration(
    private val db: Connection,
    private val sourceSystemId: String,
    private val targetSystemId: String,
) {
    init {
        require(sourceSystemId.toULong() > 0u && targetSystemId.toULong() > 0u)
        require(sourceSystemId.toULong() != targetSystemId.toULong())
    }

    private fun <T> offline(block: Statement.() -> T): T {
        check(db.autoCommit) { "Migration requires its own connection" }
        return db.withTransaction {
            db.createStatement().use { sql ->
                sql.execute("SET LOCAL search_path = pg_catalog, public, pg_temp")
                sql.execute("SET LOCAL row_security = off")
                sql.execute("SET LOCAL lock_timeout = '5s'")
                sql.executeQuery("""
                    SELECT system_identifier::text FROM pg_control_system()
                    WHERE current_setting('server_version_num')::int / 10000 = 19
                      AND current_setting('default_table_access_method') = 'tde_heap'
                      AND NOT pg_is_in_recovery() AND current_user = session_user
                      AND (SELECT rolsuper FROM pg_roles WHERE rolname = current_user)
                      AND NOT EXISTS (SELECT FROM pg_stat_activity WHERE datname = current_database()
                          AND backend_type = 'client backend' AND pid <> pg_backend_pid())
                """).use { check(it.next() && it.getString(1) == targetSystemId) { "Expected isolated PG19 target" } }
                sql.block().also { db.commit() }
            }
        }
    }

    /** V2 was withdrawn. Flyway validates the checksums of this exact published prefix before any DDL. */
    private fun Statement.prepareV17(pool: HikariDataSource) {
        val version = executeQuery("""
            SELECT string_agg(coalesce(version, '?'), ',' ORDER BY installed_rank),
                   bool_and(success AND CASE WHEN version = '0'
                       THEN type = 'BASELINE' AND description = 'framework-bootstrap'
                       ELSE type = 'SQL' AND checksum IS NOT NULL
                           AND script = 'V' || version || '__' || replace(description, ' ', '_') || '.sql' END)
            FROM public.flyway_schema_history
        """).use { rows ->
            check(rows.next() && rows.getBoolean(2)) { "Invalid restored Flyway history" }
            when (rows.getString(1)) {
                "0,1,3,4,5,6,7,8,9,10,11" -> 11
                "0,1,3,4,5,6,7,8,9,10,11,12,13,14,15,16,17" -> 17
                else -> error("Expected a complete V11 or V17 restore")
            }
        }
        // Keep every Flyway borrow and commit inside the verified offline installation transaction.
        PinnedPlatformConnection.pinning(pool, db) {
            val flyway = FlywayMigrationService.baseConfiguration()
                .dataSource(PinnedPlatformConnection.resolve(pool)).schemas("public")
                .baselineOnMigrate(false).target("17").group(true).load()
            if (version == 11) {
                val result = flyway.migrate()
                check(result.success && result.migrationsExecuted == 6 && result.targetSchemaVersion == "17")
                // The new offline owner does not inherit the V11 owner's default grants for this V15 view.
                execute("GRANT SELECT ON public.chronicle_active_enrollment_devices TO chronicle_app")
            }
            flyway.validate()
        }
        execute("SET LOCAL search_path = pg_catalog, public, pg_temp")
        execute("SET LOCAL lock_timeout = '5s'")
    }

    public fun install(pool: HikariDataSource): Unit = offline {
        prepareV17(pool)
        db.prepareStatement("SELECT set_config('chronicle.restore_target', ?, true)").use {
            it.setString(1, targetSystemId)
            it.execute()
        }
        execute(resource("storage-transition/stage-v17.sql"))
        execute(resource("storage-transition/controls.sql"))
        installStorageBaseline()
        for (name in listOf("usage", "sensors", "screen-time", "diagnostics", "records", "unresolved", "progress")) {
            execute(resource("storage-transition/$name.sql"))
        }
        db.prepareStatement("""
            INSERT INTO chronicle_v17.conversion (source_system, target_system, inventory)
            SELECT ?, ?, jsonb_object_agg(source, total_rows) FROM chronicle_v17.unresolved
            HAVING count(DISTINCT source) = 22
        """).use {
            it.setString(1, sourceSystemId)
            it.setString(2, targetSystemId)
            check(it.executeUpdate() == 1)
        }
    }

    private data class Key(val source: String, val id: Long)

    private fun Statement.cursor(): Key = executeQuery("""
        SELECT source_system, target_system, last_source, last_key
        FROM chronicle_v17.conversion
        WHERE EXISTS (SELECT FROM public.chronicle_storage_history WHERE baseline = 'pg19-1')
          AND NOT EXISTS (SELECT FROM public.chronicle_storage_history
                          WHERE baseline NOT IN ('pg19-1', 'v17-converted'))
        FOR UPDATE NOWAIT
    """).use {
        check(it.next() && it.getString(1) == sourceSystemId && it.getString(2) == targetSystemId) {
            "Migration identity mismatch"
        }
        Key(it.getString(3), it.getLong(4))
    }

    private fun batch(cursor: Key, importer: HistoricalSensorImport): Key? = db.prepareStatement("""
        SELECT source, legacy_row_id, CASE source
            WHEN 'android_sensor_data' THEN NULL
            WHEN 'chronicle_usage_events' THEN public.chronicle_migrate_usage(legacy_row_id)
            WHEN 'ios_screen_time_usage' THEN public.chronicle_migrate_screen_time(legacy_row_id)
            WHEN 'upload_diagnostics' THEN public.chronicle_migrate_diagnostic(legacy_row_id)
            ELSE public.chronicle_migrate_record(source, legacy_row_id)
        END FROM (
            SELECT source, legacy_row_id FROM chronicle_v17.conversion_work
            WHERE (source, legacy_row_id) > (?, ?) ORDER BY source, legacy_row_id LIMIT 256
        ) work ORDER BY source, legacy_row_id
    """).use {
        it.setString(1, cursor.source)
        it.setLong(2, cursor.id)
        it.executeQuery().use { rows -> convertRows(rows, importer) }
    }

    private fun convertRows(rows: ResultSet, importer: HistoricalSensorImport): Key? {
        var last: Key? = null
        while (rows.next()) {
            last = Key(rows.getString(1), rows.getLong(2))
            if (last.source == "android_sensor_data") importer.convert(last.id)
            else check(rows.getObject(3) != null)
        }
        return last
    }

    /** The last sensor evidence row rechecked in this pass, from [verified] up to the saved [resume] position. */
    private fun recheckCommittedPayloads(verified: Long, resume: Key, importer: HistoricalSensorImport): Long =
        db.prepareStatement("""
            SELECT first_row_id FROM public.v17_sensor_evidence WHERE original_position = 0
            AND first_row_id > ? AND ('android_sensor_data' COLLATE "C", first_row_id) <= (?, ?)
            ORDER BY first_row_id LIMIT 256
        """).use {
            it.setLong(1, verified)
            it.setString(2, resume.source)
            it.setLong(3, resume.id)
            it.executeQuery().use { rows ->
                var last = verified
                while (rows.next()) {
                    last = rows.getLong(1)
                    importer.convert(last)
                }
                last
            }
        }

    private fun saveCursor(last: Key?) {
        db.prepareStatement("UPDATE chronicle_v17.conversion SET last_source = ?, last_key = ?").use {
            it.setString(1, last?.source ?: "")
            it.setLong(2, last?.id ?: 0L)
            check(it.executeUpdate() == 1)
        }
    }

    /** At the end of the work list: the unmapped row count; with none, the exports are built and the pass recorded. */
    private fun Statement.finishScan(): Long {
        val missing = executeQuery("""
            SELECT jsonb_object_agg(source, total_rows) = (SELECT inventory FROM chronicle_v17.conversion),
                   sum(abs(unmapped_rows)) FROM chronicle_v17.unresolved
        """).use {
            check(it.next() && it.getBoolean(1)) { "Historical source inventory changed" }
            it.getLong(2)
        }
        if (missing == 0L) {
            execute(resource("storage-transition/client-ids.sql"))
            execute(resource("storage-transition/exports.sql"))
            executeUpdate("""
                INSERT INTO public.chronicle_storage_history (baseline)
                VALUES ('v17-converted') ON CONFLICT DO NOTHING
            """)
        }
        return missing
    }

    /** A completed scan rewinds so late evidence and retries are rechecked. */
    public fun convert() {
        val importer = HistoricalSensorImport(db)
        val resume = offline {
            val saved = cursor()
            executeUpdate("DELETE FROM public.chronicle_storage_history WHERE baseline = 'v17-converted'")
            saved
        }
        // The inventory validates relational bindings. Recheck payload bytes committed before interruption.
        var verified = 0L
        while (resume.source.isNotEmpty()) {
            val next = offline { recheckCommittedPayloads(verified, resume, importer) }
            if (next == verified) break
            verified = next
        }
        while (true) {
            val unresolved = offline {
                val last = batch(cursor(), importer)
                saveCursor(last)
                if (last != null) null else finishScan()
            } ?: continue
            check(unresolved == 0L) { "$unresolved unresolved historical rows" }
            return
        }
    }
}
