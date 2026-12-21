package com.openlattice.chronicle.contract

import com.geekbeast.postgres.PostgresTableDefinition
import com.geekbeast.configuration.postgres.PostgresConfiguration
import com.openlattice.chronicle.configuration.ChronicleStorageConfiguration
import java.util.Properties
import java.util.UUID
import com.openlattice.chronicle.upgrades.FlywayMigrationCommand
import com.openlattice.chronicle.upgrades.FlywayMigrationService
import org.flywaydb.core.Flyway
import org.flywaydb.core.api.output.MigrateResult
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.utility.MountableFile
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.containers.wait.strategy.WaitAllStrategy
import org.testcontainers.utility.DockerImageName
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.time.Duration
import java.time.Instant

/**
 * Single source for the Testcontainers schema/migration bootstrap shared by the
 * contract suites (CollectionModuleCoverageMatrixDbTest, PayloadFixtureIngestionTest, IosPayloadFixtureIngestionTest)
 * and FlywayMigrationCorpusTest. Any bootstrap change (new framework table, role
 * grant, migration-runner change) belongs HERE — the suites must never validate
 * against divergent schemas.
 *
 * The migration corpus is executed by REAL Flyway (the same flyway-core the production
 * FlywayMigrationService runs), from the same classpath location — not a hand-rolled
 * file loop — so statement splitting, ordering, and naming validation are
 * production-faithful.
 */
object ChronicleContractTestSchema {

    // Testcontainers needs a digest without a tag. Only the production pin follows toolchain-manifest.yaml.
    const val PROD_POSTGRES_IMAGE = "percona/percona-distribution-postgresql@sha256:2af146d94fab086733f5e338b8b58322ff499ec288512d3afd7c341985918b8e"
    // Percona 18.7.1-2, the same V17 predecessor used by docker/storage/run-transition.sh.
    private const val LEGACY_POSTGRES_IMAGE = "percona/percona-distribution-postgresql@sha256:" +
        "f4749a863c836416261ad31f5b2af77a4841c39314dff92310f8a8dd08e86638"
    const val TEST_PASSWORD = "testpass"
    const val BOOTSTRAP_MAXIMUM_POOL_SIZE = 2
    const val RUNTIME_USERNAME = "chronicle_app"
    const val RUNTIME_PASSWORD = "chronicle-app-test-password"
    const val LOCK_TIMEOUT = "15s"
    const val STATEMENT_TIMEOUT = "30s"

    fun prodPostgresContainer(databaseName: String, preload: String? = null): PostgreSQLContainer<*> =
        postgresContainer(PROD_POSTGRES_IMAGE, databaseName, preload)

    fun legacyPostgresContainer(databaseName: String, preload: String? = null): PostgreSQLContainer<*> =
        postgresContainer(LEGACY_POSTGRES_IMAGE, databaseName, preload)

    private fun postgresContainer(image: String, databaseName: String, preload: String?): PostgreSQLContainer<*> =
        PostgreSQLContainer(
            DockerImageName.parse(image).asCompatibleSubstituteFor("postgres")
        ).apply {
            withDatabaseName(databaseName)
            withUsername("testuser")
            withPassword(TEST_PASSWORD)
            // The image otherwise initializes SQL_ASCII and counts UTF-8 bytes as characters.
            withEnv("POSTGRES_INITDB_ARGS", "--encoding=UTF8")
            // Explicit command, mirroring TdePrincipalKeyRotationTest: the Percona image's
            // entrypoint misbehaves under the PostgreSQLContainer default command wiring.
            // Bound every test connection, including direct barrier/observer connections.
            // Flyway clears these limits in its migration session.
            val command = mutableListOf(
                "postgres", "-c", "fsync=off", "-c", "lock_timeout=$LOCK_TIMEOUT",
                "-c", "statement_timeout=$STATEMENT_TIMEOUT",
            )
            preload?.let { command.addAll(listOf("-c", "shared_preload_libraries=$it")) }
            withCommand(*command.toTypedArray())
            // Recreate the container if its mapped port never becomes ready.
            withStartupAttempts(2)
            // The Percona image routes server logs through a logging collector, so the
            // default log-message wait never matches; wait on the port, then on pg_isready
            // so start() only returns once queries are accepted ("starting up" window) —
            // @ClassRule users connect immediately after start.
            waitingFor(
                WaitAllStrategy(WaitAllStrategy.Mode.WITH_OUTER_TIMEOUT)
                    .withStrategy(Wait.forListeningPort())
                    .withStrategy(Wait.forSuccessfulCommand("pg_isready"))
                    .withStartupTimeout(Duration.ofMinutes(3))
            )
        }

