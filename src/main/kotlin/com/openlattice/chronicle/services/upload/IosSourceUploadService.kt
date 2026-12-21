package com.openlattice.chronicle.services.upload

import com.geekbeast.mappers.mappers.ObjectMappers
import com.geekbeast.postgres.PostgresColumnDefinition
import com.geekbeast.postgres.PostgresDatatype
import com.openlattice.chronicle.android.RejectedUploadRow
import com.openlattice.chronicle.android.UploadRowRejectionReason
import com.openlattice.chronicle.collection.IosBatteryEvent
import com.openlattice.chronicle.collection.IosCollectionSource
import com.openlattice.chronicle.collection.IosMotionActivitySample
import com.openlattice.chronicle.collection.IosNetworkPathEvent
import com.openlattice.chronicle.collection.IosPedometerBin
import com.openlattice.chronicle.collection.IosScreenStateEvent
import com.openlattice.chronicle.collection.IosSoundClassificationWindow
import com.openlattice.chronicle.collection.IosSourceRecord
import com.openlattice.chronicle.collection.IosUserIdentificationPrompt
import com.openlattice.chronicle.mapstores.stats.ParticipantStatsMapstore
import com.openlattice.chronicle.storage.IosSourceTable
import com.openlattice.chronicle.storage.IosSourceTables
import com.openlattice.chronicle.storage.ParticipantPurgeCutoff
import com.openlattice.chronicle.storage.PurgeCutoffBatches
import com.openlattice.chronicle.storage.PostgresColumns
import com.openlattice.chronicle.storage.StorageResolver
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.Types
import java.time.OffsetDateTime
import java.time.temporal.ChronoUnit
import java.util.UUID

/**
 * Stores one iOS source's rows in its own table ([IosSourceTables]): each record once per participant, by the phone's
 * [IosSourceRecord.recordId]. A retried batch inserts nothing new and confirms every row; a record id stored for
 * another device, or stored with other content, refuses the batch with the row's reason, so the phone never drops a
 * row the server does not hold. Rows observed before the participant's erasure cutoff refuse the batch too.
 *
 * The device time ([IosSourceRecord.recordedAt]) and zone are stored as captured. Consent for the one source is the
 * caller's: this service runs inside the upload recheck's transaction.
 */
