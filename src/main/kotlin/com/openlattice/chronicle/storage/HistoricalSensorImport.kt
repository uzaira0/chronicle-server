package com.openlattice.chronicle.storage

import com.openlattice.chronicle.collection.AndroidCollectionSource
import java.nio.ByteBuffer
import java.sql.Connection
import java.sql.ResultSet
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.temporal.ChronoUnit.MICROS
import java.util.UUID

/** Offline only. The enclosing transaction owns the restored rows and their authenticated evidence. */
internal class HistoricalSensorImport(private val db: Connection) {
    private data class Scope(
        val study: Int, val stream: Long, val upload: Long, val build: Int, val zone: Int,
        val received: OffsetDateTime, val offset: Int, val count: Int,
    )

    private class Sample(row: ResultSet) {
        val id: UUID = row.getObject("sample_id", UUID::class.java)
        val source = row.getLong("source_row_id")
        val position = row.getInt("original_position")
        val time: OffsetDateTime = row.getObject("sample_timestamp", OffsetDateTime::class.java)
        val accuracy = row.getInt("accuracy").let { if (row.wasNull()) -128 else it.also { require(it in -127..127) } }
        val axes = row.getString("numbers").split(',').map { value ->
            val number = value.toFloat()
            require(number.isFinite() && number.toString().toBigDecimal().compareTo(value.toBigDecimal()) == 0)
            number.toRawBits()
        }.toMutableList()
        val scope = Scope(
            row.getInt("study_key"), row.getLong("stream_id"), row.getLong("upload_id"),
            row.getInt("build_id"), row.getInt("zone_id"), row.getObject("received_at", OffsetDateTime::class.java),
            ZoneId.of(row.getString("timezone")).rules.getOffset(time.toInstant()).totalSeconds, row.getInt("sample_count"),
        )

        init {
            val sensor = AndroidCollectionSource.fromId(row.getString("name")).sensorType
            require(sensor != null && sensor.name == row.getString("sensor_type"))
            require(axes.size in 1..16)
            for ((i, name) in listOf("x", "y", "z", "w").withIndex()) {
                val bits = row.getBytes(name)?.let { ByteBuffer.wrap(it).int }
                // JSONB normalizes negative zero. The original real column retains its sign.
                if (bits == Int.MIN_VALUE && axes.getOrNull(i) == 0) {
                    axes[i] = bits
                } else require(bits == axes.getOrNull(i)) { "Conflicting historical sensor axes" }
            }
        }
    }

    /** One historical capture, validated and laid out as the burst columns store it. */
    private class Capture(firstRow: Long, val samples: List<Sample>, val start: OffsetDateTime) {
        val captureSeq = -firstRow
        val scope = samples.first().scope
        val end: OffsetDateTime = samples.maxOf { it.time }
        val offsets = LongArray(samples.size) { MICROS.between(start, samples[it].time) }
        val axes = samples.first().axes.indices.map { axis -> IntArray(samples.size) { samples[it].axes[axis] } }
        val accuracy = IntArray(samples.size) { samples[it].accuracy }
        val flags = sensorQualityFlags(axes, trimmed = false)
    }

    fun convert(firstRow: Long) {
        check(!db.autoCommit && firstRow > 0)
        val (study, participant, cutoff) = readOwner(firstRow)
        val samples = readSamples(firstRow, study, participant)
        val first = samples.firstOrNull() ?: error("Historical sensor evidence unavailable")
        check(first.source == firstRow && samples.size == first.scope.count)
        samples.forEachIndexed { i, s ->
            check(s.position == i && s.scope == first.scope && s.axes.size == first.axes.size)
        }
        val start = samples.minOf { it.time }
        check(cutoff == null || !start.isBefore(cutoff)) { "Historical capture intersects a purge" }
        val capture = Capture(firstRow, samples, start)
        val encoded = SensorBurstCodec.compress(capture.offsets, capture.axes, capture.accuracy)
        db.prepareStatement("SELECT public.chronicle_sensor_partitions_prepare(?, ?)").use {
            it.setInt(1, capture.scope.study)
            it.setObject(2, capture.scope.received)
            it.execute()
        }
        if (insertBurst(capture, encoded) == 1) insertSampleIds(capture)
        verifyStored(capture)
    }

    private fun readOwner(firstRow: Long): Triple<UUID, String, OffsetDateTime?> = db.prepareStatement("""
        SELECT study_id, participant_id, public.chronicle_v17_cutoff(study_id, participant_id)
        FROM chronicle_v17.android_sensor_data WHERE legacy_row_id = ?
    """).use { query ->
        query.setLong(1, firstRow)
        query.executeQuery().use { r ->
            check(r.next()) { "Missing historical sensor capture" }
            Triple(r.getObject(1, UUID::class.java), r.getString(2), r.getObject(3, OffsetDateTime::class.java))
        }
    }

