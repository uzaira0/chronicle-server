package com.openlattice.chronicle.storage

import com.geekbeast.configuration.postgres.PostgresFlavor
import com.geekbeast.postgres.PostgresDatatype
import com.openlattice.chronicle.services.upload.UsageEventQueueEntry
import com.openlattice.chronicle.storage.ChroniclePostgresTables.Companion.MAX_BIND_PARAMETERS
import com.openlattice.chronicle.storage.PostgresEventColumns.Companion.TIMESTAMP
import com.openlattice.chronicle.storage.PostgresEventColumns.Companion.UPLOADED_AT
import com.openlattice.chronicle.storage.PostgresEventColumns.Companion.USAGE_IDENTITY_VERSION
import com.openlattice.chronicle.storage.PostgresEventColumns.Companion.USAGE_RANDOM_DEVICE_ID
import com.openlattice.chronicle.storage.PostgresEventTables.Companion.DELETE_LOGICAL_DUPLICATE_USAGE_EVENTS
import com.openlattice.chronicle.storage.PostgresEventTables.Companion.USAGE_EVENT_INSERT_COLUMNS
import com.openlattice.chronicle.storage.PostgresEventTables.Companion.buildMultilineInsertUsageEvents
import com.openlattice.chronicle.util.LogSanitizer
import com.zaxxer.hikari.HikariDataSource
import org.slf4j.Logger
import java.security.InvalidParameterException
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.Types

internal object UsageEventStorageWriter {
    private val eventColumns = USAGE_EVENT_INSERT_COLUMNS.drop(2)
    private val eventInsertBatchSize = (MAX_BIND_PARAMETERS - 1) / USAGE_EVENT_INSERT_COLUMNS.size
    private const val UNKNOWN_DEVICE_RECEIPT = "CH013"

    fun writeByFlavor(
        storageResolver: StorageResolver,
        entriesByFlavor: Map<PostgresFlavor, List<UsageEventQueueEntry>>,
        logger: Logger,
        afterWrite: (List<UsageEventQueueEntry>) -> Unit = {},
    ) {
        entriesByFlavor.forEach { (flavor, entries) ->
            if (entries.isEmpty()) return@forEach
            when (flavor) {
                PostgresFlavor.VANILLA, PostgresFlavor.ANY -> write(
                    storageResolver.getEventStorageWithFlavor(PostgresFlavor.VANILLA), entries, logger, afterWrite,
                )
                else -> throw InvalidParameterException("Invalid postgres flavor: ${flavor.name}")
            }
        }
    }

    internal fun write(
        hds: HikariDataSource,
        queuedData: List<UsageEventQueueEntry>,
        logger: Logger,
        afterWrite: (List<UsageEventQueueEntry>) -> Unit,
    ): Int {
        if (queuedData.isEmpty()) return 0
        return PinnedPlatformConnection.resolve(hds).connection.use { connection ->
            val data = ErasedUsageEventFilter.retainPermitted(connection, queuedData)
            if (data.isEmpty()) return@use 0
            val (modern, legacy) = data.partition { it.data[USAGE_IDENTITY_VERSION.name]?.value != null }
            val inserted = insert(connection, modern, modern = true, logger) + insert(connection, legacy, modern = false, logger)
            finalizeLegacyRows(connection, legacy, logger)
            afterWrite(data)
            inserted
        }
    }

    private fun insert(
        connection: Connection, data: List<UsageEventQueueEntry>, modern: Boolean, logger: Logger,
    ): Int = data.chunked(eventInsertBatchSize).sumOf { batch ->
        connection.prepareStatement(buildMultilineInsertUsageEvents(batch.size, modern)).use { statement ->
            batch.forEachIndexed { row, event ->
                val base = row * USAGE_EVENT_INSERT_COLUMNS.size
                statement.setString(base + 1, event.studyId.toString())
                statement.setString(base + 2, event.participantId)
                eventColumns.forEachIndexed { offset, column ->
                    val value = when (column) {
                        UPLOADED_AT -> event.uploadedAt
                        USAGE_RANDOM_DEVICE_ID -> event.randomDeviceId
                        else -> event.data[column.name]?.value
                    }
                    bindColumn(statement, base + offset + 3, column.datatype, value)
                }
            }
            val inserted = statement.executeUpdate()
            val ambiguous = generateSequence(statement.warnings) { it.nextWarning }
                .count { it.sqlState == UNKNOWN_DEVICE_RECEIPT }
            if (ambiguous > 0) logger.info("Kept {} ambiguous historical Android usage receipts", ambiguous)
            logger.info(
                "Inserted {} Android usage events for studies = {}, participantRefs = {}",
                inserted, batch.map { it.studyId }.toSet(),
                LogSanitizer.stableFingerprints(batch.map { it.participantId }.toSet(), "participant"),
            )
            inserted
        }
    }

    private fun bindColumn(statement: PreparedStatement, index: Int, type: PostgresDatatype, value: Any?) {
        when (type) {
            PostgresDatatype.TEXT -> if (value == null) statement.setNull(index, Types.VARCHAR)
                else statement.setString(index, value as String)
            PostgresDatatype.TIMESTAMPTZ -> statement.setObject(index, odtFromUsageEventColumn(value))
            PostgresDatatype.INTEGER -> statement.setObject(index, value, Types.INTEGER)
            PostgresDatatype.SMALLINT -> statement.setObject(index, value, Types.SMALLINT)
            PostgresDatatype.BOOLEAN -> statement.setObject(index, value, Types.BOOLEAN)
            else -> statement.setObject(index, value)
        }
    }

    private fun finalizeLegacyRows(
        connection: Connection, data: List<UsageEventQueueEntry>, logger: Logger,
    ) {
        data.groupBy { Triple(it.studyId, it.participantId, it.randomDeviceId) }
            .forEach { (scope, rows) ->
                val (study, participant, device) = scope
                val timestamps = rows.mapNotNull { odtFromUsageEventColumn(it.data[TIMESTAMP.name]?.value) }
                if (timestamps.isEmpty()) return@forEach
                val from = timestamps.min()
                val to = timestamps.max()
                connection.prepareStatement("SELECT public.chronicle_fill_scoped_usage_zones(?, ?, ?, ?, ?)").use { statement ->
                    statement.setString(1, study.toString())
                    statement.setString(2, participant)
                    statement.setObject(3, device)
                    statement.setObject(4, from)
                    statement.setObject(5, to)
                    statement.executeQuery().use { result ->
                        result.next()
                        logger.info("Filled {} blank usage-event time zones", result.getLong(1))
                    }
                }
                connection.prepareStatement(DELETE_LOGICAL_DUPLICATE_USAGE_EVENTS).use { statement ->
                    statement.setString(1, study.toString())
                    statement.setString(2, participant)
                    statement.setObject(3, device)
                    statement.setObject(4, from)
                    statement.setObject(5, to)
                    logger.info("Removed {} logical duplicate usage events", statement.executeUpdate())
                }
            }
    }
}
