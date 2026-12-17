package com.openlattice.chronicle.services.upload

import com.google.protobuf.ByteString
import com.openlattice.chronicle.collection.IosBatteryState
import com.openlattice.chronicle.collection.IosObservation
import com.openlattice.chronicle.ios.IosBatteryRecord
import com.openlattice.chronicle.ios.IosBatteryUpload
import java.util.UUID
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

// Independent wire vector. Includes an explicit false, promoted binary32 level and a non-hour offset.
internal fun batteryWireBytes(): ByteArray =
    ("0a400a10709884bdd4724c0d9307a3a8f6e96ebd1080c49fd50c18959aef3a20b8c3022a0e417369612f4b6174686d616e6475" +
        "390000008014aed73f4003480050021209312e302028313032291a0872657365617263682203313032")
        .chunked(2).map { it.toInt(16).toByte() }.toByteArray()

class IosBatteryWireTest {
    private val wire = IosBatteryUpload.parseFrom(batteryWireBytes())
    private val row = wire.recordsList.single()
    private val id = UUID.fromString("709884bd-d472-4c0d-9307-a3a8f6e96ebd")
    private val unknown = byteArrayOf(0x78, 1)

    private fun single(record: IosBatteryRecord.Builder) =
        IosBatteryUpload.newBuilder().addRecords(record).build().toByteArray()

    private fun rejected(data: ByteArray) =
        assertThrows(BatteryRequestRejected::class.java) { parseIosBattery(data) }

    @Test fun timezoneLimitMatchesJsonAndRefusesOnlyTheNamedRow() {
        for (zone in listOf("a".repeat(100), "😀".repeat(50))) {
            assertEquals(zone, parseIosBattery(single(row.toBuilder().setTimezone(zone))).events.single().zone)
            val error = rejected(single(row.toBuilder().setTimezone(zone + "x")))
            assertEquals(mapOf("id" to id.toString(), "field" to "timezone", "reason" to "INVALID_FIELD"), error.row)
        }
    }

    @Test fun exactBytesClockAndBuild() {
        assertArrayEquals(batteryWireBytes(), wire.toByteArray())
        val batch = parseIosBattery(batteryWireBytes())
        val event = batch.events.single()
        assertEquals(id, event.recordId)
        assertEquals(1_700_000_000L, event.recordedAt.toEpochSecond())
        assertEquals(123456789, event.recordedAt.nano)
        assertEquals(20700, event.recordedAt.offset.totalSeconds)
        assertEquals("Asia/Kathmandu", event.zone)
        assertEquals(0.37f.toDouble().toRawBits(), event.level!!.toRawBits())
        assertEquals(false, event.lowPowerMode)
        assertEquals(IosBatteryState.charging, event.state)
        assertEquals(IosObservation.launch_snapshot, event.observedBy)
        assertEquals("1.0 (102)", event.producerVersion)
        assertEquals("research", batch.distribution)
        assertEquals("102", batch.buildNumber)
    }

    @Test fun absenceIsDistinctFromZeroAndErasureEvidenceSurvives() {
        val missing = parseIosBattery(single(row.toBuilder().clearLevel()))
        assertNull(missing.events.single().level)
        assertNull(missing.events.single().producerVersion)
        val zero = parseIosBattery(single(row.toBuilder().setLevel(0.0).setOffsetSeconds(0)
            .setRecordedAtNanos(0).setRecordedAtSeconds(0).setErasureOperationId(row.recordId)))
        assertEquals(0L, zero.events.single().level!!.toRawBits())
        assertEquals(mapOf(id to id), zero.operations)
    }

    @Test fun badRecordTargetsOnlyThatRecord() {
        for ((field, record) in listOf(
            "low_power_mode" to row.toBuilder().clearLowPowerMode(),
            "recorded_at_seconds" to row.toBuilder().clearRecordedAtSeconds(),
            "recorded_at_nanos" to row.toBuilder().clearRecordedAtNanos(),
            "recorded_at_nanos" to row.toBuilder().setRecordedAtNanos(1_000_000_000),
            "offset_seconds" to row.toBuilder().clearOffsetSeconds(),
            "offset_seconds" to row.toBuilder().setOffsetSeconds(-64801),
            "timezone" to row.toBuilder().clearTimezone(),
            "state" to row.toBuilder().setStateValue(0),
            "observed_by" to row.toBuilder().setObservedByValue(123),
            "erasure_operation_id" to row.toBuilder().setErasureOperationId(ByteString.EMPTY),
            "level" to row.toBuilder().setLevel(Double.NaN),
        )) {
            val error = rejected(single(record))
            assertEquals("UPLOAD_ROW_REJECTED", error.code)
            assertEquals(mapOf("id" to id.toString(), "field" to field, "reason" to "INVALID_FIELD"), error.row)
        }
        assertEquals(mapOf("index" to 0, "field" to "record_id", "reason" to "INVALID_FIELD"),
            rejected(single(row.toBuilder().clearRecordId())).row)
        assertEquals(1, rejected(wire.toBuilder().addRecords(row).build().toByteArray()).row?.get("index"))
        val extra = IosBatteryRecord.parseFrom(row.toByteArray() + unknown)
        assertEquals(mapOf("id" to id.toString(), "field" to "15", "reason" to "UNKNOWN_FIELD"),
            rejected(single(extra.toBuilder())).row)
    }

    @Test fun invalidEnvelopeDoesNotBlameIndividualRows() {
        for (bytes in listOf(
            byteArrayOf(), byteArrayOf(10, 2, 0), batteryWireBytes() + unknown,
            wire.toBuilder().setProducerVersion("   ").build().toByteArray(),
            wire.toBuilder().setDistribution("a\u0000b").build().toByteArray(),
            wire.toBuilder().setBuildNumber("1".repeat(65)).build().toByteArray(),
            ByteArray((MAX_UPLOAD_ROWS + 1) * 2) { if (it % 2 == 0) 10 else 0 },
        )) {
            val error = rejected(bytes)
            assertEquals("REQUEST_FIELD_REJECTED", error.code)
            assertNull(error.row)
        }
    }
}
