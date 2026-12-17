package com.openlattice.chronicle.services.upload

import com.geekbeast.mappers.mappers.ObjectMappers
import com.openlattice.chronicle.collection.BatterySample
import com.openlattice.chronicle.services.studies.CollectionUploadRequest
import com.zaxxer.hikari.HikariDataSource
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeNotNull
import org.junit.Test
import java.io.File
import java.sql.Connection
import java.sql.DriverManager
import java.sql.Statement
import java.util.UUID
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** run-fresh.sh. Two independent writer pools share the database, with four sessions each. */
class FreshConcurrentReplayTest {
    private val study = UUID.randomUUID()
    private val phone = UUID.randomUUID()
    private val request = CollectionUploadRequest(study, "fixture", phone, 1, 1)
    private val requests = 1_000

    @Test fun onlyUploadIdsAdvanceOnSecondConcurrentReplay() {
        val port = System.getenv("STORAGE_FRESH_PORT")
        assumeNotNull(port)
        val url = "jdbc:postgresql://127.0.0.1:${port.toInt()}/chronicle_fresh"
        val password = System.getenv("POSTGRES_PASSWORD")
        fun writer() = HikariDataSource().apply {
            jdbcUrl = url
            username = "fresh_owner"
            this.password = password
            maximumPoolSize = 4
            connectionTimeout = 120_000
            connectionInitSql = "SET ROLE chronicle_app; SET app.authorized_studies = '$study'; SET app.is_admin = false"
        }
        val body = File("../chronicle-models/fixtures/payloads/battery-telemetry/valid.json").readBytes()
        val samples = ObjectMappers.newJsonMapper().readValue(body, Array<BatterySample>::class.java).toList()
        fun submit(peer: Connection) {
            peer.autoCommit = false
            val ingest = StorageIngest(peer, request, body.size, body.size)
            assertEquals(samples.size, ingest.batterySample(samples))
            peer.commit()
        }
        fun replay(first: HikariDataSource, second: HikariDataSource) {
            val start = CyclicBarrier(requests)
            Executors.newVirtualThreadPerTaskExecutor().use { pool ->
                val calls = List(requests) { index ->
                    pool.submit {
                        start.await(30, TimeUnit.SECONDS)
                        val writer = if (index % 2 == 0) first else second
                        writer.connection.use(::submit)
                    }
                }
                calls.forEach { it.get(180, TimeUnit.SECONDS) }
            }
        }
        DriverManager.getConnection(url, "fresh_owner", password).use { db ->
            db.createStatement().use { sql ->
                sql.execute("""
                    INSERT INTO studies (study_id, title) VALUES ('$study', 'Concurrent replay');
                    WITH candidate AS (INSERT INTO candidates(candidate_id) VALUES (gen_random_uuid()) RETURNING candidate_id)
                    INSERT INTO study_participants(study_id,participant_id,candidate_id,participation_status)
                    SELECT '$study','fixture',candidate_id,'ENROLLED' FROM candidate;
                    INSERT INTO devices(study_id,participant_id,random_device_id,device_type,source_device)
                    VALUES ('$study','fixture','$phone','Android','{}');
                """)
                writer().use { first -> writer().use { second ->
                    replay(first, second)
                    // Each retry creates an upload receipt. Every other sequence must stay still.
                    fun checkReplay(batch: () -> Unit) {
                        val expected = sequences(sql).toMutableMap()
                        val uploads = "uploads_upload_id_seq"
                        expected[uploads] = checkNotNull(expected[uploads]) + requests
                        batch()
                        assertEquals(expected, sequences(sql))
                    }
                    checkReplay { first.connection.use { peer -> repeat(requests) { submit(peer) } } }
                    checkReplay { replay(first, second) }
                    sql.executeQuery("""
                        SELECT count(*), sum(records_stored), sum(records_duplicate),
                            (SELECT count(*) FROM android_battery_readings JOIN streams USING(stream_id) WHERE study_id = '$study')
                        FROM uploads JOIN devices USING(device_id) WHERE study_id = '$study' AND family = 5
                    """).use { rows ->
                        check(rows.next())
                        assertEquals(3 * requests, rows.getInt(1))
                        assertEquals(samples.size, rows.getInt(2))
                        assertEquals((3 * requests - 1) * samples.size, rows.getInt(3))
                        assertEquals(samples.size, rows.getInt(4))
                    }
                } }
            }
        }
    }

    private fun sequences(sql: Statement) =
        sql.executeQuery("SELECT sequencename, last_value FROM pg_sequences WHERE schemaname = 'public'").use { rows ->
            buildMap { while (rows.next()) put(rows.getString(1), rows.getObject(2, Long::class.javaObjectType)) }
        }
}
