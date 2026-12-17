package com.openlattice.chronicle.storage

import com.google.protobuf.ByteString
import com.openlattice.chronicle.android.RejectedUploadRow
import com.openlattice.chronicle.android.UploadRowRejectionReason.BEFORE_ERASURE_CUTOFF
import com.openlattice.chronicle.android.UploadRowRejectionReason.CUTOFF_UNRESOLVED
import com.openlattice.chronicle.sensor.SensorBuild
import com.openlattice.chronicle.sensor.SensorBurst
import com.openlattice.chronicle.sensor.SensorSource
import com.openlattice.chronicle.sensor.SensorTime
import com.openlattice.chronicle.sensor.SensorUpload
import com.openlattice.chronicle.services.upload.UploadRowRejectedException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.nio.ByteBuffer
import java.time.Instant
import java.util.UUID

internal fun sensorBurst(): SensorBurst.Builder = SensorBurst.newBuilder()
    .setSource(SensorSource.ANDROID_SENSOR_ROTATION_VECTOR).setCaptureSeq(7)
    .setBurstStart(SensorTime.newBuilder().setSeconds(0).setNanos(900))
    .setTimezone("Etc/UTC").setOffsetSeconds(0)
    .setBuild(SensorBuild.newBuilder().setDistribution("research").setVersion("1").setBuildNumber("123"))
    .addAllDeltaNs(listOf(0L, 200L, -100L)).setValueCount(5)
    .addAllValues(listOf(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, Int.MIN_VALUE, 12, 13, 0x7f800001, 15))
    .addAllAccuracy(listOf(-1, 3, 2))

internal fun SensorCapture.withOperation(operation: UUID): SensorCapture {
    val bytes = ByteBuffer.allocate(16).putLong(operation.mostSignificantBits).putLong(operation.leastSignificantBits)
    return SensorCapture(burst.toBuilder().setErasureOperationId(ByteString.copyFrom(bytes.array())).build())
}

class SensorCaptureTest {
    @Test fun capturedZoneLengthCountsUtf16Units() {
        fun read(zone: String) = parseSensorUpload(SensorUpload.newBuilder()
            .addBursts(sensorBurst().setTimezone(zone)).build().toByteArray()).single()
        for (zone in listOf("a".repeat(100), "😀".repeat(50))) {
            assertEquals(zone, read(zone).burst.timezone)
            assertThrows(UploadRowRejectedException::class.java) { read(zone + "x") }
        }
    }

    @Test fun cutoffRequiresCurrentProofAndNeverMovesReadingTimes() {
        val at = Instant.ofEpochSecond(0, 1000)
        val bound = SensorCutoff(at, UUID.randomUUID())
        val raw = SensorCapture(sensorBurst().build())
        val proved = raw.withOperation(checkNotNull(bound.operationId))
        val before = bound.copy(at = at.plusNanos(1000))
        fun held(capture: SensorCapture, cutoff: SensorCutoff?) {
            val failure = assertThrows(UploadRowRejectedException::class.java) { capture.forUpload(cutoff) }
            assertEquals(listOf(RejectedUploadRow(raw.id, CUTOFF_UNRESOLVED)), failure.rejectedRows)
        }
        assertEquals(false, raw.forUpload(null).replayOnly)
        assertEquals(true, raw.forUpload(bound).replayOnly)
        held(raw, before)
        held(proved, null)
        held(proved, bound.copy(operationId = null))
        held(proved, before.copy(operationId = UUID.randomUUID()))
        val past = assertThrows(UploadRowRejectedException::class.java) { proved.forUpload(before) }
        assertEquals(listOf(RejectedUploadRow(raw.id, BEFORE_ERASURE_CUTOFF)), past.rejectedRows)
        val trimmed = proved.forUpload(bound)
        assertEquals(false, trimmed.replayOnly)
        assertEquals(2, trimmed.trimmed)
        assertArrayEquals(intArrayOf(1), trimmed.positions)
        assertArrayEquals(longArrayOf(1), trimmed.offsets)
        assertEquals(0, proved.forUpload(bound.copy(at = Instant.EPOCH)).trimmed)
        for (length in listOf(0, 15, 17)) {
            assertThrows(UploadRowRejectedException::class.java) {
                SensorCapture(sensorBurst().setErasureOperationId(ByteString.copyFrom(ByteArray(length))).build())
            }
        }
    }

