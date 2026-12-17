package com.openlattice.chronicle.storage

import com.openlattice.chronicle.services.download.SensorBurstExport
import com.openlattice.chronicle.services.upload.UploadRowRejectedException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assume.assumeNotNull
import org.junit.Test
import java.io.File
import java.sql.Connection
import java.sql.DriverManager
import java.sql.Statement
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit.MICROS
import java.time.OffsetDateTime
import java.util.UUID

/** Compare the recorded device words with the application-role reads of a disposable encrypted fixture. */
class SensorDeviceReplayTest {
    @Test fun encryptedQueueToEncryptedArchive() {
        val path = System.getenv("SENSOR_DEVICE_PROOF")
        assumeNotNull(path)
        val proof = File(path)
        val original = proof.resolve("words-original.pb").readBytes()
        val replay = proof.resolve("words-replay.pb").readBytes()
        assertArrayEquals(original, replay)
        val words = proof.resolve("words-oracle.tsv").readLines().map { line ->
            line.split('\t').map { it.toUInt(16).toInt() }.also { assertEquals(3, it.size) }
        }
        assertEquals(501, words.size)
        val values = words.flatten().toSet()
        check(values.containsAll(listOf(Int.MIN_VALUE, 1, 0x7f800000, 0xff800000.toInt(), 0x15ae43fd, 0x95ae43fd.toInt())))
        check(values.count { it and Int.MAX_VALUE > 0x7f800000 } >= 2)
        val start = OffsetDateTime.parse("2026-09-24T10:00:00.001Z")
        fixture { db, sql, study, device ->
            fun write(capture: SensorCapture) = SensorBurstWriter(db).write(
                study, "fixture", device, listOf(capture.project(null)), 1, 3, 4L, original.size, original.size,
            )
            val capture = parseSensorUpload(original).single()
            assertEquals("android_sensor_accelerometer", capture.source.id)
            assertEquals(501, write(capture))
            assertEquals(0, write(parseSensorUpload(replay).single()))
            val burst = capture.burst
            for ((field, changed) in listOf(
                "payload" to burst.toBuilder().setValues(500, burst.getValues(500) xor 1),
                "timezone" to burst.toBuilder().setTimezone("Europe/Paris"),
            )) {
                val error = assertThrows(UploadRowRejectedException::class.java) {
                    write(SensorCapture(changed.build()))
                }
                assertEquals(field, error.rejectedRows.single().field)
            }
            fun count(query: String) = sql.executeQuery(query).use { check(it.next()); it.getInt(1) }
            assertEquals(1, count("SELECT count(*) FROM android_sensor_bursts WHERE quality_flags & 1 = 1"))
            assertEquals(1, count("SELECT sum(non_finite_count) FROM stream_days"))
            assertEquals(1, count("SELECT sum(records_duplicate) FROM uploads"))
            val export = SensorBurstExport(study, setOf("fixture"), start, start.plusSeconds(6), null)
            db.prepareStatement(export.sql).use { query ->
                export.bind(query)
                query.executeQuery().use { rows ->
                    val readings = export.readings(rows).toList()
                    assertEquals(words.size, readings.size)
                    readings.forEachIndexed { i, row ->
                        assertEquals(start.toInstant().plusMillis(10L * i), row.instant)
                        assertEquals("reading $i", words[i], (0 until row.axisCount).map(row::axisBits))
                    }
                }
            }
        }
    }

