package com.openlattice.chronicle.services.download

import com.fasterxml.jackson.databind.node.NullNode
import com.geekbeast.mappers.mappers.ObjectMappers
import com.openlattice.chronicle.generated.ResearchExportContracts
import com.openlattice.chronicle.storage.PostgresColumns
import com.openlattice.chronicle.storage.SensorBurstCodec
import com.openlattice.chronicle.storage.readSensorBurst
import com.openlattice.chronicle.study.ParticipantDataType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.time.OffsetDateTime
import java.util.UUID

class SensorBurstExportTest {
    private val study = UUID.fromString("11111111-2222-3333-4444-555555555555")
    private val device = UUID.fromString("00112233-4455-6677-8899-aabbccddeeff")
    private val start = OffsetDateTime.parse("2026-01-01T00:00:00Z")
    private val export = SensorBurstExport(study, emptySet(), start.plusNanos(1000), start.plusNanos(4000), null)
    private val words = intArrayOf(Int.MIN_VALUE, 0x7f800001, 0x7f800000, 0xff800000.toInt(), 0.0001f.toRawBits())

    private val original = "00000000-0000-4000-8000-000000000001"
    private val positions = listOf(3, 4, 5, 7)
    private val keys = positions.map { "$it:aaaaaaaa-1111-4000-8000-00000000000$it:$it" }

    private fun rows(sequence: Long = 4294967301L, mapping: String? = null, lastNaN: Int = words[1]): ResultSet {
        val rows = mock<ResultSet>()
        val payload = SensorBurstCodec.encode(
            longArrayOf(3, 0, 1, 4), words.map { word -> IntArray(4) { word } }.also { it[1][0] = lastNaN },
            intArrayOf(-128, 0, -1, 3),
            SensorBurstCodec.PCO, intArrayOf(3, 4, 5, 7), 8,
        )
        val other = SensorBurstCodec.encode(longArrayOf(0), listOf(intArrayOf(10_000_000f.toRawBits())), intArrayOf(0), SensorBurstCodec.ZSTD)
        whenever(rows.next()).thenReturn(true, true, false)
        whenever(rows.getBytes("payload")).thenReturn(payload, other)
        whenever(rows.getInt("codec")).thenReturn(1, 2)
        whenever(rows.getInt("quality_flags")).thenReturn(5, 0)
        whenever(rows.getInt("reading_count")).thenReturn(4, 1)
        whenever(rows.getInt("value_count")).thenReturn(5, 1)
        whenever(rows.getLong("capture_seq")).thenReturn(sequence, -2L)
        whenever(rows.getString("historical_ids")).thenReturn(mapping, "0:$original:12")
        whenever(rows.getInt("source_id")).thenReturn(14, 16)
        whenever(rows.getString("source_name")).thenReturn("android_sensor_rotation_vector", "android_sensor_light")
        whenever(rows.getInt("offset_seconds")).thenReturn(-18000)
        whenever(rows.getString("timezone")).thenReturn("America/Chicago")
        whenever(rows.getObject("burst_start", OffsetDateTime::class.java)).thenReturn(start, start.plusNanos(3000))
        whenever(rows.getObject("burst_end", OffsetDateTime::class.java)).thenReturn(start.plusNanos(4000), start.plusNanos(3000))
        whenever(rows.getObject("received_at", OffsetDateTime::class.java)).thenReturn(start.plusDays(1))
        whenever(rows.getObject("random_device_id", UUID::class.java)).thenReturn(device)
        whenever(rows.getString("participant_id")).thenReturn("P001")
        return rows
    }

    @Test fun cursorHasNoCurrentReadingBeforeFirstOrAfterLastRow() {
        val cursor = SensorReadingCursor(rows(), export)
        assertThrows(IllegalStateException::class.java) { cursor.current }
        val expected = export.readings(rows()).map { it.sampleId }.toList()
        val actual = buildList {
            while (cursor.next()) add(cursor.current.sampleId)
        }
        assertEquals(expected, actual)
        assertThrows(IllegalStateException::class.java) { cursor.current }
    }