public abstract class IosSourceUploadService<T : IosSourceRecord>(
    private val storageResolver: StorageResolver,
    public val table: IosSourceTable,
) {
    /** The values of [IosSourceTable.recordColumns] for [record], each with its JSON field name, in column order. */
    protected abstract fun recordFields(record: T): List<Pair<String, Any?>>

    /** The record's first observed instant; the erasure cutoff judges the row by it. */
    protected abstract fun observedAt(record: T): OffsetDateTime

    private val insertSql: String by lazy {
        val columns = IosSourceTables.IDENTITY_COLUMNS + table.recordColumns + PostgresColumns.PRODUCER_VERSION
        """
        INSERT INTO ${table.name} (${columns.joinToString { it.name }})
        VALUES (${columns.joinToString { "?::${sqlType(it)}" }})
        ON CONFLICT (${PostgresColumns.STUDY_ID.name}, ${PostgresColumns.PARTICIPANT_ID.name}, ${IosSourceTables.RECORD_ID.name})
        DO NOTHING
        """.trimIndent()
    }

    private val storedSql: String by lazy {
        val columns = listOf(PostgresColumns.RANDOM_DEVICE_ID, IosSourceTables.RECORD_ID) + comparedColumns
        """
        SELECT ${columns.joinToString { it.name }} FROM ${table.name}
        WHERE ${PostgresColumns.STUDY_ID.name} = ? AND ${PostgresColumns.PARTICIPANT_ID.name} = ?
          AND ${IosSourceTables.RECORD_ID.name} = ANY(?)
        """.trimIndent()
    }

    /** The columns a resend must match, in the order of [sentFields]. */
    private val comparedColumns: List<PostgresColumnDefinition> by lazy {
        listOf(IosSourceTables.RECORDED_AT, PostgresColumns.SENSOR_TIMEZONE) + table.recordColumns + PostgresColumns.PRODUCER_VERSION
    }

    private fun sentFields(record: T): List<Pair<String, Any?>> =
        listOf("recordedAt" to record.recordedAt, "zone" to record.zone) + recordFields(record) +
            ("producerVersion" to record.producerVersion)

    /** Stores [data] for one device; returns the number of rows the table holds as sent (every row, or it throws). */
    public fun upload(studyId: UUID, participantId: String, randomDeviceId: UUID, data: List<T>): Int {
        if (data.isEmpty()) return 0
        requireUploadBatchSize(data.size)
        requireUploadRow(data.mapTo(HashSet()) { it.recordId }.size == data.size) { "Duplicate ${table.source.id} record IDs" }
        return PurgeCutoffBatches.withPermittedBatch(
            storageResolver.getPlatformStorage(), studyId, participantId, data, ::observedAt,
        ) { connection, retained ->
            ParticipantPurgeCutoff.requireResolvedCutoff(data, retained, table.source.id) { it.recordId.toString() }
            persist(connection, studyId, participantId, randomDeviceId, retained)
        }
    }

    private fun persist(connection: Connection, studyId: UUID, participantId: String, randomDeviceId: UUID, rows: List<T>): Int {
        if (rows.isEmpty()) return 0
        connection.prepareStatement(insertSql).use { statement ->
            rows.forEach { record ->
                val values = listOf(studyId, participantId, randomDeviceId, record.recordId, record.recordedAt, record.zone) +
                    recordFields(record).map { it.second } + record.producerVersion
                val columns = IosSourceTables.IDENTITY_COLUMNS + table.recordColumns + PostgresColumns.PRODUCER_VERSION
                columns.forEachIndexed { index, column -> statement.bind(index + 1, column, values[index]) }
                statement.addBatch()
            }
            statement.executeBatch()
        }
        val unconfirmed = unconfirmedRows(connection, studyId, participantId, randomDeviceId, rows)
        if (unconfirmed.isNotEmpty()) {
            throw UploadRowRejectedException(
                "${unconfirmed.size} of ${rows.size} ${table.source.id} rows do not match the stored rows",
                rejectedRows = unconfirmed,
            )
        }
        ParticipantStatsMapstore(storageResolver.getPlatformStorage()).recordIosPingUsing(connection, studyId, participantId)
        return rows.size
    }

    /** The rows the table does not hold as sent: held for another device, not read back, or stored with other content. */
    private fun unconfirmedRows(
        connection: Connection,
        studyId: UUID,
        participantId: String,
        randomDeviceId: UUID,
        rows: List<T>,
    ): List<RejectedUploadRow> {
        val ids = connection.createArrayOf("uuid", rows.map { it.recordId }.toTypedArray())
        val stored = try {
            connection.prepareStatement(storedSql).use { statement ->
                statement.setObject(1, studyId)
                statement.setString(2, participantId)
                statement.setArray(3, ids)
                statement.executeQuery().use { result ->
                    buildMap {
                        while (result.next()) {
                            put(
                                result.getObject(IosSourceTables.RECORD_ID.name, UUID::class.java),
                                result.getObject(PostgresColumns.RANDOM_DEVICE_ID.name, UUID::class.java) to
                                    comparedColumns.map { stored(result, it) },
                            )
                        }
                    }
                }
            }
        } finally {
            ids.free()
        }
        return rows.mapNotNull { record ->
            val id = record.recordId.toString()
            val (device, values) = stored[record.recordId]
                ?: return@mapNotNull RejectedUploadRow(id, UploadRowRejectionReason.MISSING_AFTER_INSERT)
            if (device != randomDeviceId) return@mapNotNull RejectedUploadRow(id, UploadRowRejectionReason.ID_STORED_ELSEWHERE)
            val sent = sentFields(record)
            comparedColumns.indices.firstOrNull { values[it] != comparable(comparedColumns[it], sent[it].second) }
                ?.let { RejectedUploadRow(id, UploadRowRejectionReason.CONTENT_DIFFERS, sent[it].first) }
        }
    }

    private companion object {
        private val mapper = ObjectMappers.getJsonMapper()

        fun sqlType(column: PostgresColumnDefinition): String = when (column.datatype) {
            PostgresDatatype.UUID -> "uuid"
            PostgresDatatype.TIMESTAMPTZ -> "timestamptz"
            PostgresDatatype.BOOLEAN -> "boolean"
            PostgresDatatype.DOUBLE -> "double precision"
            PostgresDatatype.INTEGER -> "integer"
            PostgresDatatype.BIGINT -> "bigint"
            PostgresDatatype.JSONB -> "jsonb"
            PostgresDatatype.TEXT_ARRAY -> "text[]"
            PostgresDatatype.TEXT -> "text"
            else -> error("No iOS source column has type ${column.datatype}")
        }

        fun PreparedStatement.bind(index: Int, column: PostgresColumnDefinition, value: Any?) {
            when {
                value == null -> setNull(index, Types.OTHER)
                column.datatype == PostgresDatatype.TEXT_ARRAY ->
                    setArray(index, connection.createArrayOf("text", (value as Collection<*>).toTypedArray()))
                column.datatype == PostgresDatatype.JSONB -> setString(index, value as String)
                else -> setObject(index, value)
            }
        }

        /** A sent value as the table stores it: timestamps at microsecond precision, arrays as sets, JSON as a tree. */
        fun comparable(column: PostgresColumnDefinition, value: Any?): Any? = when {
            value == null -> null
            // PostgreSQL JDBC rounds bound timestamps to the persisted microsecond precision.
            column.datatype == PostgresDatatype.TIMESTAMPTZ ->
                (value as OffsetDateTime).toInstant().plusNanos(500).truncatedTo(ChronoUnit.MICROS)
            column.datatype == PostgresDatatype.TEXT_ARRAY -> (value as Collection<*>).toSet()
            column.datatype == PostgresDatatype.JSONB -> mapper.readTree(value as String)
            else -> value
        }

        fun stored(result: ResultSet, column: PostgresColumnDefinition): Any? = when (column.datatype) {
            PostgresDatatype.TIMESTAMPTZ -> result.getObject(column.name, OffsetDateTime::class.java)?.toInstant()
            PostgresDatatype.TEXT_ARRAY -> result.getArray(column.name)?.let { (it.array as Array<*>).toSet() }
            PostgresDatatype.JSONB -> result.getString(column.name)?.let(mapper::readTree)
            PostgresDatatype.BIGINT -> result.getObject(column.name, Long::class.javaObjectType)
            PostgresDatatype.INTEGER -> result.getObject(column.name, Int::class.javaObjectType)
            PostgresDatatype.DOUBLE -> result.getObject(column.name, Double::class.javaObjectType)
            PostgresDatatype.BOOLEAN -> result.getObject(column.name, Boolean::class.javaObjectType)
            PostgresDatatype.UUID -> result.getObject(column.name, UUID::class.java)
            else -> result.getString(column.name)
        }
    }
}

