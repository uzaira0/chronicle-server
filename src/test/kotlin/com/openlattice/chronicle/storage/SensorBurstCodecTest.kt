package com.openlattice.chronicle.storage

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.util.Base64

class SensorBurstCodecTest {
    private val codecs = listOf(SensorBurstCodec.PCO, SensorBurstCodec.ZSTD)

    private fun roundTrip(times: LongArray, axes: List<IntArray>, accuracy: IntArray) {
        for (codec in codecs) {
            val payload = SensorBurstCodec.encode(times, axes, accuracy, codec)
            val decoded = SensorBurstCodec.decode(payload, times.size, axes.size, codec)
            assertArrayEquals(times, decoded.offsetsUs)
            assertArrayEquals(accuracy, decoded.accuracy)
            assertEquals(axes.size, decoded.axes.size)
            axes.forEachIndexed { i, expected -> assertArrayEquals(expected, decoded.axes[i]) }
        }
    }

    @Test
    fun readsStoredPayloadsAcrossEncoderChanges() {
        val fixtures = mapOf(
            1 to "HgAAAHBjbyEDAIEEAQUBAAAAIQDw////BwgAAPwHAAEAABwAAABwY28hAwCBBAEEAQAAABAAAAAAAAAAAAAcAAcAAf8BAg==",
            2 to "GQAAACi1L/0gGIUAAFABAIB/AAAAgAcAAQAyQAIB/wEC",
        )
        for ((codec, encoded) in fixtures) {
            val decoded = SensorBurstCodec.decode(Base64.getDecoder().decode(encoded), 2, 1, codec)
            assertArrayEquals(longArrayOf(7, 0), decoded.offsetsUs)
            assertArrayEquals(intArrayOf(0x7f800001, Int.MIN_VALUE), decoded.axes.single())
            assertArrayEquals(intArrayOf(-1, 2), decoded.accuracy)
        }
    }

    @Test
    fun retainsRawBitsFifthAxisClockRollbackAndSignedAccuracy() {
        val bits = intArrayOf(0, Int.MIN_VALUE, 0x7f800000, -0x800000, 0x7f800001, -1, 0x7fc12345, 1)
        val times = longArrayOf(10, 0, 0, 100, 50, 45, 30_000_000, 20)
        roundTrip(times, List(5) { axis -> IntArray(bits.size) { bits[(axis + it) % bits.size] } },
            intArrayOf(-1, -1, 0, 1, 1, 3, 127, -128))
    }

    @Test
    fun supportsSingleReadingAndMaximumShapeIncludingThreeByteRuns() {
        roundTrip(longArrayOf(0), listOf(intArrayOf(Int.MIN_VALUE)), intArrayOf(-1))
        roundTrip(LongArray(32_000) { it * 900L }, List(16) { axis -> IntArray(32_000) { it xor axis } },
            IntArray(32_000) { if (it < 128) 0 else 1 })
    }

    @Test
    fun rejectsMalformedFramesRunsAndCounts() {
        for (codec in codecs) {
            val bytes = SensorBurstCodec.encode(longArrayOf(0, 1), listOf(intArrayOf(1, 2)), intArrayOf(3, 3), codec)
            fun reject(payload: ByteArray, n: Int = 2, axes: Int = 1, version: Int = codec) {
                assertThrows(IllegalArgumentException::class.java) { SensorBurstCodec.decode(payload, n, axes, version) }
            }
            reject(bytes, 0)
            reject(bytes, 1)
            reject(bytes, 32_001)
            reject(bytes, axes = 17)
            reject(bytes, version = 3)
            reject(bytes, version = 3 - codec)
            reject(bytes.copyOf().apply { fill(-1, 0, 4) })
            reject(bytes.copyOf().apply { this[4] = 0 })
            reject(bytes + 0.toByte())
            reject(bytes.copyOf(bytes.size - 1))
            val frames = bytes.copyOf(bytes.size - 2)
            reject(frames + byteArrayOf(0, 1))
            reject(frames + byteArrayOf(3, 1))
            reject(frames + byteArrayOf(-1, -1, -1, 0, 1))
        }
    }

    @Test
    fun rejectsInvalidInputBeforeCompression() {
        val axes = listOf(intArrayOf(1))
        val accuracy = intArrayOf(1)
        assertThrows(IllegalArgumentException::class.java) { SensorBurstCodec.encode(longArrayOf(-1), axes, accuracy) }
        assertThrows(IllegalArgumentException::class.java) { SensorBurstCodec.encode(longArrayOf(30_000_001), axes, accuracy) }
        assertThrows(IllegalArgumentException::class.java) { SensorBurstCodec.encode(longArrayOf(0), axes, intArrayOf(128)) }
        assertThrows(IllegalArgumentException::class.java) { SensorBurstCodec.encode(longArrayOf(0), listOf(intArrayOf()), accuracy) }
    }
}
