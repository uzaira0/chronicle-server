package com.openlattice.chronicle.services.download

import com.fasterxml.jackson.databind.node.NullNode
import com.geekbeast.mappers.mappers.ObjectMappers
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.storage.SensorBurstCodec
import com.openlattice.chronicle.storage.StreamingReadTransaction
import com.openlattice.chronicle.storage.StoredSensorBurst
import com.openlattice.chronicle.storage.readSensorBurst
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.OutputStream
import java.nio.BufferUnderflowException
import java.nio.ByteBuffer
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.SQLException
import java.time.DateTimeException
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.PriorityQueue
import java.util.UUID

private val sensorJsonMapper = ObjectMappers.getJsonMapper()

/** Validate the complete retained capture before applying the download window. */
private fun StoredSensorBurst.historicalIds(mapping: String?): List<String>? {
    if (captureSeq >= 0) {
        require(mapping == null) { "Unexpected historical sensor mapping" }
        return null
    }
    val entries = requireNotNull(mapping) { "Missing historical sensor mapping" }.split(',')
    require(entries.size == samples.offsetsUs.size) { "Incorrect historical sensor mapping count" }
    val samplesSeen = hashSetOf<UUID>()
    val rowsSeen = hashSetOf<Long>()
    return entries.mapIndexed { i, entry ->
        val fields = entry.split(':')
        require(fields.size == 3)
        val id = UUID.fromString(fields[1])
        val sourceRow = fields[2].toLong()
        require(entry == "${position(i)}:$id:$sourceRow" && sourceRow > 0) { "Invalid historical sensor mapping" }
        require(samplesSeen.add(id) && rowsSeen.add(sourceRow)) { "Duplicate historical sensor mapping" }
        fields[1]
    }
}

internal class SensorExportBurst(val study: UUID, row: ResultSet) {
    val burst = readSensorBurst(row)
    val participant: String = row.getString("participant_id")
    val device: UUID = row.getObject("random_device_id", UUID::class.java)
    val sensor = requireNotNull(AndroidCollectionSource.fromId(row.getString("source_name")).sensorType).name
    private val receipt = row.getObject("received_at", OffsetDateTime::class.java)
    val historicalIds = burst.historicalIds(row.getString("historical_ids"))
    val zone = runCatching { ZoneId.of(burst.timezone) }.getOrNull()
    val uploadedAt = zone?.let { receipt.atZoneSameInstant(it).toOffsetDateTime() } ?: receipt
}

