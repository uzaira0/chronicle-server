package com.openlattice.chronicle.upgrades

import com.openlattice.chronicle.contract.ChronicleContractTestSchema as Schema
import org.junit.Assume.assumeNotNull
import org.junit.Test
import java.sql.DriverManager

/** Only run by src/test/docker/storage/run-transition.sh on disposable loopback instances. */
class StorageTransitionTest {
    @Test fun bootstrapV17() {
        val port = System.getenv("STORAGE_V17_PORT")
        assumeNotNull(port)
        val url = "jdbc:postgresql://127.0.0.1:${port.toInt()}/chronicle_migration_test"
        val password = System.getenv("POSTGRES_PASSWORD")
        DriverManager.getConnection(url, "testuser", password).use { Schema.applyFrameworkBootstrap(it) }
        val target = if (System.getenv("STORAGE_MIGRATION_TEST") == "11") "11" else "17"
        val result = FlywayMigrationService.baseConfiguration().target(target)
            .dataSource(url, "testuser", password).load().migrate()
        check(result.success && result.targetSchemaVersion == target)
        if (target == "11") {
            DriverManager.getConnection(url, "testuser", password).use { db ->
                db.createStatement().use {
                    // The current framework adds three columns that a released V11 install lacks.
                    it.execute("""
                        ALTER TABLE public.chronicle_usage_events DROP COLUMN random_device_id,
                            DROP COLUMN usage_identity_version, DROP COLUMN uncertain_reread
                    """)
                }
            }
        }
    }
}
