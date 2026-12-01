package com.openlattice.chronicle.services.upload

import com.geekbeast.util.StopWatch
import com.openlattice.chronicle.collection.BatterySample
import com.openlattice.chronicle.collection.IosBatterySample
import com.openlattice.chronicle.mapstores.stats.ParticipantStatsMapstore
import com.openlattice.chronicle.postgres.bindCollectionEvent
import com.openlattice.chronicle.sources.SourceDeviceType
import com.openlattice.chronicle.storage.ChroniclePostgresTables
import com.openlattice.chronicle.storage.StorageResolver
import com.openlattice.chronicle.storage.ParticipantPurgeCutoff
import org.slf4j.LoggerFactory
import org.slf4j.event.Level
import java.sql.Connection
import java.sql.ResultSet
import java.time.OffsetDateTime
import java.time.temporal.ChronoUnit
import java.util.UUID

/**
 * Persists [BatterySample] telemetry uploaded by the Android `battery_telemetry`
 * collection module into the per-row [ChroniclePostgresTables.BATTERY_TELEMETRY] table,
 * scoped to a study + participant.
 *
 * Each sample becomes one row. [BatterySample.id] is the per-sample de-duplication key,
 * so the insert is `ON CONFLICT (study_id, participant_id, sample_id) DO NOTHING`,
 * making re-uploads idempotent (mirrors how the Android client may retry batches).
 */
