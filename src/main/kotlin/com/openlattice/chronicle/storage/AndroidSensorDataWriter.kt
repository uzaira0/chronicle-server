package com.openlattice.chronicle.storage

import com.fasterxml.jackson.core.type.TypeReference
import com.fasterxml.jackson.databind.ObjectMapper
import com.geekbeast.mappers.mappers.ObjectMappers
import com.openlattice.chronicle.android.AndroidSensorSample
import com.openlattice.chronicle.android.RejectedUploadRow
import com.openlattice.chronicle.android.UploadRowRejectionReason
import com.openlattice.chronicle.storage.ChroniclePostgresTables.Companion.ANDROID_SENSOR_DATA
import com.openlattice.chronicle.storage.PostgresColumns.Companion.RANDOM_DEVICE_ID
import com.openlattice.chronicle.storage.PostgresColumns.Companion.PARTICIPANT_ID
import com.openlattice.chronicle.storage.PostgresColumns.Companion.SAMPLE_ID
import com.openlattice.chronicle.storage.PostgresColumns.Companion.SAMPLE_TIMESTAMP
import com.openlattice.chronicle.storage.PostgresColumns.Companion.SENSOR_ACCURACY
import com.openlattice.chronicle.storage.PostgresColumns.Companion.SENSOR_TIMEZONE
import com.openlattice.chronicle.storage.PostgresColumns.Companion.SENSOR_TYPE
import com.openlattice.chronicle.storage.PostgresColumns.Companion.SENSOR_VALUES
import com.openlattice.chronicle.storage.PostgresColumns.Companion.SENSOR_W
import com.openlattice.chronicle.storage.PostgresColumns.Companion.SENSOR_X
import com.openlattice.chronicle.storage.PostgresColumns.Companion.SENSOR_Y
import com.openlattice.chronicle.storage.PostgresColumns.Companion.SENSOR_Z
import com.openlattice.chronicle.storage.PostgresColumns.Companion.STUDY_ID
import com.openlattice.chronicle.storage.PostgresColumns.Companion.UPLOADED_AT
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.SQLException
import java.sql.Statement
import java.sql.Types
import java.time.OffsetDateTime
import java.time.temporal.ChronoUnit
import java.util.UUID

/**
 * Shared idempotent writer used by direct ingestion and the legacy upload-buffer drain. The receipt is
 * the database's: now() for a direct upload, or the buffer row's own receipt when the drain moves it.
 */
internal object AndroidSensorDataWriter {
    private val mapper: ObjectMapper = ObjectMappers.newJsonMapper()

    internal val insertSql: String = """
        INSERT INTO ${ANDROID_SENSOR_DATA.name} (
            ${STUDY_ID.name},
            ${PARTICIPANT_ID.name},
            ${SAMPLE_ID.name},
            ${SENSOR_TYPE.name},
            ${SAMPLE_TIMESTAMP.name},
            ${SENSOR_TIMEZONE.name},
            ${RANDOM_DEVICE_ID.name},
            ${SENSOR_X.name},
            ${SENSOR_Y.name},
            ${SENSOR_Z.name},
            ${SENSOR_W.name},
            ${SENSOR_VALUES.name},
            ${SENSOR_ACCURACY.name},
            ${UPLOADED_AT.name}
        ) VALUES (?,?,?,?,?,?,?,?,?,?,?,?::jsonb,?,COALESCE(?::timestamptz, now()))
        ON CONFLICT (${SAMPLE_ID.name}) DO NOTHING
    """.trimIndent()

    /** Every stored row with one of the sample IDs, whatever its study, participant or device, as far as RLS shows it. */
    private val storedSamplesSql = """
        SELECT sample_id, study_id, participant_id, random_device_id, sensor_type, sample_timestamp, timezone,
               x, y, z, w, values, accuracy
        FROM ${ANDROID_SENSOR_DATA.name}
        WHERE sample_id = ANY(?)
    """.trimIndent()
    private val sensorValuesType = object : TypeReference<List<Float>>() {}

