package com.openlattice.chronicle.storage

import com.zaxxer.hikari.HikariDataSource
import org.slf4j.LoggerFactory
import org.springframework.web.context.request.RequestContextHolder
import org.springframework.web.context.request.ServletRequestAttributes
import java.sql.Connection
import java.sql.SQLException
import java.sql.Statement

internal data class MobileCoverage(
    val systemId: String,
    val timeline: String,
    val accepted: String?,
    val backedUpThrough: String?,
    val sensorStorage: Boolean,
) {
    companion object {
        val attribute = MobileCoverage::class.java.name
        private val logger = LoggerFactory.getLogger(MobileCoverage::class.java)

        private const val COVERAGE = "SELECT to_regprocedure('public.chronicle_coverage()') IS NOT NULL"
        private const val STATUS = """$COVERAGE,
            to_regclass('public.android_sensor_bursts') IS NOT NULL
            AND to_regclass('public.streams') IS NOT NULL
            AND to_regclass('public.uploads') IS NOT NULL
            AND to_regclass('public.builds') IS NOT NULL
            AND to_regclass('public.time_zones') IS NOT NULL
            AND to_regclass('public.sources') IS NOT NULL
            AND to_regclass('public.participant_purge_cutoffs') IS NOT NULL
            AND to_regprocedure('public.chronicle_sensor_partitions_ensure(integer)') IS NOT NULL
            AND to_regprocedure('public.chronicle_participant_block_token(uuid,text)') IS NOT NULL"""

        fun afterUpload(pool: HikariDataSource) {
            val owner = checkNotNull(PinnedPlatformConnection.owningConnection(pool))
            PinnedPlatformConnection.afterCommit(pool, attribute) { capture(owner, upload = true) }
        }

        // Keep the physical session that committed the rows. Reborrowing could cross a failover.
        fun capture(connection: Connection, upload: Boolean) {
            val request = (RequestContextHolder.getRequestAttributes() as? ServletRequestAttributes)?.request ?: return
            try {
                connection.createStatement().use { statement ->
                    readMark(statement, upload)?.let { request.setAttribute(attribute, it) }
                }
            } catch (failure: SQLException) {
                logger.warn("Mobile backup coverage unavailable (SQL state {})", failure.sqlState)
            }
        }

        private fun readMark(statement: Statement, upload: Boolean): MobileCoverage? {
            // Published V17 installations have no coverage function.
            val sensorStorage = statement.executeQuery(if (upload) COVERAGE else STATUS).use {
                if (!it.next() || !it.getBoolean(1)) return null
                !upload && it.getBoolean(2)
            }
            return statement.executeQuery("SELECT * FROM public.chronicle_coverage()").use {
                if (!it.next()) return null
                MobileCoverage(it.getString("system_identifier"), it.getString("timeline"),
                    if (upload) it.getString("current_lsn") else null, it.getString("backed_up_through"), sensorStorage)
            }
        }
    }
}
