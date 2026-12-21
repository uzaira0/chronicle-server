package com.openlattice.chronicle.services.upload

import com.openlattice.chronicle.android.AndroidSensorSample
import com.openlattice.chronicle.android.RejectedUploadRow
import com.openlattice.chronicle.android.UploadRowRejectionReason
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.storage.MissingSensorWeek
import com.openlattice.chronicle.storage.SensorBurstCodec
import com.openlattice.chronicle.storage.readSensorBurst
import com.openlattice.chronicle.storage.sensorQualityFlags
import com.openlattice.chronicle.util.SqlFailures
import java.sql.SQLException
import java.time.temporal.ChronoUnit.MICROS
import java.util.UUID

private class Reading(val sample: AndroidSensorSample) {
    val time = sample.timestamp.truncatedTo(MICROS)
    val accuracy = sample.accuracy ?: -128
    val axes: List<Int>

    fun sameFormat(other: Reading) = axes.size == other.axes.size &&
        sample.timezone == other.sample.timezone && time.offset == other.time.offset

    fun sameSample(other: Reading) = sample.sensor == other.sample.sensor && time == other.time &&
        sample.timezone == other.sample.timezone && accuracy == other.accuracy && axes == other.axes

    init {
        val columns = listOf(sample.x, sample.y, sample.z, sample.w)
        axes = sample.values.ifEmpty { columns.filterNotNull() }.map { it.toRawBits() }
        requireUploadRow(axes.size in 1..16 && (sample.accuracy == null || accuracy in -127..127) &&
            columns.indices.all { columns[it] == null || columns[it]?.toRawBits() == axes.getOrNull(it) }) {
            "Invalid legacy sensor planes"
        }
    }
}

private fun rejectSample(id: UUID): Nothing = throw UploadRowRejectedException(
    "Sensor sample differs",
    rejectedRows = listOf(RejectedUploadRow(id.toString(), UploadRowRejectionReason.CONTENT_DIFFERS)),
)

/** A JSON retry can contain any subset of a previous burst. Compare each original sample before regrouping. */
internal fun StorageIngest.sensorSamples(samples: List<AndroidSensorSample>, sent: Int): Int {
    requireUploadBatchSize(sent)
    val fresh = mutableListOf<Pair<Long, List<Reading>>>()
    // Validate before splitting by stream. One JSON receipt acknowledges a sample ID only once.
    val readings = linkedMapOf<UUID, Reading>()
    for (sample in samples) {
        val row = Reading(sample)
        val prior = readings.putIfAbsent(sample.id, row) ?: continue
        if (!prior.sameSample(row)) rejectSample(sample.id)
    }
    val bySource = readings.values.groupBy { AndroidCollectionSource.forSensor(it.sample.sensor).id }.toSortedMap()
    for ((source, batch) in bySource) {
        val stream = stream(source)
        val rows = pendingReadings(stream, batch)
        var start = 0
        while (start < rows.size) {
            val end = burstEnd(rows, start)
            fresh += stream to rows.subList(start, end)
            start = end
        }
    }
    val upload = receipt(1, sent, samples.size, fresh.sumOf { it.second.size })
    for ((stream, rows) in fresh) writeBurst(stream, upload, rows)
    return samples.size
}

private fun burstEnd(rows: List<Reading>, start: Int): Int {
    val first = rows[start]
    var low = first.time
    var high = first.time
    var end = start + 1
    while (end < rows.size && end - start < 32000) {
        val row = rows[end]
        low = minOf(low, row.time)
        high = maxOf(high, row.time)
        if (!first.sameFormat(row) || high > low.plusSeconds(30)) break
        end++
    }
    return end
}

private fun StorageIngest.pendingReadings(stream: Long, batch: List<Reading>): List<Reading> {
    val pending = batch.associateByTo(linkedMapOf()) { it.sample.id }
    query("""
        SELECT b.*, s.device_id, s.source_id, z.name timezone, c.sample_id, c.original_position, h.source_row_id
        FROM client_sensor_ids c JOIN android_sensor_bursts b USING (stream_id, capture_seq)
        JOIN streams s USING (stream_id, study_key) JOIN time_zones z USING (zone_id)
        LEFT JOIN historical_sensor_samples h
            USING (stream_id, capture_seq, study_key, burst_start, received_at, sample_id, original_position)
        WHERE c.stream_id = ? AND c.sample_id = ANY(?)
    """, stream, pending.keys.toTypedArray()) { result ->
        val id = result.getObject("sample_id", UUID::class.java)
        val row = checkNotNull(pending.remove(id))
        val stored = readSensorBurst(result)
        // A purge leaves the client's original position stable while compacting the stored planes.
        val position = result.getInt("original_position")
        val index = stored.samples.positions?.binarySearch(position) ?: position
        check(index in stored.samples.offsetsUs.indices) { "Missing retained sensor position" }
        val time = stored.timestamp(index)
        // V17 timestamptz retained the JDBC-rounded instant. Its offset was reconstructed from the zone.
        val sameTime = if (result.getObject("source_row_id") != null) {
            time.toInstant() == row.sample.timestamp.toInstant().plusNanos(500).truncatedTo(MICROS)
        } else time == row.time
        val sameValues = stored.samples.accuracy[index] == row.accuracy && stored.samples.axes.map { it[index] } == row.axes
        if (!sameTime || stored.timezone != row.sample.timezone || !sameValues) {
            rejectSample(id)
        }
    }
    return pending.values.toList()
}

private fun StorageIngest.writeBurst(stream: Long, upload: Long, rows: List<Reading>) {
    val (study, seq) = query("""
        SELECT study_key, nextval('client_sensor_seq') FROM streams WHERE stream_id = ?
    """, stream) { it.getInt(1) to it.getLong(2) }.single()
    val first = rows.minOf { it.time }
    val axes = rows.first().axes.indices.map { axis -> IntArray(rows.size) { rows[it].axes[axis] } }
    val encoded = SensorBurstCodec.compress(LongArray(rows.size) { MICROS.between(first, rows[it].time) },
        axes, IntArray(rows.size) { rows[it].accuracy })
    try {
        check(execute("""
            INSERT INTO android_sensor_bursts(received_at, burst_start, burst_end, upload_id, stream_id, capture_seq,
                zone_id, offset_seconds, build_id, study_key, reading_count, value_count, codec, quality_flags, payload)
            VALUES (now(), ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
        """, first, rows.maxOf { it.time }, upload, stream, seq, zone(rows.first().sample.timezone),
            first.offset.totalSeconds, build("android", null), study, rows.size, axes.size, encoded.codec,
            sensorQualityFlags(axes, false), encoded.payload) == 1)
    } catch (failure: SQLException) {
        if (failure.sqlState == "23514" && failure.message.orEmpty().contains("no partition of relation")) {
            throw MissingSensorWeek(study)
        }
        throw SqlFailures.sanitize(failure)
    }
    check(execute("""
        INSERT INTO client_sensor_ids(stream_id, capture_seq, sample_id, original_position)
        SELECT ?, ?, id, n-1 FROM unnest(?::uuid[]) WITH ORDINALITY AS batch(id,n)
    """, stream, seq, rows.map { it.sample.id }.toTypedArray()) == rows.size)
}
