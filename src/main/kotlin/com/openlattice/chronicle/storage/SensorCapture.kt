package com.openlattice.chronicle.storage

import com.google.protobuf.InvalidProtocolBufferException
import com.openlattice.chronicle.android.RejectedUploadRow
import com.openlattice.chronicle.android.UploadRowRejectionReason
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.generated.MAX_CAPTURED_ZONE_LENGTH
import com.openlattice.chronicle.sensor.SensorBurst
import com.openlattice.chronicle.sensor.SensorUpload
import com.openlattice.chronicle.services.upload.UploadRowRejectedException
import com.openlattice.chronicle.services.upload.requireUploadBatchSize
import com.openlattice.chronicle.services.upload.requireUploadRow
import java.time.Instant
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit.MICROS
import java.util.UUID

internal fun parseSensorUpload(body: ByteArray): List<SensorCapture> {
    val upload = try {
        SensorUpload.parseFrom(body)
    } catch (failure: InvalidProtocolBufferException) {
        throw IllegalArgumentException("Malformed sensor request", failure)
    }
    require(upload.unknownFields.asMap().isEmpty()) { "Unknown sensor request field" }
    requireUploadBatchSize(upload.burstsCount)
    requireUploadRow(upload.burstsCount > 0) { "Empty sensor upload" }
    val keys = mutableSetOf<Pair<Int, Long>>()
    return upload.burstsList.map { burst ->
        requireUploadRow(keys.add(burst.sourceValue to burst.captureSeq)) { "Duplicate sensor capture" }
        SensorCapture(burst)
    }
}

internal data class SensorCutoff(val at: Instant, val operationId: UUID?)

internal class SensorCapture(val burst: SensorBurst) {
    val source = AndroidCollectionSource.entries.singleOrNull {
        it.sensorType != null && it.active && it.id == burst.source.name.lowercase()
    } ?: throw UploadRowRejectedException("Invalid sensor source")
    val id = "${source.id}:${burst.captureSeq}"

    init {
        val time = burst.burstStart
        val build = burst.build
        requireUploadRow(listOf(burst, time, build).all { it.unknownFields.asMap().isEmpty() }) { "Unknown sensor field" }
        requireUploadRow(burst.hasCaptureSeq() && burst.captureSeq >= 0) { "Invalid capture sequence" }
        requireUploadRow(!burst.hasErasureOperationId() || burst.erasureOperationId.size() == 16) {
            "Invalid erasure operation ID"
        }
        requireUploadRow(time.hasSeconds() && time.seconds in -62135596800L..253402300799L &&
            time.hasNanos() && time.nanos in 0..999_999_999 && burst.hasOffsetSeconds() &&
            burst.offsetSeconds in -64800..64800 && burst.timezone.length <= MAX_CAPTURED_ZONE_LENGTH &&
            listOf(burst.timezone, build.distribution, build.version, build.buildNumber).all {
                it.isNotBlank() && '\u0000' !in it
            }) { "Invalid sensor timestamp, timezone or build" }
        val n = burst.deltaNsCount
        requireUploadRow(n in 1..32_000 && burst.valueCount in 1..16 && burst.valuesCount == n * burst.valueCount &&
            burst.accuracyCount == n && burst.accuracyList.all { it in -128..127 }) { "Invalid sensor planes" }
    }

    // Floor each absolute instant, preserving capture order even when the clock goes backwards.
    private val origin = Instant.ofEpochSecond(burst.burstStart.seconds, burst.burstStart.nanos.toLong())
    private val times = Array(burst.deltaNsCount) { origin.plusNanos(burst.getDeltaNs(it)).truncatedTo(MICROS) }
    val start = times.min().atOffset(ZoneOffset.UTC)
    val end = times.max().atOffset(ZoneOffset.UTC)

    init {
        requireUploadRow(start.year >= 1 && end.year <= 9999 && end <= start.plusSeconds(30)) { "Invalid sensor span" }
    }

    /** A stored capture can prove a retry without a phone-side operation ID. The writer checks that under lock. */
    fun forUpload(cutoff: SensorCutoff?): SensorProjection {
        val replayOnly = cutoff != null && !burst.hasErasureOperationId()
        if (burst.hasErasureOperationId()) {
            val bytes = burst.erasureOperationId.asReadOnlyByteBuffer()
            if (UUID(bytes.long, bytes.long) != cutoff?.operationId) reject(UploadRowRejectionReason.CUTOFF_UNRESOLVED)
        }
        return project(cutoff?.at, replayOnly)
    }

    fun project(cutoff: Instant?, replayOnly: Boolean = false): SensorProjection {
        val kept = times.indices.filter { cutoff == null || times[it] >= cutoff }
        if (kept.isEmpty()) reject(if (replayOnly) UploadRowRejectionReason.CUTOFF_UNRESOLVED
            else UploadRowRejectionReason.BEFORE_ERASURE_CUTOFF)
        val offsets = LongArray(kept.size) { MICROS.between(start.toInstant(), times[kept[it]]) }
        val axes = List(burst.valueCount) { axis ->
            IntArray(kept.size) { burst.getValues(axis * times.size + kept[it]) }
        }
        val accuracy = IntArray(kept.size) { burst.getAccuracy(kept[it]) }
        return SensorProjection(this, offsets, axes, accuracy, if (kept.size == times.size) null else kept.toIntArray(), replayOnly)
    }

    fun reject(reason: UploadRowRejectionReason, field: String? = null): Nothing =
        throw UploadRowRejectedException("Sensor capture rejected", rejectedRows = listOf(RejectedUploadRow(id, reason, field)))
}

internal fun sensorQualityFlags(axes: List<IntArray>, trimmed: Boolean): Int =
    (if (axes.any { axis -> axis.any { it and 0x7f800000 == 0x7f800000 } }) 1 else 0) or
        (if (axes.all { axis -> axis.all { it == axis.first() } }) 2 else 0) or
        (if (trimmed) 4 else 0)

internal class SensorProjection(
    val capture: SensorCapture,
    val offsets: LongArray,
    val axes: List<IntArray>,
    val accuracy: IntArray,
    val positions: IntArray?,
    val replayOnly: Boolean,
) {
    val trimmed = capture.burst.deltaNsCount - offsets.size
    val flags = sensorQualityFlags(axes, trimmed > 0)

    fun compress() = SensorBurstCodec.compress(offsets, axes, accuracy, positions, capture.burst.deltaNsCount)

    fun matches(payload: ByteArray, codec: Int): Boolean {
        val decoded = SensorBurstCodec.decode(payload, offsets.size, axes.size, codec)
        return decoded.originalCount == capture.burst.deltaNsCount && decoded.positions.contentEquals(positions) &&
            decoded.offsetsUs.contentEquals(offsets) && decoded.accuracy.contentEquals(accuracy) &&
            axes.indices.all { decoded.axes[it].contentEquals(axes[it]) }
    }
}
