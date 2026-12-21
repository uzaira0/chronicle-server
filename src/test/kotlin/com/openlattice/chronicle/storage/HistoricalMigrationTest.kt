package com.openlattice.chronicle.storage

import com.openlattice.chronicle.testing.queryFixture
import com.openlattice.chronicle.testing.updateFixture
import com.zaxxer.hikari.HikariDataSource
import org.flywaydb.core.api.FlywayException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assume.assumeNotNull
import org.junit.Test
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException
import java.sql.Statement
import kotlin.io.path.readText

/** STORAGE_MIGRATION_TEST=1 src/test/docker/storage/run-transition.sh */
internal class HistoricalMigrationTest {
    @Test fun offlineConversionSurvivesFailureAndLateEvidence() {
        val port = System.getenv("STORAGE_TARGET_PORT")
        val source = System.getenv("STORAGE_SOURCE_ID")
        assumeNotNull(port, source)
        val url = "jdbc:postgresql://127.0.0.1:${port.toInt()}/chronicle_offline_test"
        val password = System.getenv("POSTGRES_PASSWORD")
        HikariDataSource().use { pool ->
            pool.jdbcUrl = url
            pool.username = "testuser"
            pool.password = password
            pool.maximumPoolSize = 1
            verifyInstall(pool, source)
        }
    }

    private fun verifyInstall(pool: HikariDataSource, source: String) {
        pool.connection.use { db ->
            db.createStatement().use { sql ->
                val run = InstallRun(pool, source, db, sql)
                run.checkInstallRefusals()
                if (System.getenv("STORAGE_MIGRATION_TEST") == "11") {
                    run.checkStagingAfterV17()
                    return
                }
                // Hash the restored V17 row in target types before install renames and retypes its columns.
                val historicalEvent = "00000000-0000-4000-8000-000000000029"
                val v17Fingerprint = run.value("""
                    SELECT encode(sha256(record_send(ROW(
                        event_id, acl_key::text, id::uuid, principal_type::text, principal_id::text,
                        audit_event_type::text, study_id::uuid, organization_id::uuid, description, data::json,
                        event_timestamp, client_ip_ref, user_agent, request_path, request_method
                    ))), 'hex') FROM public.audit WHERE event_id = ?
                """, historicalEvent)
                run.checkInterruptedConversion()
                run.checkRepeatedConversion()
                verifyConvertedResends(db)
                verifyAuditReplay(db, historicalEvent, v17Fingerprint)
                verifyAuditReplay(db, "00000000-0000-4000-8000-000000000026")
                run.checkRevokedApproval()
            }
        }
    }