/** ios_screen_state rows. */
public open class IosScreenStateUploadService(storageResolver: StorageResolver) :
    IosSourceUploadService<IosScreenStateEvent>(storageResolver, IosSourceTables.SCREEN_STATE) {
    override fun recordFields(record: IosScreenStateEvent): List<Pair<String, Any?>> = listOf(
        "kind" to record.kind.name, "state" to record.state.name, "observedBy" to record.observedBy?.name,
    )

    override fun observedAt(record: IosScreenStateEvent): OffsetDateTime = record.recordedAt
}

/** ios_motion_activity rows. */
public open class IosMotionActivityUploadService(storageResolver: StorageResolver) :
    IosSourceUploadService<IosMotionActivitySample>(storageResolver, IosSourceTables.MOTION_ACTIVITY) {
    override fun recordFields(record: IosMotionActivitySample): List<Pair<String, Any?>> = listOf(
        "startDate" to record.startDate, "confidence" to record.confidence.name, "stationary" to record.stationary,
        "walking" to record.walking, "running" to record.running, "automotive" to record.automotive,
        "cycling" to record.cycling, "unknown" to record.unknown,
    )

    override fun observedAt(record: IosMotionActivitySample): OffsetDateTime = record.startDate
}

/** ios_pedometer rows. */
public open class IosPedometerUploadService(storageResolver: StorageResolver) :
    IosSourceUploadService<IosPedometerBin>(storageResolver, IosSourceTables.PEDOMETER) {
    override fun recordFields(record: IosPedometerBin): List<Pair<String, Any?>> = listOf(
        "binStart" to record.binStart, "binEnd" to record.binEnd, "steps" to record.steps,
        "distanceMeters" to record.distanceMeters, "floorsAscended" to record.floorsAscended,
        "floorsDescended" to record.floorsDescended, "averageActivePace" to record.averageActivePace,
    )

    override fun observedAt(record: IosPedometerBin): OffsetDateTime = record.binStart
}

