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
        DriverManager.getConnection(url, "testuser", password).use { db ->
            db.createStatement().use {
                // The framework runs before Flyway. Undo its V18 additions only in this empty predecessor
                // fixture. The published export runner also compiles this test against the V17 framework.
                it.execute("""
                    ALTER TABLE public.chronicle_usage_events DROP COLUMN IF EXISTS service_class,
                        DROP COLUMN IF EXISTS standby_bucket;
                    ALTER TABLE public.study_limits DROP COLUMN IF EXISTS participant_limit;
                """)
                if (target == "11") {
                    // The current framework adds three columns that a released V11 install lacks.
                    it.execute("""
                        ALTER TABLE public.chronicle_usage_events DROP COLUMN random_device_id,
                            DROP COLUMN usage_identity_version, DROP COLUMN uncertain_reread
                    """)
                }
            }
            // Pin the predecessor shapes before inserting any fixture rows.
            fun columns(table: String): List<String> = db.metaData.getColumns(null, "public", table, null).use { rows ->
                buildList { while (rows.next()) add(rows.getString("COLUMN_NAME")) }
            }
            val usage = listOf(
                "study_id", "participant_id", "app_package_name", "activity_class", "interaction_type", "event_type",
                "event_timestamp", "timezone", "username", "application_label", "uploaded_at", "client_event_id",
                "random_device_id", "usage_identity_version", "uncertain_reread",
            )
            check(columns("chronicle_usage_events") == if (target == "11") usage.dropLast(3) else usage)
            check(columns("study_limits") == listOf("study_id", "study_duration", "data_retention", "study_ends", "data_expires"))
            db.metaData.getColumns(null, "public", "ios_user_identification", "answer").use {
                check(it.next() && it.getString("IS_NULLABLE") == "NO")
            }
        }
    }
}