    /**
     * The [samples] an exact receipt cannot confirm after [insertEach] wrote them (each with whether the insert wrote
     * it, or null when the driver did not say): stored under another study, participant or device, not read back, or
     * stored here with different content. Empty when every sample is stored exactly as sent.
     */
    internal fun unconfirmedSamples(
        connection: Connection,
        studyId: UUID,
        participantId: String,
        randomDeviceId: UUID,
        samples: List<AndroidSensorSample>,
        inserted: Map<UUID, Boolean?>,
    ): List<RejectedUploadRow> {
        if (samples.isEmpty()) return emptyList()
        val ids = connection.createArrayOf("uuid", samples.map(AndroidSensorSample::id).toTypedArray())
        val stored = try {
            connection.prepareStatement(storedSamplesSql).use { statement ->
                statement.setArray(1, ids)
                statement.executeQuery().use { rows ->
                    buildMap { while (rows.next()) put(rows.getObject("sample_id", UUID::class.java), StoredSample.read(rows)) }
                }
            }
        } finally {
            ids.free()
        }
        return samples.mapNotNull { sample ->
            val row = stored[sample.id]
            val rejection = when {
                // Not visible: kept out by the erasure cutoff (never inserted), held by a row of a study this device
                // cannot read (the insert skipped it), or lost after the insert wrote it.
                row == null -> when {
                    sample.id !in inserted -> UploadRowRejectionReason.BEFORE_ERASURE_CUTOFF to null
                    inserted[sample.id] == false -> UploadRowRejectionReason.ID_STORED_ELSEWHERE to null
                    else -> UploadRowRejectionReason.MISSING_AFTER_INSERT to null
                }
                row.studyId != studyId || row.participantId != participantId || row.randomDeviceId != randomDeviceId ->
                    UploadRowRejectionReason.ID_STORED_ELSEWHERE to null
                else -> row.firstDifference(sample)?.let { UploadRowRejectionReason.CONTENT_DIFFERS to it }
            }
            rejection?.let { (reason, field) -> RejectedUploadRow(sample.id.toString(), reason, field) }
        }
    }

    /** One stored row of [ANDROID_SENSOR_DATA], read for comparison with an uploaded sample. */
    private class StoredSample(
        val studyId: UUID?,
        val participantId: String?,
        val randomDeviceId: UUID?,
        val sensor: String?,
        val timestamp: OffsetDateTime?,
        val timezone: String?,
        val axes: List<Float?>,
        val accuracy: Int?,
        val values: List<Float>,
    ) {
        /**
         * The first field, by its JSON name in the upload, whose stored value is not the sent one; null when none.
         * Floats compare by value: PostgreSQL JSONB keeps -0.0 as 0, and -0.0 == 0.0 is the same reading.
         */
        fun firstDifference(sample: AndroidSensorSample): String? {
            // PostgreSQL stores microseconds; JDBC rounds the bound timestamp half up to them.
            val instant = sample.timestamp.toInstant().plusNanos(500).truncatedTo(ChronoUnit.MICROS)
            val sentAxes = listOf(sample.x, sample.y, sample.z, sample.w)
            return when {
                sensor != sample.sensor.name -> "sensor"
                timestamp?.toInstant() != instant -> "timestamp"
                timezone != sample.timezone -> "timezone"
                else -> AXES.indices.firstOrNull { !sameReading(axes[it], sentAxes[it]) }?.let { AXES[it] }
                    ?: when {
                        accuracy != sample.accuracy -> "accuracy"
                        values.size != sample.values.size || values.indices.any { !sameReading(values[it], sample.values[it]) } -> "values"
                        else -> null
                    }
            }
        }

        companion object {
            private val AXES = listOf("x", "y", "z", "w")

            fun read(row: ResultSet) = StoredSample(
                studyId = row.getObject("study_id", UUID::class.java),
                participantId = row.getString("participant_id"),
                randomDeviceId = row.getObject("random_device_id", UUID::class.java),
                sensor = row.getString("sensor_type"),
                timestamp = row.getObject("sample_timestamp", OffsetDateTime::class.java),
                timezone = row.getString("timezone"),
                axes = AXES.map { row.getObject(it, Float::class.javaObjectType) },
                accuracy = row.getObject("accuracy", Int::class.javaObjectType),
                values = row.getString("values")?.let { mapper.readValue(it, sensorValuesType) }.orEmpty(),
            )
        }
    }

