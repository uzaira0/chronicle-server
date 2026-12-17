package com.openlattice.chronicle.upgrades

import java.nio.file.Files
import java.nio.file.Path
import java.util.Properties
import com.codahale.metrics.MetricRegistry
import com.codahale.metrics.health.HealthCheckRegistry
import com.fasterxml.jackson.module.kotlin.readValue
import com.geekbeast.configuration.postgres.PostgresConfiguration
import com.geekbeast.jdbc.DataSourceManager
import com.geekbeast.mappers.mappers.ObjectMappers
import com.geekbeast.postgres.PostgresTables
import com.openlattice.chronicle.auditing.PostgresAuditingManager
import com.openlattice.chronicle.configuration.ChronicleStorageConfiguration
import com.openlattice.chronicle.mapstores.stats.TransactionOnlyParticipantStatsCache
import com.openlattice.chronicle.pods.tables.PostgresTablesPod
import com.openlattice.chronicle.pods.tables.PostgresDataTablesPod
import com.openlattice.chronicle.pods.tables.PostgresEventTablesPod
import com.openlattice.chronicle.services.delete.DataDeletionOrchestrator
import com.openlattice.chronicle.services.delete.RestoreContinuityReconciler
import com.openlattice.chronicle.storage.ChronicleStorage
import com.openlattice.chronicle.storage.HistoricalMigration
import com.openlattice.chronicle.storage.StorageResolver
import com.openlattice.chronicle.storage.rls.RLSRequestContext
import org.flywaydb.core.api.FlywayException
import org.postgresql.util.PSQLException
import org.postgresql.util.ServerErrorMessage

/**
 * Owner-credential, one-shot Flyway entry point for hardened deployments.
 *
 * The long-running backend connects as chronicle_app and must never receive DDL ownership.
 * Operators run this command in a short-lived container attached only to the database network.
 */
public object FlywayMigrationCommand {
    @JvmStatic
    public fun main(args: Array<String>) {
        require(args.isEmpty()) { "FlywayMigrationCommand does not accept command-line arguments" }

        val jdbcUrl = requiredEnvironment("POSTGRES_MIGRATION_JDBC_URL")
        require(jdbcUrl.startsWith("jdbc:postgresql://") && '\n' !in jdbcUrl && '\r' !in jdbcUrl) {
            "POSTGRES_MIGRATION_JDBC_URL must be a PostgreSQL JDBC URL"
        }
        val user = requiredEnvironment("POSTGRES_MIGRATION_USER")
        require(user.matches(Regex("[A-Za-z_][A-Za-z0-9_-]{0,62}"))) {
            "POSTGRES_MIGRATION_USER is not a valid PostgreSQL role name"
        }
        val passwordPath = Path.of(requiredEnvironment("POSTGRES_MIGRATION_PASSWORD_FILE"))
        require(passwordPath.isAbsolute && Files.isRegularFile(passwordPath)) {
            "POSTGRES_MIGRATION_PASSWORD_FILE must identify a mounted regular file"
        }
        val password = Files.readString(passwordPath).trimEnd('\r', '\n')
        require(password.isNotEmpty()) { "PostgreSQL migration password file is empty" }

        migrate(jdbcUrl, user, password, System.getenv("POSTGRES_MIGRATION_MODE"))
    }

    /** Only normal migration reconciles restore checkpoints. Offline conversion never approves cutover. */
    internal fun migrate(jdbcUrl: String, user: String, password: String, mode: String? = null) {
        val properties = poolProperties().apply {
            setProperty("jdbcUrl", jdbcUrl)
            setProperty("username", user)
            setProperty("password", password)
        }
        if (mode == null) return migrate(properties)
        require(mode == "install-v17" || mode == "convert-v17") { "Invalid POSTGRES_MIGRATION_MODE" }

        // The offline guard rejects every other client, including extra connections from our own pools.
        val source = requiredEnvironment("CHRONICLE_RESTORE_SOURCE")
        val target = requiredEnvironment("CHRONICLE_RESTORE_TARGET")
        properties.setProperty("maximumPoolSize", "1")
        val owner = PostgresConfiguration(properties, initializeTables = false, initializeIndices = false)
        val pools = mapOf(DataSourceManager.DEFAULT_DATASOURCE to owner)
        DataSourceManager(pools, HealthCheckRegistry(), MetricRegistry()).use { manager ->
            val pool = manager.getDataSource(DataSourceManager.DEFAULT_DATASOURCE)
            pool.connection.use { db ->
                db.createStatement().use { it.execute(FlywayMigrationService.MIGRATION_SESSION_SQL) }
                val migration = HistoricalMigration(db, source, target)
                if (mode == "install-v17") migration.install(pool) else migration.convert()
            }
        }
        println("$mode complete. V17 cutover still requires independent approval.")
    }