    private class InstallRun(
        private val pool: HikariDataSource,
        private val source: String,
        private val db: Connection,
        private val sql: Statement,
    ) {
        private val completed = "SELECT count(*) FROM public.chronicle_storage_history WHERE baseline = 'v17-converted'"
        private val latest = "SELECT version FROM public.flyway_schema_history ORDER BY installed_rank DESC LIMIT 1"
        val target = value("SELECT system_identifier FROM pg_control_system()")
        val migration = HistoricalMigration(db, source, target)

        fun value(query: String, vararg parameters: Any) = sql.queryFixture(query, *parameters) { check(it.next()); it.getString(1) }

        fun held() = assertThrows(IllegalStateException::class.java) { StorageLayout.isModern(db) }

        fun checkInstallRefusals() {
            held()
            assertThrows(IllegalArgumentException::class.java) { HistoricalMigration(db, target, target) }
            assertThrows(IllegalStateException::class.java) { HistoricalMigration(db, target, source).install(pool) }
            DriverManager.getConnection(pool.jdbcUrl, "testuser", pool.password).use {
                assertThrows(IllegalStateException::class.java) { migration.install(pool) }
            }
        }

        fun checkStagingAfterV17() {
            sql.execute("UPDATE public.flyway_schema_history SET version = '2' WHERE version = '3'")
            assertThrows(IllegalStateException::class.java) { migration.install(pool) }
            sql.execute("UPDATE public.flyway_schema_history SET version = '3' WHERE version = '2'")
            val corrupt = "UPDATE public.flyway_schema_history SET checksum = ~checksum WHERE version = '11'"
            sql.execute(corrupt)
            assertThrows(FlywayException::class.java) { migration.install(pool) }
            sql.execute(corrupt)
            assertEquals("11", value(latest))
            // Fail staging after V17 has run. Its DDL and history must roll back together.
            sql.execute("ALTER TABLE public.android_sensor_data ADD COLUMN unexpected integer")
            assertThrows(SQLException::class.java) { migration.install(pool) }
            assertEquals("11", value(latest))
            sql.execute("ALTER TABLE public.android_sensor_data DROP COLUMN unexpected")
            migration.install(pool)
            assertEquals("17", value(latest))
            assertEquals("3", value("SELECT count(*) FROM chronicle_v17.android_sensor_data"))
            assertEquals("t", value("""
                SELECT has_table_privilege('chronicle_app', 'public.chronicle_active_enrollment_devices', 'SELECT')
            """))
            held()
        }

        fun checkInterruptedConversion() {
            migration.install(pool)
            held()
            assertThrows(SQLException::class.java) { migration.install(pool) }
            assertThrows(IllegalStateException::class.java) { HistoricalMigration(db, "1", target).convert() }
            assertEquals("9 unresolved historical rows", assertThrows(IllegalStateException::class.java) {
                migration.convert()
            }.message)
            assertEquals("0", value(completed))
            held()
            sql.execute(Path.of("src/test/docker/storage/sensor-evidence.sql").readText())
            sql.execute(Path.of("src/test/docker/storage/resend-evidence.sql").readText())
            sql.execute("""
                CREATE FUNCTION chronicle_v17.interrupt_cursor() RETURNS trigger LANGUAGE plpgsql AS 'BEGIN
                    RAISE EXCEPTION ''cursor interrupted'';
                END';
                CREATE TRIGGER fail_progress AFTER UPDATE ON chronicle_v17.conversion
                    FOR EACH ROW EXECUTE FUNCTION chronicle_v17.interrupt_cursor()
            """)
            assertEquals("P0001", assertThrows(SQLException::class.java) { migration.convert() }.sqlState)
            assertEquals("0", value("SELECT last_key FROM chronicle_v17.conversion"))
            assertEquals("0", value("SELECT count(*) FROM public.android_sensor_bursts"))
            assertEquals("0", value("SELECT count(*) FROM public.historical_sensor_samples"))
            sql.execute("DROP TRIGGER fail_progress ON chronicle_v17.conversion")
            // Fail only at final verification, after the import batch committed.
            sql.execute("""
                CREATE TRIGGER fail_final AFTER UPDATE ON chronicle_v17.conversion
                    FOR EACH ROW WHEN (NEW.last_key = 0) EXECUTE FUNCTION chronicle_v17.interrupt_cursor()
            """)
            assertEquals("P0001", assertThrows(SQLException::class.java) { migration.convert() }.sqlState)
            assertEquals("0", value(completed))
            assertEquals("3", value("SELECT count(*) FROM public.historical_sensor_samples"))
            assertEquals("1", value("SELECT count(*) FROM chronicle_v17.conversion WHERE last_key > 0"))
            sql.execute("DROP TRIGGER fail_final ON chronicle_v17.conversion")
        }

        fun checkRepeatedConversion() {
            repeat(2) {
                migration.convert()
                assertEquals("1", value(completed))
                held()
                assertEquals("2", value("SELECT count(*) FROM public.android_sensor_bursts"))
                assertEquals("3", value("SELECT count(*) FROM public.historical_sensor_samples"))
                assertEquals("3", value("SELECT count(*) FROM public.client_sensor_ids"))
                assertEquals("0", value("SELECT sum(unmapped_rows) FROM chronicle_v17.unresolved"))
            }
            sql.execute("INSERT INTO public.chronicle_storage_history (baseline) VALUES ('v17-cutover-approved')")
        }

        fun checkRevokedApproval() {
            assertThrows(IllegalStateException::class.java) { migration.convert() }
            assertEquals("1", value(completed))
            sql.execute("DELETE FROM public.chronicle_storage_history WHERE baseline = 'v17-cutover-approved'")
            sql.execute("UPDATE public.v17_sensor_evidence SET source_sha256 = sha256(source_sha256)")
            assertThrows(IllegalStateException::class.java) { migration.convert() }
            assertEquals("0", value(completed))
        }
    }

    /** V9_5 must also protect the converted audit table, where the application has INSERT only. */
    private fun verifyAuditReplay(
        db: Connection, event: String, v17Fingerprint: String? = null,
    ) = db.withTransaction(rollbackOnSuccess = true) {
        db.createStatement().use { sql ->
            sql.executeQuery("""
                SELECT count(*) FROM pg_trigger WHERE tgrelid = 'public.audit'::regclass
                    AND tgfoid = 'public.chronicle_check_audit_replay()'::regprocedure AND tgenabled = 'O'
            """).use { rows -> check(rows.next()); assertEquals(1, rows.getInt(1)) }
            fun insert(details: String) = sql.updateFixture("""
                INSERT INTO public.audit (event_id, object_acl_key_hex, principal_securable_id, principal_type,
                    principal_id, action, study_id, organization_id, description, details, occurred_at)
                VALUES (?, 'ab', '00000000-0000-4000-8000-000000000027', 'USER', 'fixture', 'VIEW',
                    '00000000-0000-4000-8000-000000000001', '00000000-0000-4000-8000-000000000028',
                    'Audit replay', ?, '2026-01-01 01:00:00Z')
                ON CONFLICT DO NOTHING
            """, event, details)
            fun fingerprint(): String {
                sql.execute("RESET ROLE")
                return sql.queryFixture("""
                    SELECT encode(sha256(record_send(ROW(
                        event_id, object_acl_key_hex, principal_securable_id, principal_type, principal_id,
                        action, study_id, organization_id, description, details, occurred_at,
                        client_ip_ref, user_agent, request_path, request_method
                    ))), 'hex') FROM public.audit WHERE event_id = ?
                """, event) { rows ->
                    check(rows.next())
                    rows.getString(1).also { check(!rows.next()) }
                }
            }
            val details = """{"revision":  1}"""
            if (v17Fingerprint == null) {
                sql.execute("SET LOCAL ROLE chronicle_app")
                assertEquals(1, insert(details))
            }
            val original = fingerprint()
            if (v17Fingerprint != null) assertEquals(v17Fingerprint, original)
            sql.execute("SET LOCAL ROLE chronicle_app")
            assertEquals(0, insert(details))
            for (changed in listOf("""{"revision": 2}""", """{"revision":1}""")) {
                val point = db.setSavepoint()
                assertEquals("23505", assertThrows(SQLException::class.java) { insert(changed) }.sqlState)
                db.rollback(point)
            }
            assertEquals(original, fingerprint())
        }
    }
}