internal class SensorExportReading(
    private val capture: SensorExportBurst,
    private val index: Int,
) {
    private val burst = capture.burst
    private val timestamp = burst.timestamp(index)
    val instant: Instant = timestamp.toInstant()
    // UUIDv3 over the public UUID, int32 source, int64 capture sequence and int32 position, big endian.
    val sampleId: String = capture.historicalIds?.get(index) ?: UUID.nameUUIDFromBytes(
        ByteBuffer.allocate(32).putLong(capture.device.mostSignificantBits).putLong(capture.device.leastSignificantBits)
            .putInt(burst.sourceId).putLong(burst.captureSeq).putInt(burst.position(index)).array()
    ).toString()

    // Binary writers must read the original words, including signaling NaNs, before any float conversion.
    val axisCount: Int get() = burst.samples.axes.size
    fun axisBits(axis: Int): Int = burst.samples.axes[axis][index]

    private val localTime get() = instant.atZone(capture.zone ?: ZoneOffset.UTC).toOffsetDateTime()

    /** JNI receives the unconverted words, including axes beyond x/y/z/w. */
    fun writeTo(out: DataOutputStream) {
        fun text(value: String) {
            val bytes = value.toByteArray()
            out.writeInt(bytes.size)
            out.write(bytes)
        }
        text(capture.study.toString())
        text(capture.participant)
        text(sampleId)
        text(capture.sensor)
        text(localTime.toString())
        text(burst.timezone)
        text(capture.device.toString())
        text(capture.uploadedAt.toString())
        out.writeInt(burst.samples.accuracy[index])
        out.writeInt(axisCount)
        repeat(axisCount) { out.writeInt(axisBits(it)) }
    }

    fun row(typed: Boolean): Map<String, Any> {
        val missing = if (typed) NullNode.instance else ""
        fun value(axis: Int) = Float.fromBits(axisBits(axis))
        // Keep numeric axes numeric until serialization so CSV formula escaping only affects text.
        fun axis(axis: Int): Any = if (axis >= axisCount) missing else value(axis)
        // Mirror the legacy JSONB text before Jackson chooses integer or floating-point nodes.
        val jsonb = (0 until axisCount).joinToString(prefix = "[", postfix = "]") { i ->
            val number = value(i)
            when {
                !number.isFinite() -> "\"$number\""
                axisBits(i) == Int.MIN_VALUE -> "-0.0"
                else -> number.toString().toBigDecimal().toPlainString()
            }
        }
        val values = if (typed) sensorJsonMapper.readTree(jsonb) else jsonb
        return linkedMapOf(
            "study_id" to capture.study.toString(), "participant_id" to capture.participant,
            "sample_id" to sampleId, "sensor_type" to capture.sensor,
            "sample_timestamp" to localTime,
            "timezone" to burst.timezone,
            "random_device_id" to capture.device.toString(),
            "x" to axis(0), "y" to axis(1), "z" to axis(2), "w" to axis(3), "values" to values,
            "accuracy" to (burst.samples.accuracy[index].takeUnless { it == -128 } ?: missing),
            "uploaded_at" to capture.uploadedAt,
        )
    }
}

/** Supply sql and bind to a study-scoped StreamingReadTransaction. Consume readings inside its cursor. */
internal class SensorBurstExport(
    private val study: UUID,
    private val participants: Set<String>,
    private val from: OffsetDateTime,
    private val to: OffsetDateTime,
    private val sensorTypes: Set<String>?,
) {
    val sql = """
        SELECT b.*, s.device_id, s.source_id, s.participant_id, d.random_device_id,
               z.name AS timezone, src.name AS source_name, history.historical_ids
        FROM android_sensor_bursts b
        JOIN streams s USING (stream_id, study_key)
        JOIN devices d USING (study_id, participant_id, device_id)
        JOIN time_zones z USING (zone_id)
        JOIN sources src USING (source_id)
        LEFT JOIN LATERAL (
            SELECT string_agg(concat(h.original_position, ':', h.sample_id, ':', h.source_row_id),
                              ',' ORDER BY h.original_position) AS historical_ids
            FROM (
                SELECT original_position, sample_id, source_row_id
                FROM public.historical_sensor_samples h
                WHERE b.capture_seq < 0 AND h.stream_id = b.stream_id AND h.capture_seq = b.capture_seq
                  AND h.study_key = b.study_key AND h.burst_start = b.burst_start AND h.received_at = b.received_at
                UNION ALL
                SELECT original_position, sample_id, original_position + 1
                FROM public.client_sensor_ids c
                WHERE c.stream_id = b.stream_id AND c.capture_seq = b.capture_seq
                  AND c.capture_seq < -4611686018427387904
            ) h
        ) history ON true
        WHERE s.study_id = ? AND src.is_sensor
          AND b.burst_start >= ?::timestamptz - interval '30 seconds'
          AND b.burst_start < ? AND b.burst_end >= ?
          ${if (participants.isNotEmpty()) "AND s.participant_id = ANY(?)" else ""}
          ${if (!sensorTypes.isNullOrEmpty()) "AND src.name = ANY(?)" else ""}
        ORDER BY b.burst_start
    """.trimIndent()

    fun bind(query: PreparedStatement) {
        query.setObject(1, study)
        query.setObject(2, from)
        query.setObject(3, to)
        query.setObject(4, from)
        var index = 4
        if (participants.isNotEmpty()) query.setObject(++index, participants.toTypedArray())
        if (!sensorTypes.isNullOrEmpty()) {
            val sources = AndroidCollectionSource.entries.filter { it.sensorType?.name in sensorTypes }
            query.setObject(++index, sources.map { it.id }.toTypedArray())
        }
    }

    fun readings(rows: ResultSet): Sequence<SensorExportReading> = sequence {
        val pending = PriorityQueue(compareBy(SensorExportReading::instant, SensorExportReading::sampleId))
        while (rows.next()) {
            val capture = SensorExportBurst(study, rows)
            val burst = capture.burst
            // Keep equal times until all overlapping bursts have supplied their UUIDs (Postgres byte order).
            while (pending.isNotEmpty() && pending.peek().instant < burst.start.toInstant()) yield(pending.remove())
            for (i in burst.samples.offsetsUs.indices) {
                val time = burst.timestamp(i)
                if (!time.isBefore(from) && time.isBefore(to)) pending.add(SensorExportReading(capture, i))
            }
        }
        while (pending.isNotEmpty()) yield(pending.remove())
    }
}

