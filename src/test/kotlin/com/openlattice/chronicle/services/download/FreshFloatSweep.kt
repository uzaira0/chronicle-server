package com.openlattice.chronicle.services.download

import com.openlattice.chronicle.sensor.SensorBuild
import com.openlattice.chronicle.sensor.SensorBurst
import com.openlattice.chronicle.sensor.SensorSource
import com.openlattice.chronicle.sensor.SensorTime
import com.openlattice.chronicle.sensor.SensorUpload
import com.openlattice.chronicle.services.studies.CollectionUploadRequest
import com.openlattice.chronicle.storage.SensorBurstWriter
import com.openlattice.chronicle.storage.StorageLayout
import com.openlattice.chronicle.storage.StorageResolver
import com.openlattice.chronicle.storage.parseSensorUpload
import com.zaxxer.hikari.HikariDataSource
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.time.OffsetDateTime
import java.util.UUID

/** Only invoked by src/test/docker/storage/fresh-float-sweep.py inside run-fresh.sh. */
internal object FreshFloatSweep {
    private const val AXES = 16
    private const val READINGS = 16384
    private const val BURSTS = 16
    private val study = UUID.fromString("62292091-471a-4216-9784-d9b88a260eb1")
    private val device = UUID.fromString("3a9278de-e9cb-4ab9-936c-7f8147f65b25")
    private val origin = OffsetDateTime.parse("2026-01-01T00:00:00Z")
    private val edges = intArrayOf(
        0, Int.MIN_VALUE, 1, Int.MIN_VALUE + 1, 0x007fffff, 0x00800000, 0x7f7fffff, 0xff7fffff.toInt(),
        0x7f800000, 0xff800000.toInt(), 0x7f800001, 0xff800001.toInt(), 0x7fc00000, 0xffc12345.toInt(), -1, 0x3f800000,
    )

    @JvmStatic fun main(args: Array<String>) {
        val writing = args[0] == "write"
        require(writing || args[0] == "export")
        val shards = args.drop(1).map(String::toInt)
        require(shards == listOf(-1) || shards.isNotEmpty() && shards.all { it in 0..1023 })
        val port = System.getenv("STORAGE_FRESH_PORT").toInt()
        val database = if (writing) "chronicle_fresh" else "float_restored"
        HikariDataSource().use { pool ->
            pool.jdbcUrl = "jdbc:postgresql://127.0.0.1:$port/$database"
            pool.username = "fresh_owner"
            pool.password = System.getenv("POSTGRES_PASSWORD")
            pool.maximumPoolSize = 1
            pool.isAutoCommit = false
            if (writing) writeShards(pool, shards) else exportShards(pool, shards)
        }
    }

    private fun writeShards(pool: HikariDataSource, shards: List<Int>) {
        pool.connection.use { db ->
            check(StorageLayout.isModern(db))
            seed(db)
            for (shard in shards) {
                write(db, shard)
                db.commit()
            }
        }
    }

    private fun exportShards(pool: HikariDataSource, shards: List<Int>) {
        pool.connectionInitSql = "SET ROLE chronicle_app; SET app.authorized_studies='$study'"
        val resolver = mock<StorageResolver>()
        whenever(resolver.getPlatformStorage()).thenReturn(pool)
        val downloads = DataDownloadService(resolver)
        for (shard in shards) export(downloads, shard)
    }

    private fun seed(db: Connection) {
        db.createStatement().use { sql ->
            sql.execute("""
                INSERT INTO studies(study_id,title,settings) VALUES ('$study','Float sweep',
                    '{"DataCollection":{"settingsVersion":1,"android":{"sources":{"android_sensor_rotation_vector":{"enabled":true}}}}}');
                WITH candidate AS (INSERT INTO candidates(candidate_id) VALUES (gen_random_uuid()) RETURNING candidate_id)
                INSERT INTO study_participants(study_id,participant_id,candidate_id,participation_status)
                SELECT '$study','fixture',candidate_id,'ENROLLED' FROM candidate;
                INSERT INTO devices(study_id,participant_id,random_device_id,device_type,source_device)
                VALUES ('$study','fixture','$device','Android','{}');
                SET app.authorized_studies='$study';
                SELECT chronicle_sensor_partitions_ensure(study_key) FROM studies WHERE study_id='$study';
                SET ROLE chronicle_app;
            """)
        }
    }

    private fun write(db: Connection, shard: Int) {
        val upload = SensorUpload.newBuilder()
        repeat(if (shard < 0) 1 else BURSTS) { burst ->
            val seq = maxOf(shard, 0) * BURSTS + burst
            val row = SensorBurst.newBuilder().setCaptureSeq(seq.toLong())
                .setSource(SensorSource.ANDROID_SENSOR_ROTATION_VECTOR)
                .setBurstStart(SensorTime.newBuilder().setSeconds(origin.toEpochSecond() + seq).setNanos(0))
                .setBuild(SensorBuild.newBuilder().setDistribution("fixture").setVersion("1").setBuildNumber("1"))
                .setTimezone("UTC").setOffsetSeconds(0).setValueCount(AXES)
            repeat(READINGS) { row.addDeltaNs(it * 1000L).addAccuracy(3) }
            // Protobuf planes are axis-major. The exported list concatenates the rows in unsigned order.
            repeat(AXES) { axis ->
                repeat(READINGS) { index ->
                    row.addValues(if (shard < 0) edges[(axis + index) % AXES] else (seq * READINGS + index) * AXES + axis)
                }
            }
            upload.addBursts(row)
        }
        val body = upload.build().toByteArray()
        val rows = parseSensorUpload(body).map { it.project(null) }
        val request = CollectionUploadRequest(study, "fixture", device, 1, 1)
        val written = SensorBurstWriter(db).write(request, rows, rows.size, 1, body.size, body.size)
        check(written == rows.size * READINGS)
    }

    private fun export(service: DataDownloadService, shard: Int) {
        val start = origin.plusSeconds(maxOf(shard, 0).toLong() * BURSTS)
        val file = Path.of(System.getenv("SWEEP_WORK"), "readings.parquet")
        Files.newOutputStream(file).use { output ->
            service.downloadSensorParquet(study, setOf("fixture"), start, start.plusSeconds(BURSTS.toLong()), null) { output }
        }
        val reader = ProcessBuilder(System.getenv("SWEEP_PYTHON"), "-I", "src/test/docker/storage/fresh-float-sweep.py",
            "verify", shard.toString()).inheritIO().start()
        check(reader.waitFor() == 0) { "Independent reader rejected shard $shard" }
    }
}