public open class BatteryTelemetryUploadService(
    private val storageResolver: StorageResolver,
) {

    internal companion object {
        private val logger = LoggerFactory.getLogger(BatteryTelemetryUploadService::class.java)

        // Matches the BATTERY_TELEMETRY PostgresTableDefinition column order.
        private val INSERT_BATTERY_TELEMETRY_SQL = """
            INSERT INTO ${ChroniclePostgresTables.BATTERY_TELEMETRY.name} (
                study_id, participant_id, sample_id, sample_timestamp, timezone,
                level_percent, charging_state, plug_type, health,
                temperature_deci_c, voltage_millivolts, uploaded_at,
                random_device_id, device_type, producer_version
            )
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, now(), ?, ?, ?)
            ON CONFLICT (study_id, participant_id, sample_id) DO NOTHING
        """.trimIndent()

        private val COMMITTED_ANDROID_SAMPLES_SQL = """
            SELECT sample_id, sample_timestamp, timezone, level_percent, charging_state, plug_type,
                   health, temperature_deci_c, voltage_millivolts, producer_version
            FROM ${ChroniclePostgresTables.BATTERY_TELEMETRY.name}
            WHERE study_id = ? AND participant_id = ? AND random_device_id = ? AND device_type = ?
              AND sample_id = ANY(?)
        """.trimIndent()

        // iOS samples carry no plug type, health, temperature, or voltage (stored as
        // NULL — see IosBatterySample), and add the iOS-only low_power_mode flag.
        private val INSERT_IOS_BATTERY_TELEMETRY_SQL = """
            INSERT INTO ${ChroniclePostgresTables.BATTERY_TELEMETRY.name} (
                study_id, participant_id, sample_id, sample_timestamp, timezone,
                level_percent, charging_state, low_power_mode, uploaded_at,
                random_device_id, device_type, producer_version
            )
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, now(), ?, ?, ?)
            ON CONFLICT (study_id, participant_id, sample_id) DO NOTHING
        """.trimIndent()
    }

    /**
     * Writes [data] to the battery_telemetry table.
     *
     * @return the number of acknowledged sample identities, including exact retries.
     */
    public fun upload(studyId: UUID, participantId: String, randomDeviceId: UUID, data: List<BatterySample>): Int {
        if (data.isEmpty()) return 0
        requireUploadBatchSize(data.size)
        return ParticipantPurgeCutoff.withPermittedBatch(
            storageResolver.getPlatformStorage(), studyId, participantId, data, BatterySample::timestamp,
        ) { connection, retained ->
            persistAndroidBatch(connection, studyId, participantId, randomDeviceId, retained, requireExactReceipt = false)
        }
    }

    internal fun uploadWithExactReceipt(studyId: UUID, participantId: String, randomDeviceId: UUID, data: List<BatterySample>): Int {
        if (data.isEmpty()) return 0
        requireUploadBatchSize(data.size)
        return ParticipantPurgeCutoff.withFullyPermittedBatch(
            storageResolver.getPlatformStorage(), studyId, participantId, data, BatterySample::timestamp, "android_battery",
        ) { connection, retained ->
            persistAndroidBatch(connection, studyId, participantId, randomDeviceId, retained, requireExactReceipt = true)
        }
    }

    private fun persistAndroidBatch(
        connection: Connection,
        studyId: UUID,
        participantId: String,
        deviceId: UUID,
        admitted: List<BatterySample>,
        requireExactReceipt: Boolean,
    ): Int {
        if (admitted.isEmpty()) return 0
        connection.prepareStatement(INSERT_BATTERY_TELEMETRY_SQL).use { ps ->
            admitted.forEach { sample ->
                ps.bindCollectionEvent(studyId, participantId, sample.id, sample.timestamp, sample.timezone)
                ps.setInt(6, sample.levelPercent)
                ps.setString(7, sample.chargingState.name)
                ps.setString(8, sample.plugType.name)
                ps.setString(9, sample.health.name)
                ps.setInt(10, sample.temperatureDeciC)
                ps.setInt(11, sample.voltageMillivolts)
                ps.setObject(12, deviceId)
                ps.setString(13, SourceDeviceType.Android.name)
                ps.setString(14, sample.producerVersion)
                ps.addBatch()
            }
            ps.executeBatch()
        }
        val committedCount = countCommittedSamples(connection, studyId, participantId, deviceId, admitted)
        requireUploadRow(!requireExactReceipt || committedCount == admitted.size) { "A battery sample conflicts with an existing sample ID" }
        if (committedCount > 0) ParticipantStatsMapstore(storageResolver.getPlatformStorage())
            .recordAndroidUploadUsing(connection, studyId, participantId)
        return committedCount
    }

    private fun countCommittedSamples(
        connection: Connection,
        studyId: UUID,
        participantId: String,
        deviceId: UUID,
        admitted: List<BatterySample>,
    ): Int {
        val byId = admitted.associateBy(BatterySample::id)
        val ids = connection.createArrayOf("text", byId.keys.toTypedArray())
        try {
            return connection.prepareStatement(COMMITTED_ANDROID_SAMPLES_SQL).use { statement ->
                statement.setObject(1, studyId)
                statement.setString(2, participantId)
                statement.setObject(3, deviceId)
                statement.setString(4, SourceDeviceType.Android.name)
                statement.setArray(5, ids)
                statement.executeQuery().use { rows -> countMatchingSamples(rows, byId) }
            }
        } finally {
            ids.free()
        }
    }

    private fun countMatchingSamples(rows: ResultSet, admitted: Map<String, BatterySample>): Int {
        var matches = 0
        while (rows.next()) {
            if (sameAndroidSample(admitted.getValue(rows.getString("sample_id")), rows)) matches++
        }
        return matches
    }

    private fun sameAndroidSample(sample: BatterySample, row: ResultSet): Boolean {
        // PostgreSQL JDBC rounds bound timestamps to the persisted microsecond precision.
        val instant = sample.timestamp.toInstant().plusNanos(500).truncatedTo(ChronoUnit.MICROS)
        val captureMatches = row.getObject("sample_timestamp", OffsetDateTime::class.java).toInstant() == instant &&
            row.getString("timezone") == sample.timezone
        val chargeMatches = row.getInt("level_percent") == sample.levelPercent &&
            row.getString("charging_state") == sample.chargingState.name && row.getString("plug_type") == sample.plugType.name
        val readingsMatch = row.getString("health") == sample.health.name &&
            row.getObject("temperature_deci_c", Int::class.javaObjectType) == sample.temperatureDeciC &&
            row.getObject("voltage_millivolts", Int::class.javaObjectType) == sample.voltageMillivolts
        return captureMatches && chargeMatches && readingsMatch && row.getString("producer_version") == sample.producerVersion
    }

    /**
     * Writes the entire admitted iOS batch to the same table. The count includes retries of previously submitted sample IDs.
     */
    // reason: nesting is the StopWatch.use/connection.use/prepareStatement.use/forEach batched-insert idiom
    @Suppress("NestedBlockDepth")
    public fun uploadIos(
        studyId: UUID,
        participantId: String,
        randomDeviceId: UUID,
        data: List<IosBatterySample>,
    ): Int {
        if (data.isEmpty()) {
            return 0
        }
        requireUploadBatchSize(data.size)

        StopWatch(
            log = "Writing ${data.size} iOS battery telemetry samples ",
            level = Level.INFO,
            logger = logger,
        ).use {
            ParticipantPurgeCutoff.withFullyPermittedBatch(
                storageResolver.getPlatformStorage(), studyId, participantId, data, { it.timestamp }, "ios_battery",
            ) { connection, retained ->
                connection.prepareStatement(INSERT_IOS_BATTERY_TELEMETRY_SQL).use { ps ->
                    retained.forEach { sample ->
                        ps.bindCollectionEvent(studyId, participantId, sample.id, sample.timestamp, sample.timezone)
                        ps.setInt(6, sample.levelPercent)
                        ps.setString(7, sample.chargingState.name)
                        ps.setObject(8, sample.lowPowerMode)
                        ps.setObject(9, randomDeviceId)
                        ps.setString(10, SourceDeviceType.Ios.name)
                        ps.setString(11, sample.producerVersion)
                        ps.addBatch()
                    }
                    ps.executeBatch()
                }
            }
        }

        return data.size
    }
}
