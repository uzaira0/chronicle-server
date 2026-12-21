package com.openlattice.chronicle.storage

import java.time.OffsetDateTime
import java.time.temporal.ChronoUnit.MICROS

/** Internal stream keys stay with the burst. Positions refer to the original capture, even after a cutoff. */
internal class StoredSensorBurst(
    val streamId: Long,
    val deviceId: Int,
    val sourceId: Int,
    val captureSeq: Long,
    val timezone: String,
    val start: OffsetDateTime,
    val samples: SensorBurstCodec.Decoded,
) {
    fun timestamp(index: Int): OffsetDateTime = start.plus(samples.offsetsUs[index], MICROS)
    fun position(index: Int): Int = samples.positions?.get(index) ?: index
}
