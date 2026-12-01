package com.openlattice.chronicle.storage

import com.fasterxml.jackson.core.type.TypeReference
import com.fasterxml.jackson.databind.ObjectMapper
import com.geekbeast.mappers.mappers.ObjectMappers
import com.openlattice.chronicle.android.AndroidSensorSample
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

    private val storedSamplesSql = """
        SELECT sample_id, sensor_type, sample_timestamp, timezone, x, y, z, w, values, accuracy
        FROM ${ANDROID_SENSOR_DATA.name}
        WHERE study_id = ? AND participant_id = ? AND random_device_id = ? AND sample_id = ANY(?)
    """.trimIndent()
    private val sensorValuesType = object : TypeReference<List<Float>>() {}

    internal fun matchesStoredSamples(
        connection: Connection,
        studyId: UUID,
        participantId: String,
        randomDeviceId: UUID,
        samples: List<AndroidSensorSample>,
    ): Boolean {
        if (samples.isEmpty()) return true
        val byId = samples.associateBy(AndroidSensorSample::id)
        val ids = connection.createArrayOf("uuid", byId.keys.toTypedArray())
        try {
            return connection.prepareStatement(storedSamplesSql).use { statement ->
                statement.setObject(1, studyId)
                statement.setString(2, participantId)
                statement.setObject(3, randomDeviceId)
                statement.setArray(4, ids)
                statement.executeQuery().use { rows -> countMatchingSamples(rows, byId) == samples.size }
            }
        } finally {
            ids.free()
        }
    }

    private fun countMatchingSamples(rows: ResultSet, samples: Map<UUID, AndroidSensorSample>): Int {
        var matches = 0
        while (rows.next()) {
            if (sameSample(rows, samples.getValue(rows.getObject("sample_id", UUID::class.java)))) matches++
        }
        return matches
    }

    private fun sameSample(row: ResultSet, sample: AndroidSensorSample): Boolean {
        val instant = sample.timestamp.toInstant().plusNanos(500).truncatedTo(ChronoUnit.MICROS)
        val sameCapture = row.getObject("sample_timestamp", OffsetDateTime::class.java).toInstant() == instant &&
            row.getString("timezone") == sample.timezone && row.getString("sensor_type") == sample.sensor.name
        val sameAxes = row.getObject("x", Float::class.javaObjectType) == sample.x &&
            row.getObject("y", Float::class.javaObjectType) == sample.y &&
            row.getObject("z", Float::class.javaObjectType) == sample.z &&
            row.getObject("w", Float::class.javaObjectType) == sample.w
        val sameReadings = row.getObject("accuracy", Int::class.javaObjectType) == sample.accuracy &&
            mapper.readValue(row.getString("values"), sensorValuesType) == sample.values
        return sameCapture && sameAxes && sameReadings
    }

    internal fun write(
        connection: Connection,
        studyId: UUID,
        participantId: String,
        randomDeviceId: UUID,
        samples: List<AndroidSensorSample>,
    ): Int = connection.prepareStatement(insertSql).use { ps ->
        write(ps, studyId, participantId, randomDeviceId, samples)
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
        samples.filter { ParticipantPurgeCutoff.permits(cutoff, it.timestamp) }.forEach { sample ->
            bind(ps, studyId, participantId, randomDeviceId, sample)
            ps.setObject(14, bufferReceipt)
            ps.addBatch()
        }
        val results = ps.executeBatch()
        ps.clearBatch()
        return results.sumOf { result ->
            when {
                result >= 0 -> result
                result == Statement.SUCCESS_NO_INFO -> 1
                result == Statement.EXECUTE_FAILED -> throw SQLException("Android sensor batch insert failed")
                else -> throw SQLException("Unexpected Android sensor batch result: $result")
            }
        }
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