    @Test fun hourOfSensorCallbacks() {
        val path = System.getenv("SENSOR_HOUR_PROOF")
        assumeNotNull(path)
        val proof = File(path)
        val index = proof.resolve("index.tsv").readLines()
        assertEquals("file\tsource_id\tcapture_seq\tutc_start\treadings\tvalue_count", index.first())
        var first = Instant.MAX
        var last = Instant.MIN
        val totals = mutableMapOf<Int, Int>()
        fixture { db, _, study, device ->
            val writer = SensorBurstWriter(db)
            db.prepareStatement("""
                SELECT b.*, s.device_id, s.source_id, z.name AS timezone
                FROM android_sensor_bursts b JOIN streams s USING (stream_id)
                JOIN time_zones z USING (zone_id)
                WHERE s.source_id = ? AND b.capture_seq = ?
            """).use { query ->
                index.drop(1).forEachIndexed { i, line ->
                    val fields = line.split('\t')
                    val stem = (i + 1).toString().padStart(6, '0')
                    assertEquals("$stem.pb", fields[0])
                    val source = fields[1].toInt()
                    val sequence = fields[2].toLong()
                    val start = Instant.parse(fields[3])
                    val size = fields[4].toInt()
                    val width = fields[5].toInt()
                    assertEquals(when (source) { 9 -> 3; 16 -> 1; else -> error("Unexpected sensor") }, width)
                    val body = proof.resolve("$stem.pb").readBytes()
                    val capture = parseSensorUpload(body).single()
                    assertEquals(sequence, capture.burst.captureSeq)
                    assertEquals(source, capture.burst.sourceValue)
                    val batch = listOf(capture.project(null))
                    assertEquals(size, writer.write(study, "fixture", device, batch, 1, 3, 4L, body.size, body.size))
                    query.setInt(1, source)
                    query.setLong(2, sequence)
                    val stored = query.executeQuery().use { rows ->
                        check(rows.next())
                        readSensorBurst(rows).also { check(!rows.next()) }
                    }
                    assertEquals(width, stored.samples.axes.size)
                    assertEquals(size, stored.samples.offsetsUs.size)
                    val oracle = proof.resolve("$stem.tsv").readLines()
                    assertEquals(size, oracle.size)
                    oracle.forEachIndexed { position, row ->
                        val cells = row.split('\t')
                        assertEquals(width + 1, cells.size)
                        val instant = start.plusNanos(cells.last().toLong())
                        check(instant.truncatedTo(MICROS) == stored.timestamp(position).toInstant())
                        assertEquals(position, stored.position(position))
                        repeat(width) { axis ->
                            check(cells[axis].toUInt(16).toInt() == stored.samples.axes[axis][position]) {
                                "Changed bits at burst $stem, reading $position, axis $axis"
                            }
                        }
                        if (source == 9) {
                            first = minOf(first, instant)
                            last = maxOf(last, instant)
                        }
                    }
                    totals[source] = (totals[source] ?: 0) + size
                }
            }
        }
        check(totals.getValue(16) > 0 && totals.getValue(9) > 0)
        val seconds = Duration.between(first, last).seconds
        check(seconds >= 3600)
        println("Verified ${index.size - 1} bursts over $seconds seconds, reading counts $totals")
    }

    private fun fixture(block: (Connection, Statement, UUID, UUID) -> Unit) {
        val port = System.getenv("SENSOR_FIXTURE_PORT").toInt()
        val url = "jdbc:postgresql://127.0.0.1:$port/chronicle?socketTimeout=30"
        val study = UUID.randomUUID()
        val device = UUID.randomUUID()
        DriverManager.getConnection(url, "chronicle", System.getenv("SENSOR_FIXTURE_PASSWORD")).use { db ->
            db.autoCommit = false
            db.createStatement().use { sql ->
                sql.execute("""
                    SET LOCAL app.authorized_studies = '$study';
                    INSERT INTO studies (study_id, settings) VALUES ('$study',
                        '{"DataCollection":{"android":{"sources":{"android_sensor_accelerometer":{"enabled":true},"android_sensor_light":{"enabled":true}}}}}');
                    INSERT INTO study_participants VALUES ('$study', 'fixture');
                    INSERT INTO devices (study_id, participant_id, random_device_id) VALUES ('$study', 'fixture', '$device');
                    SELECT chronicle_sensor_partitions_ensure(study_key) FROM studies WHERE study_id = '$study';
                    SET LOCAL ROLE chronicle_app
                """)
                block(db, sql, study, device)
                sql.execute("RESET ROLE")
                sql.executeQuery("SELECT bool_and(pg_tde_is_encrypted(tableoid)) FROM android_sensor_bursts").use {
                    check(it.next() && it.getBoolean(1))
                }
            }
            db.rollback()
        }
    }
}
