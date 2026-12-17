package com.openlattice.chronicle.storage

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import java.sql.ResultSet
import java.time.OffsetDateTime

class SensorBurstReaderTest {
    private val start = OffsetDateTime.parse("1969-12-31T23:59:59.999999Z")
    private val axes = List(5) { intArrayOf(it, Int.MIN_VALUE, 0x7f800001 + it) }
    private val accuracy = intArrayOf(-128, 3, -1)

    private fun row(codec: Int, positions: IntArray?, offsets: LongArray): ResultSet {
        val payload = SensorBurstCodec.encode(offsets, axes, accuracy, codec, positions, if (positions == null) 3 else 9)
        val row = mock<ResultSet>()
        whenever(row.getBytes("payload")).thenReturn(payload)
        whenever(row.getInt("codec")).thenReturn(codec)
        whenever(row.getInt("quality_flags")).thenReturn(if (positions == null) 1 else 5)
        whenever(row.getInt("reading_count")).thenReturn(3)
        whenever(row.getInt("value_count")).thenReturn(5)
        whenever(row.getLong("capture_seq")).thenReturn(Long.MAX_VALUE)
        whenever(row.getLong("stream_id")).thenReturn(4294967296L)
        whenever(row.getInt("device_id")).thenReturn(17)
        whenever(row.getInt("source_id")).thenReturn(11)
        whenever(row.getInt("offset_seconds")).thenReturn(-21600)
        whenever(row.getString("timezone")).thenReturn("America/Chicago")
        whenever(row.getObject("burst_start", OffsetDateTime::class.java)).thenReturn(start)
        whenever(row.getObject("burst_end", OffsetDateTime::class.java)).thenReturn(start.plusNanos(5000))
        return row
    }

    @Test fun restoresOriginalOrderAcrossRollbackAndTrimWithoutRebasing() {
        for (codec in listOf(SensorBurstCodec.PCO, SensorBurstCodec.ZSTD)) {
            for (positions in listOf(null, intArrayOf(1, 4, 8))) {
                val offsets = longArrayOf(5, if (positions == null) 0 else 2, 5)
                val burst = readSensorBurst(row(codec, positions, offsets))
                assertEquals(17, burst.deviceId)
                assertEquals(11, burst.sourceId)
                assertEquals(4294967296L, burst.streamId)
                assertEquals(Long.MAX_VALUE, burst.captureSeq)
                assertEquals("America/Chicago", burst.timezone)
                assertArrayEquals(axes.last(), burst.samples.axes.last())
                assertArrayEquals(accuracy, burst.samples.accuracy)
                offsets.indices.forEach { i ->
                    assertEquals(positions?.get(i) ?: i, burst.position(i))
                    assertEquals(start.toInstant().plusNanos(offsets[i] * 1000), burst.timestamp(i).toInstant())
                    assertEquals(-21600, burst.timestamp(i).offset.totalSeconds)
                }
            }
        }
    }

    @Test fun rejectsInconsistentBoundsAndTrimFlags() {
        fun reject(row: ResultSet) {
            assertThrows(IllegalArgumentException::class.java) { readSensorBurst(row) }
        }
        reject(row(1, null, longArrayOf(0, 1, 4)))
        reject(row(2, null, longArrayOf(1, 2, 5)))
        val trimmed = row(1, intArrayOf(1, 4, 8), longArrayOf(5, 2, 5))
        whenever(trimmed.getInt("quality_flags")).thenReturn(1)
        reject(trimmed)
    }
}
