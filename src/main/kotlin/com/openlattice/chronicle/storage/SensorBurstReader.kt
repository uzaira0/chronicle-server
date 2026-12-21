package com.openlattice.chronicle.storage

import java.sql.ResultSet
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit.MICROS

/** Read b.*, streams.device_id, streams.source_id and time_zones.name AS timezone from a scoped query. */
internal fun readSensorBurst(row: ResultSet): StoredSensorBurst {
    val offset = ZoneOffset.ofTotalSeconds(row.getInt("offset_seconds"))
    val start = row.getObject("burst_start", OffsetDateTime::class.java).withOffsetSameInstant(offset)
    val samples = readSensorSamples(row, start, row.getBytes("payload"))
    return StoredSensorBurst(
        row.getLong("stream_id"), row.getInt("device_id"), row.getInt("source_id"),
        row.getLong("capture_seq"), row.getString("timezone"), start, samples,
    )
}

internal fun readSensorSamples(row: ResultSet, start: OffsetDateTime, payload: ByteArray): SensorBurstCodec.Decoded {
    val samples = SensorBurstCodec.decode(
        payload, row.getInt("reading_count"), row.getInt("value_count"), row.getInt("codec"),
    )
    val end = row.getObject("burst_end", OffsetDateTime::class.java)
    val trimmed = row.getInt("quality_flags") and 4 != 0
    require(trimmed == (samples.positions != null)) { "Inconsistent sensor trim flag" }
    // A cutoff retains the original start, and a clock reversal can put the latest sample anywhere.
    require(trimmed || samples.offsetsUs.min() == 0L) { "Inconsistent sensor start" }
    require(start.plus(samples.offsetsUs.max(), MICROS).isEqual(end)) { "Inconsistent sensor end" }
    return samples
}