    @Test fun directCursorAndParquetKeepRawAxisWordsAcrossGroups() {
        val cursor = SensorReadingCursor(rows(lastNaN = 0x7fc00123), export)
        check(cursor.next())
        val reading = checkNotNull(cursor.sensorReading())
        assertEquals(words.toList(), (0 until reading.axisCount).map(reading::axisBits))
        val pattern = buildList {
            add(reading)
            while (cursor.next()) add(cursor.current)
        }
        assertEquals(3, pattern.size)
        val buffer = ByteArrayOutputStream()
        writeSensorParquet(List(8193) { pattern[it % pattern.size] }.iterator(), buffer)
        verifyParquet(buffer.toByteArray(), "special")
        assertThrows(IOException::class.java) {
            writeSensorParquet(listOf(reading).iterator(), object : OutputStream() {
                override fun write(b: Int) = throw IOException("Download cancelled")
            })
        }
    }

    @Test fun mergesOverlapsByInstantThenUnsignedUuidAndRetainsCapturedPositions() {
        val readings = export.readings(rows()).toList()
        assertEquals(
            listOf("75f185e0-9225-3881-8d9b-3771a139bac2", original, "984f00e1-afe7-3503-a57d-045e72e93f0b"),
            readings.map { it.sampleId },
        )
        val fields = ResearchExportContracts.projection(ParticipantDataType.AndroidSensor).fields.map { it.name }
        for (typed in listOf(false, true)) {
            val first = readings.first().row(typed)
            assertEquals(fields, first.keys.toList())
            assertEquals("rotationVector", first["sensor_type"])
            assertEquals(OffsetDateTime.parse("2025-12-31T18:00:00.000001-06:00"), first["sample_timestamp"])
            assertEquals(OffsetDateTime.parse("2026-01-01T18:00:00-06:00"), first["uploaded_at"])
            assertEquals(-1, first["accuracy"])
            assertEquals(if (typed) NullNode.instance else "", readings.last().row(typed)["accuracy"])
            assertEquals(if (typed) NullNode.instance else "", readings[1].row(typed)["y"])
        }
        val last = readings.last()
        assertEquals(words.toList(), (0 until last.axisCount).map(last::axisBits))
        assertEquals("[-0.0, \"NaN\", \"Infinity\", \"-Infinity\", 0.00010]", last.row(false)["values"])
        assertEquals("[-0.0,\"NaN\",\"Infinity\",\"-Infinity\",1.0E-4]", last.row(true)["values"].toString())
        assertEquals(Int.MIN_VALUE, (last.row(true)["x"] as Float).toRawBits())
        assertEquals(Float.NaN, last.row(false)["y"])
        assertEquals(Float.POSITIVE_INFINITY, last.row(true)["z"])
        assertEquals(Float.NEGATIVE_INFINITY, last.row(true)["w"])
    }

    @Test fun serializesTheSameZoneAndJsonbNumbersAsLegacyDownloads() {
        val legacy = mock<ResultSet>()
        whenever(legacy.getString("timezone")).thenReturn("America/Chicago")
        whenever(legacy.getObject("sample_timestamp", OffsetDateTime::class.java)).thenReturn(start.plusNanos(3000))
        val zone = DataDownloadService.rowZone(legacy, listOf(PostgresColumns.SENSOR_TIMEZONE))
        val time = DataDownloadService.localizedTimestamp(legacy, PostgresColumns.SAMPLE_TIMESTAMP, zone)
        val mapper = ObjectMappers.getJsonMapper()
        val jsonb = "[10000000]"
        val raw = rows()
        raw.next()
        assertEquals(-18000, readSensorBurst(raw).start.offset.totalSeconds)
        val reading = export.readings(rows()).single { it.row(false)["sensor_type"] == "light" }
        assertEquals(jsonb, reading.row(false)["values"])
        assertEquals(mapper.writeValueAsString(mapper.readTree(jsonb)), mapper.writeValueAsString(reading.row(true)["values"]))
        for (typed in listOf(false, true)) {
            val rendered = reading.row(typed)["sample_timestamp"]
            assertEquals(time.toString(), rendered.toString())
            assertEquals(mapper.writeValueAsString(time), mapper.writeValueAsString(rendered))
        }
    }

