package com.openlattice.chronicle.services

import com.openlattice.chronicle.storage.StorageLayout
import com.openlattice.chronicle.storage.StorageResolver
import com.openlattice.chronicle.storage.rls.RLSRequestContext
import org.slf4j.LoggerFactory
import org.springframework.scheduling.annotation.Scheduled
import java.sql.SQLException
import java.util.UUID

/**
 * PostgreSQL timestamps the first successful heartbeat at startup and each subsequent write.
 * A failed heartbeat ends that segment so recovery cannot erase the gap in ServerAvailability.
 */
public open class ServerAvailabilityRecorder(private val storageResolver: StorageResolver) {
    @Volatile private var segment: UUID? = null

    // A failed heartbeat (database unreachable, pool timeout, unsupported layout) is the gap the download reports.
    @Scheduled(initialDelay = 0, fixedDelay = HEARTBEAT_MILLIS)
    public open fun heartbeat(): Unit = RLSRequestContext.withSystemContext {
        try {
            recordHeartbeat()
        } catch (failure: SQLException) {
            heartbeatFailed(failure)
        } catch (failure: IllegalStateException) {
            heartbeatFailed(failure)
        }
    }

    private fun recordHeartbeat() {
        storageResolver.getPlatformStorage().connection.use { connection ->
            if (!StorageLayout.isModern(connection)) {
                segment = null
                return
            }
            val id = segment ?: UUID.randomUUID()
            connection.prepareStatement(UPSERT_SQL).use { statement ->
                statement.setObject(1, id)
                statement.executeUpdate()
            }
            segment = id
        }
    }

    private fun heartbeatFailed(failure: Exception) {
        segment = null
        logger.warn("Could not record the server heartbeat", failure)
    }

    private companion object {
        private val logger = LoggerFactory.getLogger(ServerAvailabilityRecorder::class.java)
        const val HEARTBEAT_MILLIS = 60_000L
        private val UPSERT_SQL = """
            INSERT INTO server_availability (run_id, started_at, ended_at)
            VALUES (?, statement_timestamp(), statement_timestamp())
            ON CONFLICT (run_id) DO UPDATE SET ended_at = greatest(server_availability.ended_at, excluded.ended_at)
        """.trimIndent()
    }
}