/** ios_battery rows. */
public open class IosBatteryUploadService(storageResolver: StorageResolver) :
    IosSourceUploadService<IosBatteryEvent>(storageResolver, IosSourceTables.BATTERY) {
    override fun recordFields(record: IosBatteryEvent): List<Pair<String, Any?>> = listOf(
        "level" to record.level, "state" to record.state.name, "lowPowerMode" to record.lowPowerMode,
        "observedBy" to record.observedBy.name,
    )

    override fun observedAt(record: IosBatteryEvent): OffsetDateTime = record.recordedAt
}

/** ios_network_path rows. */
public open class IosNetworkPathUploadService(storageResolver: StorageResolver) :
    IosSourceUploadService<IosNetworkPathEvent>(storageResolver, IosSourceTables.NETWORK_PATH) {
    override fun recordFields(record: IosNetworkPathEvent): List<Pair<String, Any?>> = listOf(
        "status" to record.status.name, "interfaces" to record.interfaces.map { it.name },
        "isExpensive" to record.isExpensive, "isConstrained" to record.isConstrained,
    )

    override fun observedAt(record: IosNetworkPathEvent): OffsetDateTime = record.recordedAt
}

/** ios_sound_classification rows; the labels are stored as their JSON array. */
public open class IosSoundClassificationUploadService(storageResolver: StorageResolver) :
    IosSourceUploadService<IosSoundClassificationWindow>(storageResolver, IosSourceTables.SOUND_CLASSIFICATION) {
    override fun recordFields(record: IosSoundClassificationWindow): List<Pair<String, Any?>> = listOf(
        "windowStart" to record.windowStart, "windowSeconds" to record.windowSeconds,
        "labels" to ObjectMappers.getJsonMapper().writeValueAsString(record.labels),
    )

    override fun observedAt(record: IosSoundClassificationWindow): OffsetDateTime = record.windowStart
}

/** ios_user_identification rows. */
public open class IosUserIdentificationUploadService(storageResolver: StorageResolver) :
    IosSourceUploadService<IosUserIdentificationPrompt>(storageResolver, IosSourceTables.USER_IDENTIFICATION) {
    override fun recordFields(record: IosUserIdentificationPrompt): List<Pair<String, Any?>> = listOf(
        "promptedAt" to record.promptedAt, "answeredAt" to record.answeredAt, "answer" to record.answer?.wireValue,
        "trigger" to record.trigger.name, "thresholdMinutes" to record.thresholdMinutes,
    )

    override fun observedAt(record: IosUserIdentificationPrompt): OffsetDateTime =
        record.answeredAt?.takeIf { it.isBefore(record.promptedAt) } ?: record.promptedAt
}

/** The upload service of every iOS source with its own table: one per source, nothing shared between them. */
public class IosSourceUploadServices(
    public val screenState: IosScreenStateUploadService,
    public val motionActivity: IosMotionActivityUploadService,
    public val pedometer: IosPedometerUploadService,
    public val battery: IosBatteryUploadService,
    public val networkPath: IosNetworkPathUploadService,
    public val soundClassification: IosSoundClassificationUploadService,
    public val userIdentification: IosUserIdentificationUploadService,
) {
    public constructor(storageResolver: StorageResolver) : this(
        IosScreenStateUploadService(storageResolver),
        IosMotionActivityUploadService(storageResolver),
        IosPedometerUploadService(storageResolver),
        IosBatteryUploadService(storageResolver),
        IosNetworkPathUploadService(storageResolver),
        IosSoundClassificationUploadService(storageResolver),
        IosUserIdentificationUploadService(storageResolver),
    )

    /** Every service, by the source whose table it writes. */
    public val bySource: Map<IosCollectionSource, IosSourceUploadService<*>> = listOf(
        screenState, motionActivity, pedometer, battery, networkPath, soundClassification, userIdentification,
    ).associateBy { it.table.source }

    init {
        check(bySource.keys == IosSourceTables.BY_SOURCE.keys) { "An iOS source table has no upload service" }
    }
}