    private fun poolProperties(): Properties {
        val resource = checkNotNull(javaClass.getResourceAsStream("/bootstrap-pools.json"))
        val profiles = resource.use { ObjectMappers.newJsonMapper().readValue<Map<String, Properties>>(it) }
        val profile = System.getenv("POSTGRES_MIGRATION_PROFILE") ?: "default"
        return requireNotNull(profiles[profile]) { "POSTGRES_MIGRATION_PROFILE is not a configured deployment profile" }
    }

    private fun migrate(properties: Properties) {
        try {
            migrateAndReconcile(properties)
        } catch (failure: FlywayException) {
            throw withMigrationHint(failure)
        }
        println("Owner migration and restore continuity complete")
    }

    /**
     * The failure with the recovery hint a migration raised itself (`RAISE EXCEPTION ... USING HINT`, SQLSTATE
     * P0001), or [failure] unchanged when there is none. DataSourceManager keeps pgjdbc's logServerErrorDetail off on
     * every pool, so the server's DETAIL and HINT are left out of each exception message; DETAIL can carry row values
     * and stays out, but a migration's own hint is fixed text written for the operator, who reads this command's
     * uncaught failure in the migrate container's log that `./chronicle update` prints.
     */
    internal fun withMigrationHint(failure: FlywayException): Exception {
        // Explicit types: pgjdbc annotates these getters with Checker Framework nullness, which is not on the
        // classpath, so Kotlin cannot infer them.
        val raised: ServerErrorMessage = generateSequence<Throwable>(failure) { it.cause }
            .filterIsInstance<PSQLException>()
            .mapNotNull { error -> val message: ServerErrorMessage? = error.serverErrorMessage; message }
            .firstOrNull { message -> val state: String? = message.sqlState; state == RAISED_BY_MIGRATION }
            ?: return failure
        val raisedHint: String? = raised.hint
        val hint: String = raisedHint?.takeIf { it.isNotBlank() } ?: return failure
        return IllegalStateException("${failure.message}\nHint: $hint", failure)
    }

    /** SQLSTATE of PL/pgSQL `RAISE EXCEPTION` without its own ERRCODE. */
    private const val RAISED_BY_MIGRATION = "P0001"

    private fun migrateAndReconcile(properties: Properties) {
        val owner = PostgresConfiguration(properties, initializeTables = true, initializeIndices = true)
        val runtime = owner.copy(initializeTables = false, initializeIndices = false)
        DataSourceManager(mapOf(
            DataSourceManager.DEFAULT_DATASOURCE to runtime,
            ChronicleStorage.CHRONICLE.id to runtime,
            ChronicleStorageConfiguration.DEFAULT_BOOTSTRAP_STORAGE to owner,
        ), HealthCheckRegistry(), MetricRegistry()).use { manager ->
            val storage = StorageResolver(manager, ChronicleStorageConfiguration())
            FlywayMigrationService(storage, frameworkTables()).migrate()
            val erasure = DataDeletionOrchestrator(storage, PostgresAuditingManager(storage), TransactionOnlyParticipantStatsCache)
            RLSRequestContext.withSystemContext { RestoreContinuityReconciler(storage, erasure).reconcile() }
        }
    }

    /**
     * The rhizome tables the owner pool registers before Flyway runs, in order; with `initializeIndices` it creates
     * each table and then its indexes, and the first definition of a table name wins.
     */
    internal fun frameworkTables(): List<PostgresTables> = listOf(
        PostgresTablesPod().postgresTables(),
        PostgresDataTablesPod().postgresDataTables(),
        PostgresEventTablesPod().postgresEventTables(),
    )

    private fun requiredEnvironment(name: String): String {
        return requireNotNull(System.getenv(name)?.takeIf { it.isNotBlank() }) {
            "$name is required"
        }
    }
}
