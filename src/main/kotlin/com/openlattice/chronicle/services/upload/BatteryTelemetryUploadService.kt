package com.openlattice.chronicle.services.upload

import com.geekbeast.util.StopWatch
import com.openlattice.chronicle.android.RejectedUploadRow
import com.openlattice.chronicle.android.UploadRowRejectionReason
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

        /** The participant's stored rows with the sample IDs, from any device: the insert conflicts on these three. */
        private val STORED_ANDROID_SAMPLES_SQL = """
            SELECT sample_id, random_device_id, device_type, sample_timestamp, timezone, level_percent, charging_state,
                   plug_type, health, temperature_deci_c, voltage_millivolts, producer_version
            FROM ${ChroniclePostgresTables.BATTERY_TELEMETRY.name}
            WHERE study_id = ? AND participant_id = ? AND sample_id = ANY(?)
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
        return ParticipantPurgeCutoff.withPermittedBatch(
            storageResolver.getPlatformStorage(), studyId, participantId, data, BatterySample::timestamp,
        ) { connection, retained ->
            ParticipantPurgeCutoff.requireResolvedCutoff(data, retained, "android_battery", BatterySample::id)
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
        val unconfirmed = unconfirmedSamples(connection, studyId, participantId, deviceId, admitted)
        if (requireExactReceipt && unconfirmed.isNotEmpty()) {
            throw UploadRowRejectedException(
                "${unconfirmed.size} of ${admitted.size} battery samples do not match the stored rows", rejectedRows = unconfirmed,
            )
        }
        val committedCount = admitted.size - unconfirmed.size
        if (committedCount > 0) ParticipantStatsMapstore(storageResolver.getPlatformStorage())
            .recordAndroidUploadUsing(connection, studyId, participantId)
        return committedCount
    }

    /**
     * The [admitted] samples the stored rows do not confirm: held by another device of the participant, not read back,
     * or stored with different content.
     */
    private fun unconfirmedSamples(
        connection: Connection,
        studyId: UUID,
        participantId: String,
        deviceId: UUID,
        admitted: List<BatterySample>,
    ): List<RejectedUploadRow> {
        val ids = connection.createArrayOf("text", admitted.map(BatterySample::id).toTypedArray())
        val stored = try {
            connection.prepareStatement(STORED_ANDROID_SAMPLES_SQL).use { statement ->
                statement.setObject(1, studyId)
                statement.setString(2, participantId)
                statement.setArray(3, ids)
                statement.executeQuery().use { rows ->
                    buildMap { while (rows.next()) put(rows.getString("sample_id"), StoredBatterySample.read(rows)) }
                }
            }
        } finally {
            ids.free()
        }
        return admitted.mapNotNull { sample ->
            val row = stored[sample.id]
            when {
                row == null -> RejectedUploadRow(sample.id, UploadRowRejectionReason.MISSING_AFTER_INSERT)
                row.deviceId != deviceId || row.deviceType != SourceDeviceType.Android.name ->
                    RejectedUploadRow(sample.id, UploadRowRejectionReason.ID_STORED_ELSEWHERE)
                else -> row.firstDifference(sample)?.let { RejectedUploadRow(sample.id, UploadRowRejectionReason.CONTENT_DIFFERS, it) }
            }
        }
    }

    /** One stored Android battery row, its compared values in the order of [FIELDS]. */
    private class StoredBatterySample(val deviceId: UUID?, val deviceType: String?, private val values: List<Any?>) {
        /** The first field, by its JSON name in the upload, whose stored value is not the sent one; null when none. */
        fun firstDifference(sample: BatterySample): String? {
            val sent = listOf(
                // PostgreSQL JDBC rounds bound timestamps to the persisted microsecond precision.
                sample.timestamp.toInstant().plusNanos(500).truncatedTo(ChronoUnit.MICROS), sample.timezone,
                sample.levelPercent, sample.chargingState.name, sample.plugType.name, sample.health.name,
                sample.temperatureDeciC, sample.voltageMillivolts, sample.producerVersion,
            )
            return FIELDS.indices.firstOrNull { values[it] != sent[it] }?.let(FIELDS::get)
        }

        companion object {
            private val FIELDS = listOf("timestamp", "timezone", "levelPercent", "chargingState", "plugType", "health",
                "temperatureDeciC", "voltageMillivolts", "producerVersion")

            fun read(row: ResultSet) = StoredBatterySample(
                row.getObject("random_device_id", UUID::class.java),
                row.getString("device_type"),
                listOf(
                    row.getObject("sample_timestamp", OffsetDateTime::class.java)?.toInstant(), row.getString("timezone"),
                    row.getObject("level_percent", Int::class.javaObjectType), row.getString("charging_state"),
                    row.getString("plug_type"), row.getString("health"),
                    row.getObject("temperature_deci_c", Int::class.javaObjectType),
                    row.getObject("voltage_millivolts", Int::class.javaObjectType), row.getString("producer_version"),
                ),
            )
        }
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
