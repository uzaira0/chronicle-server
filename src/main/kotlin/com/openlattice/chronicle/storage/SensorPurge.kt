package com.openlattice.chronicle.storage

import com.fasterxml.jackson.databind.node.ObjectNode
import com.geekbeast.mappers.mappers.ObjectMappers
import java.sql.Connection
import java.sql.ResultSet
import java.time.OffsetDateTime
import java.time.temporal.ChronoUnit.MICROS
import java.util.UUID

/** The guarded reader locks mixed bursts. Only the durable erasure function applies this complete set. */
internal fun sensorPurgeTrims(connection: Connection, operationId: UUID, leaseToken: UUID): String {
    val trims = ObjectMappers.getJsonMapper().createArrayNode()
    connection.prepareStatement("SELECT * FROM public.chronicle_purge_bursts(?, ?)").use { query ->
        query.setObject(1, operationId)
        query.setObject(2, leaseToken)
        query.fetchSize = 8
        query.executeQuery().use { rows ->
            while (rows.next()) trimSensorBurst(rows, trims.addObject())
        }
    }
    return trims.toString()
}

private fun trimSensorBurst(row: ResultSet, target: ObjectNode) {
    val start = row.getObject("burst_start", OffsetDateTime::class.java)
    val cutoff = MICROS.between(start, row.getObject("cutoff_at", OffsetDateTime::class.java))
    val payload = row.getBytes("payload")
    val codec = row.getInt("codec")
    val samples = readSensorSamples(row, start, payload)
    val kept = samples.offsetsUs.indices.filter { samples.offsetsUs[it] >= cutoff }
    check(cutoff > 0 && kept.isNotEmpty())
    target.put("stream_id", row.getLong("stream_id"))
    target.put("capture_seq", row.getLong("capture_seq"))
    target.put("codec", codec)
    target.put("reading_count", kept.size)
    if (kept.size == samples.offsetsUs.size) {
        // A retry still spans the cutoff because the original start anchors offsets and upload identity.
        target.put("quality_flags", row.getInt("quality_flags"))
        target.put("payload", payload)
        return
    }

    // Clock reversals leave holes. Preserve the original position map across successive purges.
    val positions = IntArray(kept.size) { samples.positions?.get(kept[it]) ?: kept[it] }
    val offsets = LongArray(kept.size) { samples.offsetsUs[kept[it]] }
    val accuracy = IntArray(kept.size) { samples.accuracy[kept[it]] }
    val axes = samples.axes.map { axis -> IntArray(kept.size) { axis[kept[it]] } }
    val encoded = SensorBurstCodec.encode(offsets, axes, accuracy, codec, positions, samples.originalCount)
    // SQL can validate the replacement set and bitmap marker, but only the codec can verify every plane.
    val verified = SensorBurstCodec.decode(encoded, kept.size, axes.size, codec)
    check(verified.originalCount == samples.originalCount && verified.positions.contentEquals(positions) &&
        verified.offsetsUs.contentEquals(offsets) && verified.accuracy.contentEquals(accuracy) &&
        axes.indices.all { verified.axes[it].contentEquals(axes[it]) }) { "Sensor purge verification failed" }
    target.put("quality_flags", sensorQualityFlags(axes, trimmed = true))
    target.put("payload", encoded)
}