    /**
     * Numeric equality of two readings: -0.0 equals 0.0, NaN equals NaN, and null equals only null. On operands
     * statically typed Float (here by smart cast) `==` is IEEE 754 equality, unlike Float.equals and List equality,
     * which tell -0.0 from 0.0.
     */
    internal fun sameReading(stored: Float?, sent: Float?): Boolean = when {
        stored == null || sent == null -> stored == sent
        stored.isNaN() || sent.isNaN() -> stored.isNaN() && sent.isNaN()
        else -> stored == sent
    }

    internal fun write(
        connection: Connection,
        studyId: UUID,
        participantId: String,
        randomDeviceId: UUID,
        samples: List<AndroidSensorSample>,
    ): Int = insertEach(connection, studyId, participantId, randomDeviceId, samples).values.sumOf { if (it == false) 0L else 1L }.toInt()

    /**
     * Inserts the [samples] the participant's purge cutoff permits; for each, whether the insert wrote it (false: a row
     * already held its ID), or null when the driver reported success without a count.
     */
    internal fun insertEach(
        connection: Connection,
        studyId: UUID,
        participantId: String,
        randomDeviceId: UUID,
        samples: List<AndroidSensorSample>,
    ): Map<UUID, Boolean?> = connection.prepareStatement(insertSql).use { ps ->
        val cutoff = ParticipantPurgeCutoff.load(connection, studyId, participantId)
        val permitted = samples.filter { ParticipantPurgeCutoff.permits(cutoff, it.timestamp) }
        permitted.map(AndroidSensorSample::id).zip(executeBatch(ps, studyId, participantId, randomDeviceId, permitted, null).toList()) {
            id, result -> id to insertResult(result)
        }.toMap()
    }

    internal fun write(
        ps: PreparedStatement,
        studyId: UUID?,
        participantId: String,
        randomDeviceId: UUID?,
        samples: List<AndroidSensorSample>,
        bufferReceipt: OffsetDateTime? = null,
    ): Int {
        val cutoff = studyId?.let { ParticipantPurgeCutoff.load(ps.connection, it, participantId) }
        val permitted = samples.filter { ParticipantPurgeCutoff.permits(cutoff, it.timestamp) }
        return executeBatch(ps, studyId, participantId, randomDeviceId, permitted, bufferReceipt)
            .sumOf { if (insertResult(it) == false) 0L else 1L }.toInt()
    }

    private fun executeBatch(
        ps: PreparedStatement,
        studyId: UUID?,
        participantId: String,
        randomDeviceId: UUID?,
        samples: List<AndroidSensorSample>,
        bufferReceipt: OffsetDateTime?,
    ): IntArray {
        samples.forEach { sample ->
            bind(ps, studyId, participantId, randomDeviceId, sample)
            ps.setObject(14, bufferReceipt)
            ps.addBatch()
        }
        val results = ps.executeBatch()
        ps.clearBatch()
        return results
    }

    /** One batch result: true written, false skipped by ON CONFLICT, null written without a reported count. */
    private fun insertResult(result: Int): Boolean? = when {
        result > 0 -> true
        result == 0 -> false
        result == Statement.SUCCESS_NO_INFO -> null
        result == Statement.EXECUTE_FAILED -> throw SQLException("Android sensor batch insert failed")
        else -> throw SQLException("Unexpected Android sensor batch result: $result")
    }

    private fun bind(
        ps: PreparedStatement,
        studyId: UUID?,
        participantId: String,
        randomDeviceId: UUID?,
        sample: AndroidSensorSample,
    ) {
        ps.setObject(1, studyId)
        ps.setString(2, participantId)
        ps.setObject(3, sample.id)
        ps.setString(4, sample.sensor.name)
        ps.setObject(5, sample.timestamp)
        ps.setString(6, sample.timezone)
        ps.setObject(7, randomDeviceId)
        bindNullableFloat(ps, 8, sample.x)
        bindNullableFloat(ps, 9, sample.y)
        bindNullableFloat(ps, 10, sample.z)
        bindNullableFloat(ps, 11, sample.w)
        ps.setString(12, mapper.writeValueAsString(sample.values))
        val accuracy = sample.accuracy
        if (accuracy != null) ps.setInt(13, accuracy) else ps.setNull(13, Types.INTEGER)
    }

    private fun bindNullableFloat(ps: PreparedStatement, index: Int, value: Float?) {
        if (value != null) ps.setFloat(index, value) else ps.setNull(index, Types.REAL)
    }
}