    private fun readSamples(firstRow: Long, study: UUID, participant: String): List<Sample> = db.prepareStatement("""
        SELECT e.*, v.sample_id, v.sensor_type, v.sample_timestamp, v.timezone, s.study_key,
               src.name, u.received_at, z.zone_id, v.accuracy,
               float4send(v.x) x, float4send(v.y) y, float4send(v.z) z, float4send(v.w) w,
               array_to_string(ARRAY(SELECT jsonb_array_elements_text(v."values")), ',') numbers
        FROM public.v17_sensor_evidence e
        JOIN chronicle_v17.android_sensor_data v ON v.legacy_row_id = e.source_row_id
        JOIN public.streams s ON s.stream_id = e.stream_id AND s.study_id = v.study_id
            AND s.participant_id = v.participant_id
        JOIN public.devices d ON d.device_id = s.device_id AND d.random_device_id = v.random_device_id
        JOIN public.sources src ON src.source_id = s.source_id AND src.is_sensor
        JOIN public.uploads u ON u.upload_id = e.upload_id AND u.device_id = d.device_id
        JOIN public.builds b ON b.build_id = e.build_id
        JOIN public.time_zones z ON z.name = v.timezone
        WHERE e.first_row_id = ? AND v.study_id = ? AND v.participant_id = ?
            AND u.family = 1 AND u.records_stored > 0 AND u.received_at = v.uploaded_at
            AND d.device_type = 'Android' AND b.platform = 'android'
            AND b.version <> '' AND b.build_number <> '' AND b.distribution <> ''
            AND sha256(record_send(v)) = e.source_sha256 AND sha256(record_send(u)) = e.receipt_sha256
            AND sha256(record_send(b)) = e.build_sha256 AND jsonb_array_length(v."values") BETWEEN 1 AND 16
            AND NOT EXISTS (SELECT FROM jsonb_array_elements(v."values") a WHERE jsonb_typeof(a) <> 'number')
        ORDER BY e.original_position FOR UPDATE OF e FOR SHARE OF v, u, b, s, d, z, src
    """).use { query ->
        query.setLong(1, firstRow)
        query.setObject(2, study)
        query.setString(3, participant)
        query.executeQuery().use { rows -> buildList { while (rows.next()) add(Sample(rows)) } }
    }

    private fun insertBurst(capture: Capture, encoded: SensorBurstCodec.Encoded): Int = db.prepareStatement("""
        INSERT INTO public.android_sensor_bursts
            (received_at, burst_start, burst_end, upload_id, stream_id, capture_seq, zone_id, offset_seconds,
             build_id, study_key, reading_count, value_count, codec, quality_flags, payload)
        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT DO NOTHING
    """).use { query ->
        val scope = capture.scope
        listOf(scope.received, capture.start, capture.end, scope.upload, scope.stream, capture.captureSeq, scope.zone,
            scope.offset, scope.build, scope.study, capture.samples.size, capture.axes.size, encoded.codec, capture.flags,
            encoded.payload)
            .forEachIndexed { i, value -> query.setObject(i + 1, value) }
        query.executeUpdate()
    }

    private fun insertSampleIds(capture: Capture) = db.prepareStatement("""
        INSERT INTO public.historical_sensor_samples
            (stream_id, capture_seq, original_position, sample_id, study_key, burst_start, received_at, source_row_id)
        SELECT ?, ?, ordinal - 1, sample, ?, ?, ?, source
        FROM unnest(?::uuid[], ?::bigint[]) WITH ORDINALITY AS a(sample, source, ordinal)
    """).use { query ->
        query.setLong(1, capture.scope.stream)
        query.setLong(2, capture.captureSeq)
        query.setInt(3, capture.scope.study)
        query.setObject(4, capture.start)
        query.setObject(5, capture.scope.received)
        query.setObject(6, capture.samples.map { it.id }.toTypedArray())
        query.setObject(7, capture.samples.map { it.source }.toLongArray())
        check(query.executeUpdate() == capture.samples.size)
    }

    /** A retry must match the full original capture, even when its stored codec differs. */
    private fun verifyStored(capture: Capture) = db.prepareStatement("""
        SELECT b.*, array_agg(h.sample_id ORDER BY h.original_position) AS ids,
               array_agg(h.source_row_id ORDER BY h.original_position) AS originals,
               max(h.original_position) AS last_position
        FROM public.android_sensor_bursts b JOIN public.historical_sensor_samples h
            USING (stream_id, capture_seq, study_key, burst_start, received_at)
        WHERE b.study_key = ? AND b.stream_id = ? AND b.capture_seq = ? AND b.received_at = ?
        GROUP BY b.stream_id, b.capture_seq, b.study_key, b.burst_start, b.received_at
    """).use { query ->
        val scope = capture.scope
        query.setInt(1, scope.study)
        query.setLong(2, scope.stream)
        query.setLong(3, capture.captureSeq)
        query.setObject(4, scope.received)
        query.executeQuery().use { r ->
            val samples = capture.samples
            check(r.next() && r.getInt("last_position") == samples.lastIndex)
            check((r.getArray("ids").array as Array<*>).toList() == samples.map { it.id })
            check((r.getArray("originals").array as Array<*>).toList() == samples.map { it.source })
            check(r.getLong("upload_id") == scope.upload && r.getInt("build_id") == scope.build &&
                r.getInt("zone_id") == scope.zone && r.getInt("offset_seconds") == scope.offset &&
                r.getInt("quality_flags") == capture.flags &&
                r.getObject("burst_start", OffsetDateTime::class.java) == capture.start &&
                r.getObject("burst_end", OffsetDateTime::class.java) == capture.end)
            check(storedPayloadMatches(r, capture) && !r.next())
        }
    }

    private fun storedPayloadMatches(r: ResultSet, capture: Capture): Boolean {
        val decoded = SensorBurstCodec.decode(r.getBytes("payload"), r.getInt("reading_count"),
            r.getInt("value_count"), r.getInt("codec"))
        val axes = capture.axes
        return decoded.positions == null && decoded.offsetsUs.contentEquals(capture.offsets) &&
            decoded.accuracy.contentEquals(capture.accuracy) && axes.size == decoded.axes.size &&
            axes.indices.all { axes[it].contentEquals(decoded.axes[it]) }
    }
}