    fun waitForQueryReady(container: PostgreSQLContainer<*>, timeout: Duration = Duration.ofMinutes(2)) {
        val deadline = Instant.now().plus(timeout)
        var last: Exception? = null
        while (Instant.now().isBefore(deadline)) {
            last = queryOnce(container) ?: return
            Thread.sleep(500)
        }
        throw IllegalStateException("Postgres container never became query-ready", last)
    }

    /** Runs `SELECT 1` once; returns the failure, or null when the container answered. */
    private fun queryOnce(container: PostgreSQLContainer<*>): Exception? =
        try {
            container.createConnection("").use { conn ->
                conn.createStatement().use { it.execute("SELECT 1") }
            }
            null
        } catch (e: Exception) {
            e
        }

    /**
     * The table definitions `FlywayMigrationCommand` registers before Flyway runs, from the same list
     * ([FlywayMigrationCommand.frameworkTables]); rhizome's `PostgresTableManager` skips a name it has already
     * registered, so the first definition of each name is the one production creates.
     */
    fun frameworkTableDefinitions(): List<PostgresTableDefinition> =
        FlywayMigrationCommand.frameworkTables().flatMap { it.tables().toList() }.distinctBy { it.name }

    /**
     * Framework base schema (every table the rhizome PostgresTables framework creates
     * in production, constraints included) and the `chronicle` JDBC application role that
     * the migration corpus GRANT/REVOKEs against. Tables only, for a test of a database whose framework indexes were
     * never created (V16 refuses it); everything else prepares a database with [applyFrameworkBootstrap].
     */
    fun applyFrameworkTablesWithoutIndexes(conn: Connection) {
        bootstrapApplicationRoles(conn)
        conn.createStatement().use { stmt ->
            for (table in frameworkTableDefinitions()) {
                stmt.execute(table.createTableQuery())
            }
            stmt.execute(FlywayMigrationService.ENSURE_CHRONICLE_ROLE_SQL)
        }
    }

    /**
     * The framework indexes `FlywayMigrationCommand` creates before Flyway runs: its owner pool sets
     * `initializeIndices = true`, so rhizome's `PostgresTableManager.registerTables` runs each table's index SQL.
     */
    private fun applyFrameworkIndexes(conn: Connection) {
        conn.createStatement().use { stmt ->
            for (table in frameworkTableDefinitions()) {
                table.indexes.forEach { stmt.execute(it.sql()) }
            }
        }
    }

    /**
     * Framework tables and their indexes, as the owner migration command creates them before Flyway. The only public
     * bootstrap: V16 refuses to run on a database whose framework indexes were never created.
     */
    fun applyFrameworkBootstrap(conn: Connection) {
        applyFrameworkTablesWithoutIndexes(conn)
        applyFrameworkIndexes(conn)
    }

    /** Real Flyway with the exact production configuration (single source: FlywayMigrationService). */
    fun flywayFor(jdbcUrl: String, username: String, password: String): Flyway =
        FlywayMigrationService.baseConfiguration()
            .dataSource(jdbcUrl, username, password)
            .load()

    fun migrate(container: PostgreSQLContainer<*>): MigrateResult =
        flywayFor(container.jdbcUrl, container.username, container.password).migrate()

    /** Framework bootstrap + full Flyway corpus, as shipped through V17. */
    fun applyFrameworkSchemaAndMigrations(container: PostgreSQLContainer<*>) {
        container.createConnection("").use(::applyFrameworkBootstrap)
        val result = migrate(container)
        check(result.success) { "Flyway corpus failed to apply: ${result.warnings}" }
    }