    @Test fun bindsStudyWindowAndRequestedSensorNames() {
        val query = mock<PreparedStatement>()
        val end = start.plusSeconds(30)
        SensorBurstExport(study, setOf("P001"), start, end, setOf("rotationVector")).bind(query)
        verify(query).setObject(1, study)
        verify(query).setObject(2, start)
        verify(query).setObject(3, end)
        verify(query).setObject(4, start)
        verify(query).setObject(5, arrayOf("P001"))
        verify(query).setObject(6, arrayOf("android_sensor_rotation_vector"))
    }

    @Test fun publicIdsSurviveRebuiltInternalKeys() {
        fun ids(stream: Long, deviceId: Int): List<String> {
            val source = rows()
            whenever(source.getLong("stream_id")).thenReturn(stream)
            whenever(source.getInt("device_id")).thenReturn(deviceId)
            return export.readings(source).map { it.sampleId }.toList()
        }
        assertEquals(ids(1L, 7), ids(Long.MAX_VALUE, Int.MAX_VALUE))
        assertEquals(3, export.readings(rows(0L)).count())
    }

    @Test fun mapsTrimmedPositionsBeforeWindowFiltering() {
        val rows = rows(-1L, keys.joinToString(","))
        val ids = export.readings(rows).map { it.sampleId }.toList()
        assertEquals(listOf(keys[2].split(':')[1], original, keys[0].split(':')[1]), ids)
    }

    @Test fun rejectsMissingExtraDuplicateOrNoncanonicalHistoricalMappingsEvenOutsideWindow() {
        val valid = keys.joinToString(",")
        val invalid = listOf(
            null, "", keys.dropLast(1).joinToString(","), "$valid,8:$original:8",
            valid.replace("7:aaaa", "5:aaaa"), valid.replace("7:aaaa", "6:aaaa"),
            valid.replace("007:7", "005:7"), valid.replace("007:7", "007:5"),
            valid.replace("007:7", "007:0"), valid.replace("007:7", "007:07"),
            valid.replace("7:aaaa", "07:aaaa"), valid.uppercase(),
            valid.replace("000000000007", "7"), valid.replace("007:7", "007:"),
        )
        for (mapping in invalid) {
            assertThrows(IllegalArgumentException::class.java) {
                export.readings(rows(-1L, mapping)).toList()
            }
        }
        assertThrows(IllegalArgumentException::class.java) { export.readings(rows(0, valid)).toList() }
    }
}

/** Set STORAGE_PARQUET_PYTHON to the replay environment to independently decode the output. */
internal fun verifyParquet(bytes: ByteArray, mode: String) {
    assertEquals("PAR1", bytes.decodeToString(0, 4))
    assertEquals("PAR1", bytes.decodeToString(bytes.size - 4))
    val python = System.getenv("STORAGE_PARQUET_PYTHON") ?: return
    val process = ProcessBuilder(python, "-I", "src/test/docker/storage/check-sensor-parquet.py", mode)
        .redirectOutput(ProcessBuilder.Redirect.INHERIT).redirectError(ProcessBuilder.Redirect.INHERIT).start()
    process.outputStream.use { it.write(bytes) }
    if (!process.waitFor(60, java.util.concurrent.TimeUnit.SECONDS)) {
        process.destroyForcibly()
        error("PyArrow timed out reading $mode")
    }
    assertEquals(0, process.exitValue())
}