    @Test fun floorsAbsoluteTimesAndKeepsCaptureOrderAcrossRollback() {
        val capture = parseSensorUpload(SensorUpload.newBuilder().addBursts(sensorBurst()).build().toByteArray()).single()
        val full = capture.project(null)
        assertArrayEquals(longArrayOf(0, 1, 0), full.offsets)
        assertArrayEquals(intArrayOf(13, 0x7f800001, 15), full.axes.last())
        assertEquals(1, full.flags)
        val kept = capture.project(Instant.ofEpochSecond(0, 1000))
        assertEquals(2, kept.trimmed)
        assertArrayEquals(longArrayOf(1), kept.offsets)
        assertArrayEquals(intArrayOf(3), kept.accuracy)
        assertEquals(7, kept.flags)
        assertThrows(UploadRowRejectedException::class.java) { capture.project(Instant.ofEpochSecond(0, 2000)) }
    }

    @Test fun trimmedClockReversalPreservesOriginalSamplePositionsOnRetry() {
        fun project(vararg times: Long) = SensorCapture(sensorBurst().clearDeltaNs().addAllDeltaNs(times.toList())
            .clearAccuracy().addAllAccuracy(List(4) { 1 }).setValueCount(1).clearValues()
            .addAllValues(List(4) { 7 }).build()).project(Instant.ofEpochSecond(0, 3000))
        val kept = project(1000, 4000, 2000, 5000)
        val shifted = project(1000, 2000, 4000, 5000)
        assertArrayEquals(kept.offsets, shifted.offsets)
        for (codec in listOf(SensorBurstCodec.PCO, SensorBurstCodec.ZSTD)) {
            val payload = SensorBurstCodec.encode(kept.offsets, kept.axes, kept.accuracy, codec, kept.positions, 4)
            val decoded = SensorBurstCodec.decode(payload, 2, 1, codec)
            assertArrayEquals(intArrayOf(1, 3), decoded.positions)
            assertEquals(true, kept.matches(payload, codec))
            assertEquals(false, shifted.matches(payload, codec))
            for (invalid in listOf(0, 2, 15, 18)) {
                assertThrows(IllegalArgumentException::class.java) {
                    SensorBurstCodec.decode(payload.copyOf().apply { this[6] = invalid.toByte() }, 2, 1, codec)
                }
            }
        }
    }

    @Test fun compressionFailureOnlyRetriesOnceAndNeverRetriesBadInput() {
        val attempts = mutableListOf<Int>()
        fun compress(time: Long) = SensorBurstCodec.compress(longArrayOf(time), listOf(intArrayOf(7)), intArrayOf(3)) {
            _, width -> attempts.add(width); null
        }
        assertThrows(IllegalArgumentException::class.java) { compress(-1) }
        assertEquals(emptyList<Int>(), attempts)
        assertThrows(IllegalStateException::class.java) { compress(0) }
        assertEquals(listOf(4, 0), attempts)
    }

    @Test fun retriesCompareRawBitsAcrossCodecs() {
        val row = SensorCapture(sensorBurst().setValues(13, 0).build()).project(null)
        assertEquals(0, row.flags)
        val payload = SensorBurstCodec.encode(row.offsets, row.axes, row.accuracy, SensorBurstCodec.ZSTD)
        assertEquals(true, row.matches(payload, SensorBurstCodec.ZSTD))
        row.axes[3][1] = 0
        assertEquals(false, row.matches(payload, SensorBurstCodec.ZSTD))
    }

    @Test fun refusesInvalidShapesAndRepeatedKeys() {
        for (invalid in listOf(sensorBurst().clearCaptureSeq(), sensorBurst().setCaptureSeq(-1), sensorBurst().clearValues(),
            sensorBurst().clearOffsetSeconds(), sensorBurst().setDeltaNs(1, 31_000_000_000), sensorBurst().clearAccuracy(),
            sensorBurst().setAccuracy(0, 128), sensorBurst().setSourceValue(999))) {
            assertThrows(UploadRowRejectedException::class.java) { SensorCapture(invalid.build()) }
        }
        assertThrows(UploadRowRejectedException::class.java) {
            parseSensorUpload(SensorUpload.newBuilder().addBursts(sensorBurst()).addBursts(sensorBurst()).build().toByteArray())
        }
    }
}
