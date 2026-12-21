package com.openlattice.chronicle.services

import com.openlattice.chronicle.storage.rls.RLSRequestContext
import com.openlattice.chronicle.observability.ChronicleMetrics

import com.geekbeast.postgres.streams.BasePostgresIterable
import com.geekbeast.postgres.streams.PreparedStatementHolderSupplier
import com.openlattice.chronicle.postgres.ResultSetAdapters
import com.openlattice.chronicle.storage.ChroniclePostgresTables.Companion.SYSTEM_APPS
import com.openlattice.chronicle.storage.PostgresEventColumns.Companion.APP_PACKAGE_NAME
import com.openlattice.chronicle.storage.StorageResolver
import com.openlattice.chronicle.util.SqlFailures
import org.slf4j.LoggerFactory
import java.sql.SQLException
import org.springframework.scheduling.annotation.Scheduled

private const val SYSTEM_APPS_REFRESH_INTERVAL_MILLIS = 60 * 60 * 1000L

/**
 * @author alfoncenzioka &lt;alfonce@openlattice.com&gt;
 * @author Matthew Tamayo-Rios &lt;matthew@openlattice.com&gt;
 */
public open class ScheduledTasksManager(
        private val storageResolver: StorageResolver
) {

    internal companion object {
        private val logger = LoggerFactory.getLogger(ScheduledTasksManager::class.java)
    }

    @Volatile
    private var _systemAppPackageNames: Set<String> = emptySet()

    /** The last successfully loaded set, empty until the first load; callers filter with whatever is loaded. */
    public val systemAppPackageNames: Set<String> get() = _systemAppPackageNames

    // reason: scheduled-task boundary — a cache-refresh failure must be logged, not propagated
    // out of the scheduler thread where it could halt future runs
    @Suppress("TooGenericExceptionCaught")
    @Scheduled(fixedRate = SYSTEM_APPS_REFRESH_INTERVAL_MILLIS)
    public fun refreshSystemApps(): Unit = RLSRequestContext.withSystemContext {
        try {
            seedSystemApps()
            val apps = BasePostgresIterable(
                PreparedStatementHolderSupplier(
                    hds = storageResolver.getPlatformStorage(),
                    sql = "SELECT ${APP_PACKAGE_NAME.name} from ${SYSTEM_APPS.name}"
                ){}
            ){
                ResultSetAdapters.systemApp(it)
            }.toSet()
            // Atomic swap — readers never see a partially-updated set
            _systemAppPackageNames = apps
            logger.info("loaded ${apps.size} system apps into cache")
        } catch (ex: Exception) {
            ChronicleMetrics.recordBackgroundTaskFailure(ChronicleMetrics.BackgroundTask.SYSTEM_APPS)
            logger.error("Failed to refresh system apps cache", ex)
        }
    }

    /**
     * Adds every package in [SYSTEM_APPS_RESOURCE]; existing rows, including ones added by hand, stay. A database
     * failure is logged as its SQL state only, like the read below, without driver text.
     */
    private fun seedSystemApps() = try {
        insertBundledSystemApps()
    } catch (failure: SQLException) {
        throw SqlFailures.sanitize(failure)
    }

    private fun insertBundledSystemApps() {
        val packages = bundledSystemApps()
        storageResolver.getPlatformStorage().connection.use { connection ->
            connection.prepareStatement(
                "INSERT INTO ${SYSTEM_APPS.name} (${APP_PACKAGE_NAME.name}) " +
                    "SELECT unnest(?::text[]) ON CONFLICT (${APP_PACKAGE_NAME.name}) DO NOTHING"
            ).use { statement ->
                statement.setArray(1, connection.createArrayOf("text", packages.toTypedArray()))
                statement.executeUpdate()
            }
        }
    }
}

internal const val SYSTEM_APPS_RESOURCE = "system-apps.txt"

/** The package names listed in [SYSTEM_APPS_RESOURCE], comments and blank lines dropped. */
internal fun bundledSystemApps(): List<String> {
    val text = checkNotNull(ScheduledTasksManager::class.java.classLoader.getResource(SYSTEM_APPS_RESOURCE)) {
        "$SYSTEM_APPS_RESOURCE is missing from the server jar"
    }.readText()
    return text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }.distinct().toList()
}