    /** Use the shipped PG19 installer. V17 has no combined usage export for the native replay. */
    fun applyFreshStorage(container: PostgreSQLContainer<*>) {
        waitForQueryReady(container)
        container.createConnection("").use { connection ->
            bootstrapApplicationRoles(connection)
            connection.createStatement().use { sql ->
                sql.execute("CREATE EXTENSION pg_tde")
                sql.execute("SELECT pg_tde_add_database_key_provider_file('fixture', '/dev/shm/replay.per')")
                sql.execute("SELECT pg_tde_create_key_using_database_key_provider('replay_key', 'fixture')")
                sql.execute("SELECT pg_tde_set_key_using_database_key_provider('replay_key', 'fixture')")
                sql.execute("ALTER DATABASE \"${container.databaseName}\" SET default_table_access_method = tde_heap")
            }
        }
        for (path in listOf("storage", "storage-bootstrap")) {
            container.copyFileToContainer(MountableFile.forHostPath("src/main/resources/db/$path"), "/db/$path")
        }
        val result = container.execInContainer(
            "bash", "/db/storage-bootstrap/install.sh", "-U", container.username, "-d", container.databaseName,
        )
        check(result.exitCode == 0) { "Fresh storage installation failed: ${result.stderr}" }
    }

    /** Restore the standard public schema only inside a suite's private container. */
    fun clearSchema(container: PostgreSQLContainer<*>) {
        container.createConnection("").use { connection ->
            connection.createStatement().use {
                it.execute("DROP SCHEMA public CASCADE; CREATE SCHEMA public AUTHORIZATION pg_database_owner; GRANT USAGE ON SCHEMA public TO PUBLIC")
            }
        }
    }

    /** Each case exercises the full fresh schema and its real default privileges. */
    fun resetSchemaAndMigrations(container: PostgreSQLContainer<*>) {
        clearSchema(container)
        applyFrameworkSchemaAndMigrations(container)
    }

    /**
     * Run the shipped role bootstrap before schema creation so Flyway's REVOKEs remain effective.
     */
    fun bootstrapApplicationRoles(conn: Connection) {
        FlywayMigrationService.prepareMigrationConnection(conn)
        val script = generateSequence(Path.of("").toAbsolutePath()) { it.parent }
            .map { it.resolve("docker/init-db-roles.sql") }
            .first { Files.isRegularFile(it) }
        conn.createStatement().use { stmt ->
            stmt.execute(Files.readString(script))
            stmt.execute("ALTER ROLE $RUNTIME_USERNAME LOGIN NOSUPERUSER NOBYPASSRLS PASSWORD '$RUNTIME_PASSWORD'")
        }
    }

    fun createDatabase(container: PostgreSQLContainer<*>, prefix: String): String {
        val database = "${prefix}_${UUID.randomUUID().toString().replace("-", "")}"
        container.createConnection("").use { connection ->
            connection.createStatement().use { it.execute("CREATE DATABASE $database") }
        }
        return container.jdbcUrl.substringBeforeLast('/') + "/$database"
    }

    fun storageConfigurations(container: PostgreSQLContainer<*>, maximumPoolSize: Int): Map<String, PostgresConfiguration> {
        fun configuration(username: String, password: String, size: Int) = PostgresConfiguration(
            Properties().apply {
                setProperty("jdbcUrl", container.jdbcUrl)
                setProperty("username", username)
                setProperty("password", password)
                setProperty("maximumPoolSize", size.toString())
            }, initializeTables = false, initializeIndices = false,
        )
        val runtime = configuration(RUNTIME_USERNAME, RUNTIME_PASSWORD, maximumPoolSize)
        val owner = configuration(container.username, container.password, BOOTSTRAP_MAXIMUM_POOL_SIZE)
        owner.hikariConfiguration.setProperty("minimumIdle", "0")
        return mapOf("default" to runtime, "chronicle" to runtime, "platform_read" to runtime,
            ChronicleStorageConfiguration.DEFAULT_BOOTSTRAP_STORAGE to owner)
    }

    /**
     * One shared V17 container, bootstrapped exactly once with
     * [applyFrameworkSchemaAndMigrations], for the read-only matrix suite and the
     * fixture-ingestion suite. The ingestion suite only inserts rows (per-family
     * participants, ON CONFLICT semantics) and the matrix suite only reads
     * pg_catalog/information_schema, so sharing is order-independent. Intentionally
     * never stopped here: Testcontainers' Ryuk reaps it when the test JVM exits.
     */
    val sharedPostgres: PostgreSQLContainer<*> by lazy {
        val container = legacyPostgresContainer("chronicle_contract_test")
        container.start()
        waitForQueryReady(container)
        applyFrameworkSchemaAndMigrations(container)
        container
    }
}