/** Keep the watchdog, disclosure checks and close semantics on logical readings, including buffered bursts. */
internal class SensorReadingCursor(rows: ResultSet, export: SensorBurstExport) : ResultSet by rows {
    private val readings = export.readings(rows).iterator()
    private var reading: SensorExportReading? = null
    val current: SensorExportReading
        get() = checkNotNull(reading) { "Sensor cursor is not positioned on a reading" }

    override fun next(): Boolean = asStoredCaptureFailure {
        reading = null
        if (!readings.hasNext()) return@asStoredCaptureFailure false
        reading = readings.next()
        true
    }
}

/**
 * Report a stored capture that fails validation or decoding as an SQLException: PostgresIterator closes the holder on
 * SQLException even when decoding its first row. These are the failures the row reader, codec and mapping checks throw.
 */
private inline fun <T> asStoredCaptureFailure(read: () -> T): T = try {
    read()
} catch (failure: IllegalArgumentException) {
    throw invalidStoredCapture(failure)
} catch (failure: IllegalStateException) {
    throw invalidStoredCapture(failure)
} catch (failure: IndexOutOfBoundsException) {
    throw invalidStoredCapture(failure)
} catch (failure: BufferUnderflowException) {
    throw invalidStoredCapture(failure)
} catch (failure: NoSuchElementException) {
    throw invalidStoredCapture(failure)
} catch (failure: NullPointerException) {
    throw invalidStoredCapture(failure)
} catch (failure: DateTimeException) {
    throw invalidStoredCapture(failure)
} catch (failure: ArithmeticException) {
    throw invalidStoredCapture(failure)
}

private fun invalidStoredCapture(failure: RuntimeException) = SQLException("Invalid stored sensor capture", failure)

internal fun ResultSet.sensorReading(): SensorExportReading? {
    val cursor = if (this is StreamingReadTransaction.GenerationCheckedResultSet) rows else this
    return (cursor as? SensorReadingCursor)?.current
}

/** Bound each native row group, then flush it to the response before requesting more data. */
internal fun writeSensorParquet(rows: Iterator<SensorExportReading>, output: OutputStream) {
    val source = SensorBurstCodec.ParquetSource {
        if (!rows.hasNext()) return@ParquetSource null
        val bytes = ByteArrayOutputStream()
        val batch = DataOutputStream(bytes)
        for (index in 0 until 8192) {
            if (!rows.hasNext() || bytes.size() >= 4 * 1024 * 1024) break
            rows.next().writeTo(batch)
        }
        bytes.toByteArray()
    }
    check(SensorBurstCodec.writeParquet(source, output)) { "Unable to write sensor Parquet" }
}
