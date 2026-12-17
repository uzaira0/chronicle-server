package com.openlattice.chronicle.storage

import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.sensor.SensorSource
import com.openlattice.chronicle.services.download.SensorBurstExport
import com.openlattice.chronicle.services.upload.UploadRowRejectedException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assume.assumeNotNull
import org.junit.Test
import java.sql.DriverManager
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Use the isolated storage fixture after control.sql and the V/R scripts, before verify.sql. */
class SensorBurstWriterTest {
    @Test fun writesOnceAcrossWorkersAndWeeks() {
        val port = System.getenv("SENSOR_FIXTURE_PORT")
        assumeNotNull(port)
        val url = "jdbc:postgresql://127.0.0.1:${port.toInt()}/chronicle?socketTimeout=15"
        fun open() = DriverManager.getConnection(url, "chronicle", System.getenv("SENSOR_FIXTURE_PASSWORD"))
        val study = UUID.randomUUID()
        val device = UUID.randomUUID()
        open().use { admin ->
            admin.createStatement().use { sql ->
                sql.execute("""INSERT INTO studies (study_id, settings) VALUES ('$study',
                    '{"DataCollection":{"android":{"sources":{"android_sensor_rotation_vector":{"enabled":true}}}}}')""")
                sql.execute("INSERT INTO study_participants VALUES ('$study', 'fixture')")
                sql.execute("INSERT INTO devices (study_id, participant_id, random_device_id) VALUES ('$study', 'fixture', '$device')")
                fun write(vararg rows: SensorProjection) = open().use { connection ->
                    connection.withTransaction {
                        connection.createStatement().use {
                            it.execute("SET LOCAL ROLE chronicle_app")
                            it.execute("SET LOCAL app.authorized_studies = '$study'")
                        }
                        val count = SensorBurstWriter(connection) { row ->
                            if (row.capture.burst.captureSeq != 8L) row.compress()
                            else SensorBurstCodec.compress(row.offsets, row.axes, row.accuracy) { bytes, width ->
                                if (width == 0) SensorBurstCodec.compressFrame(bytes, width) else null
                            }
                        }.write(
                            study, "fixture", device, rows.toList(), rows.size, 1, 1L, 250, 100,
                        )
                        connection.commit()
                        count
                    }
                }
                val cutoff = Instant.ofEpochSecond(0, 1000)
                val row = SensorCapture(sensorBurst().build()).project(cutoff)
                assertThrows(MissingSensorWeek::class.java) { write(row) }
                fun scalar(query: String) = sql.executeQuery(query).use { it.next(); it.getInt(1) }
                assertEquals(0, scalar("SELECT count(*) FROM uploads"))
                sql.execute("SET app.authorized_studies = '$study'")
                sql.execute("SELECT chronicle_sensor_partitions_ensure(study_key) FROM studies WHERE study_id = '$study'")
                val barrier = CyclicBarrier(2)
                Executors.newFixedThreadPool(2).use { pool ->
                    val workers = List(2) { pool.submit<Int> { barrier.await(10, TimeUnit.SECONDS); write(row) } }
                    assertEquals(listOf(0, 1), workers.map { it.get(20, TimeUnit.SECONDS) }.sorted())
                }
                sql.execute("UPDATE android_sensor_bursts SET received_at = received_at + interval '7 days'")
                assertEquals(0, write(SensorCapture(sensorBurst().setValues(0, 4).build()).project(cutoff)))
                val sibling = SensorCapture(sensorBurst().setCaptureSeq(8).build()).project(null)
                val other = SensorCapture(sensorBurst().setSource(SensorSource.ANDROID_SENSOR_ACCELEROMETER).build()).project(null)
                assertEquals(6, write(sibling, other))
                assertEquals(1, scalar("SELECT count(*) FROM android_sensor_bursts WHERE codec = 2 AND capture_seq = 8"))
                assertEquals(2, scalar("SELECT count(*) FROM android_sensor_bursts WHERE codec = 1"))
                assertEquals(0, write(sibling, other))
                for ((field, changed) in listOf(
                    "payload" to sensorBurst().setValues(13, 0x7f800002),
                    "timezone" to sensorBurst().setTimezone("UTC"),
                    "offset_seconds" to sensorBurst().setOffsetSeconds(60),
                    "build" to sensorBurst().apply { buildBuilder.version = "2" },
                    "burst_start" to sensorBurst().apply { burstStartBuilder.seconds = 1 },
                )) {
                    val error = assertThrows(UploadRowRejectedException::class.java) {
                        write(SensorCapture(changed.build()).project(cutoff))
                    }
                    assertEquals(field, error.rejectedRows.single().field)
                }
                assertEquals(3, scalar("SELECT count(*) FROM android_sensor_bursts"))
                assertEquals(2, scalar("SELECT count(DISTINCT tableoid) FROM android_sensor_bursts"))
                assertEquals(5, scalar("SELECT count(*) FROM uploads"))
                assertEquals(4, scalar("SELECT sum(records_duplicate) FROM uploads"))

                // Read both codecs as the app, including the retained positions of the first burst.
                val start = Instant.EPOCH.atOffset(ZoneOffset.UTC)
                val sensor = requireNotNull(AndroidCollectionSource.SENSOR_ROTATION_VECTOR.sensorType)
                val export = SensorBurstExport(study, setOf("fixture"), start, start.plusSeconds(1), setOf(sensor.name))
                sql.execute("SET ROLE chronicle_app")
                admin.prepareStatement(export.sql).use { query ->
                    export.bind(query)
                    query.executeQuery().use { rows ->
                        val readings = export.readings(rows).toList()
                        // Only position 1 survives the cutoff in sequence 7. Sequence 8 retains all three.
                        assertEquals(4, readings.size)
                        assertEquals(4, readings.map { it.sampleId }.distinct().size)
                        assertEquals(listOf(1, 2, 2, 3), readings.map { it.axisBits(0) }.sorted())
                        assertEquals(2, readings.count { it.axisBits(3) == Int.MIN_VALUE })
                        assertEquals(2, readings.count { it.axisBits(4) == 0x7f800001 })
                        assertEquals(readings.sortedWith(compareBy({ it.instant }, { it.sampleId })), readings)
                    }
                }
            }
        }
    }
}
