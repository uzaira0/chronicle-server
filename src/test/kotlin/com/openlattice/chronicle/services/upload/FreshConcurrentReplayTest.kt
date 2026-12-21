package com.openlattice.chronicle.services.upload

import com.openlattice.chronicle.testing.executeFixture
import com.geekbeast.mappers.mappers.ObjectMappers
import com.openlattice.chronicle.android.AndroidSensorSample
import com.openlattice.chronicle.android.AndroidSensorType
import com.openlattice.chronicle.collection.BatterySample
import com.openlattice.chronicle.controllers.TestSecurityUtils
import com.openlattice.chronicle.data.ParticipationStatus
import com.openlattice.chronicle.services.delete.fixtureStudyService
import com.openlattice.chronicle.services.enrollment.EnrollmentAttemptEndedException
import com.openlattice.chronicle.services.enrollment.EnrollmentService
import com.openlattice.chronicle.services.studies.CollectionUploadRequest
import com.openlattice.chronicle.services.studies.StudyLimitsService
import com.openlattice.chronicle.storage.MissingSensorWeek
import com.openlattice.chronicle.storage.ParticipantCollectionGate
import com.openlattice.chronicle.storage.ParticipantHistoryRepository
import com.openlattice.chronicle.storage.PinnedPlatformConnection
import com.openlattice.chronicle.storage.StorageResolver
import com.openlattice.chronicle.study.DeviceSharingAnswer
import com.openlattice.chronicle.study.SilenceFormAnswer
import com.openlattice.chronicle.study.SilenceReason
import com.openlattice.chronicle.study.StudyLimits
import com.zaxxer.hikari.HikariDataSource
import java.io.File
import java.sql.Connection
import java.sql.DriverManager
import java.sql.Statement
import java.time.OffsetDateTime
import java.util.UUID
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assume.assumeNotNull
import org.junit.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.springframework.web.server.ResponseStatusException

/** run-fresh.sh. Two independent writer pools share the database, with four sessions each. */
class FreshConcurrentReplayTest {
    private val study = UUID.randomUUID()
    private val phone = UUID.randomUUID()
    private val request = CollectionUploadRequest(study, "fixture", phone, 1, 1)
    private val requests = 1_000

    @Test fun firstSensorUploadsAcrossStudies() {
        val port = System.getenv("STORAGE_FRESH_PORT")
        assumeNotNull(port)
        fun connect() = DriverManager.getConnection("jdbc:postgresql://127.0.0.1:${port.toInt()}/chronicle_fresh",
            "fresh_owner", System.getenv("POSTGRES_PASSWORD"))
        val sample = AndroidSensorSample(UUID.randomUUID(), AndroidSensorType.accelerometer,
            OffsetDateTime.now(), "UTC", x = 1f, values = listOf(1f))
        val other = CollectionUploadRequest(UUID.randomUUID(), "fixture", UUID.randomUUID(), 1, 1)
        connect().use { first -> connect().use { second ->
            val a = first.startFirstSensor(request, sample)
            val b = second.startFirstSensor(other, sample)
            first.prepareSensorWeek(a)
            first.commit()
            retryWhileSecondStudyAttaches(first, second, b, sample)
            assertEquals(1, StorageIngest(second, other, 100, 80).sensorSamples(listOf(sample), 1))
            second.commit()
            for (peer in listOf(first, second)) assertEquals(1, peer.scalar("SELECT count(*) FROM android_sensor_bursts"))
        } }
    }

    private fun Connection.scalar(query: String) = createStatement().use { sql ->
        sql.executeQuery(query).use { check(it.next()); it.getInt(1) }
    }

    private fun Connection.startFirstSensor(upload: CollectionUploadRequest, sample: AndroidSensorSample): Int {
        val id = upload.studyId
        createStatement().use { sql ->
            sql.execute("""
                INSERT INTO studies(study_id, title, settings) VALUES ('$id', 'First sensor',
                    '{"DataCollection":{"settingsVersion":1,"android":{"sources":{"android_sensor_accelerometer":{"enabled":true}}}}}');
                WITH candidate AS (INSERT INTO candidates(candidate_id) VALUES (gen_random_uuid()) RETURNING candidate_id)
                INSERT INTO study_participants(study_id,participant_id,candidate_id,participation_status)
                SELECT '$id','fixture',candidate_id,'ENROLLED' FROM candidate;
                INSERT INTO devices(study_id,participant_id,random_device_id,device_type,source_device)
                VALUES ('$id','fixture','${upload.randomDeviceId}','Android','{}');
                SET ROLE chronicle_app; SET app.authorized_studies = '$id'; SET app.is_admin = false
            """)
        }
        autoCommit = false
        val missing = assertThrows(MissingSensorWeek::class.java) {
            StorageIngest(this, upload, 100, 80).sensorSamples(listOf(sample), 1)
        }
        rollback()
        return missing.studyKey
    }

    private fun retryWhileSecondStudyAttaches(first: Connection, second: Connection, secondKey: Int, sample: AndroidSensorSample) {
        val pid = second.scalar("SELECT pg_backend_pid()")
        val retry = StorageIngest(first, request, 100, 80)
        retry.stream("android_sensor_accelerometer")
        // Pause the retry between streams and builds until the second study tries to attach.
        Executors.newSingleThreadExecutor().use { pool ->
            val attach = pool.submit {
                second.prepareSensorWeek(secondKey)
                second.commit()
            }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (first.scalar("SELECT (pg_backend_pid() = ANY(pg_blocking_pids($pid)))::int") == 0) {
                check(System.nanoTime() < deadline && !attach.isDone)
                Thread.sleep(5)
            }
            assertEquals(1, retry.sensorSamples(listOf(sample), 1))
            first.commit()
            attach.get(5, TimeUnit.SECONDS)
        }
    }

    @Test fun concurrentEnrollmentsCannotBothTakeTheLastPlace() = withWriters { sql, first, second ->
        sql.execute("""
            INSERT INTO study_limits(study_id, data_retention, participant_limit) VALUES ('$study', '{}', 2);
            WITH candidate AS (INSERT INTO candidates(candidate_id) VALUES (gen_random_uuid()) RETURNING candidate_id)
            INSERT INTO study_participants(study_id,participant_id,candidate_id,participation_status)
            SELECT '$study','winner',candidate_id,'ENROLLED' FROM candidate;
        """)
        first.connection.use { winner -> second.connection.use { waiting ->
            winner.autoCommit = false
            waiting.autoCommit = false
            waiting.createStatement().use { it.execute("SET LOCAL lock_timeout = '10s'") }
            val pid = waiting.scalar("SELECT pg_backend_pid()")
            EnrollmentService.requireParticipantLimit(winner, study, "winner")
            Executors.newSingleThreadExecutor().use { pool ->
                val attempt = pool.submit {
                    assertThrows(EnrollmentAttemptEndedException::class.java) {
                        EnrollmentService.requireParticipantLimit(waiting, study, "waiting")
                    }
                }
                waitForLock(winner, pid, attempt)
                winner.createStatement().use {
                    it.execute("""
                        INSERT INTO devices(study_id,participant_id,random_device_id,device_type,source_device)
                        VALUES ('$study','winner',gen_random_uuid(),'Android','{}')
                    """)
                }
                winner.commit()
                attempt.get(10, TimeUnit.SECONDS)
            }
        } }
    }

    @Test fun retainedDevicesRequireAPlaceBeforeReactivation() = withWriters { sql, first, _ ->
        sql.execute("""
            INSERT INTO study_limits(study_id, data_retention, participant_limit) VALUES ('$study', '{}', 1);
            WITH candidate AS (INSERT INTO candidates(candidate_id) VALUES (gen_random_uuid()) RETURNING candidate_id)
            INSERT INTO study_participants(study_id,participant_id,candidate_id,participation_status)
            SELECT '$study','returning',candidate_id,'NOT_ENROLLED' FROM candidate;
            INSERT INTO devices(study_id,participant_id,random_device_id,device_type,source_device)
            VALUES ('$study','returning',gen_random_uuid(),'Android','{}')
        """)
        val storage = mock<StorageResolver>()
        whenever(storage.getPlatformStorage()).thenReturn(first)
        val service = fixtureStudyService(storage, mock())
        assertThrows(EnrollmentAttemptEndedException::class.java) {
            EnrollmentService.requireParticipantLimit(sql.connection, study, "returning")
        }
        for (status in listOf(ParticipationStatus.ENROLLED, ParticipationStatus.PAUSED, ParticipationStatus.COLLECTION_COMPLETED)) {
            val denied = assertThrows(ResponseStatusException::class.java) {
                service.updateParticipationStatus(study, "returning", status, 0)
            }
            assertEquals(409, denied.statusCode.value())
        }
        sql.execute("UPDATE study_limits SET participant_limit=2 WHERE study_id='$study'")
        TestSecurityUtils.setupSecurityContext()
        try {
            assertEquals(true, service.updateParticipationStatus(study, "returning", ParticipationStatus.ENROLLED, 0))
        } finally {
            TestSecurityUtils.clearSecurityContext()
        }
    }

    @Test fun settingACapWaitsForEnrollmentEvenWithoutExistingLimits() = withWriters { sql, first, second ->
        val member = mock<com.hazelcast.core.HazelcastInstance>()
        whenever(member.getMap<UUID, StudyLimits>("STUDY_LIMITS")).thenReturn(mock())
        val service = StudyLimitsService(mock(), member)
        first.connection.use { enrolling -> second.connection.use { editing ->
            enrolling.autoCommit = false
            editing.autoCommit = false
            editing.createStatement().use { it.execute("SET LOCAL lock_timeout = '10s'") }
            val pid = editing.scalar("SELECT pg_backend_pid()")
            ParticipantCollectionGate(enrolling).requireActive(study)
            Executors.newSingleThreadExecutor().use { pool ->
                val edit = pool.submit<Int> {
                    assertThrows(ResponseStatusException::class.java) {
                        service.setStudyLimits(editing, study, StudyLimits(participantLimit = 1))
                    }.statusCode.value()
                }
                waitForLock(enrolling, pid, edit)
                enrolling.createStatement().use {
                    it.execute("""
                        WITH candidate AS (INSERT INTO candidates(candidate_id) VALUES (gen_random_uuid()) RETURNING candidate_id)
                        INSERT INTO study_participants(study_id,participant_id,candidate_id,participation_status)
                        SELECT '$study','second',candidate_id,'ENROLLED' FROM candidate;
                        INSERT INTO devices(study_id,participant_id,random_device_id,device_type,source_device)
                        VALUES ('$study','second',gen_random_uuid(),'Android','{}')
                    """)
                }
                enrolling.commit()
                assertEquals(409, edit.get(10, TimeUnit.SECONDS))
            }
        } }
        assertEquals(0, sql.connection.scalar("SELECT count(*) FROM study_limits WHERE study_id='$study'"))
    }

    @Test fun clearingACapWithoutAPreconditionLocksTheStudyBeforeTheLimits() = withWriters { sql, first, second ->
        sql.execute("INSERT INTO study_limits(study_id,data_retention,participant_limit) VALUES ('$study','{}',2)")
        val storage = mock<StorageResolver>()
        whenever(storage.getPlatformStorage()).thenReturn(second)
        val member = mock<com.hazelcast.core.HazelcastInstance>()
        whenever(member.getMap<UUID, StudyLimits>("STUDY_LIMITS")).thenReturn(mock())
        val limits = StudyLimitsService(storage, member)
        val studies = fixtureStudyService(storage, mock())
        first.connection.use { enrolling -> second.connection.use { editing ->
            enrolling.autoCommit = false
            editing.autoCommit = false
            editing.createStatement().use { it.execute("SET LOCAL lock_timeout = '10s'") }
            val pid = editing.scalar("SELECT pg_backend_pid()")
            ParticipantCollectionGate(enrolling).requireActive(study)
            Executors.newSingleThreadExecutor().use { pool ->
                val edit = pool.submit {
                    PinnedPlatformConnection.committing(second, editing) {
                        limits.setStudyLimits(editing, study, StudyLimits(participantLimit = null))
                        studies.bumpStudySettingsRevision(editing, study)
                    }
                }
                try {
                    waitForLock(enrolling, pid, edit)
                    // A waiting edit must leave the limits row free for the enrollment holding the study lock.
                    assertEquals(2, enrolling.scalar("SELECT participant_limit FROM study_limits WHERE study_id='$study' FOR UPDATE NOWAIT"))
                } finally {
                    enrolling.rollback()
                }
                edit.get(10, TimeUnit.SECONDS)
            }
        } }
        assertEquals(1, sql.connection.scalar("SELECT count(*) FROM study_limits WHERE study_id='$study' AND participant_limit IS NULL"))
    }

    private fun waitForLock(owner: Connection, pid: Int, attempt: Future<*>) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (owner.scalar("SELECT (pg_backend_pid() = ANY(pg_blocking_pids($pid)))::int") == 0) {
            check(System.nanoTime() < deadline && !attempt.isDone)
            Thread.sleep(5)
        }
    }

    @Test fun concurrentAnswerRetriesWriteOneHistoryRowEach() = withWriters { sql, first, second ->
        val at = OffsetDateTime.now()
        val form = SilenceFormAnswer("retry", at.minusDays(1), at, SilenceReason.PHONE_OFF)
        val start = CyclicBarrier(2)
        Executors.newVirtualThreadPerTaskExecutor().use { pool ->
            val calls = listOf(first, second).map { writer ->
                pool.submit {
                    writer.connection.use { db ->
                        db.autoCommit = false
                        val history = ParticipantHistoryRepository(db)
                        start.await(30, TimeUnit.SECONDS)
                        history.recordSilenceForm(study, "fixture", phone, form)
                        history.recordDeviceSharing(study, "fixture", phone, DeviceSharingAnswer(true, at))
                        db.commit()
                    }
                }
            }
            calls.forEach { it.get(30, TimeUnit.SECONDS) }
        }
        for (kind in listOf("SILENCE_FORM", "SHARED_DEVICE")) {
            assertEquals(1, sql.connection.scalar("SELECT count(*) FROM participant_history WHERE study_id='$study' AND event_kind='$kind'"))
        }
    }

    @Test fun onlyUploadIdsAdvanceOnSecondConcurrentReplay() = withWriters { sql, first, second ->
        val body = File("../chronicle-models/fixtures/payloads/battery-telemetry/valid.json").readBytes()
        val samples = ObjectMappers.newJsonMapper().readValue(body, Array<BatterySample>::class.java).toList()
        replayThreeTimes(sql, first, second, body.size, samples)
    }

    private fun withWriters(test: (Statement, HikariDataSource, HikariDataSource) -> Unit) {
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
        withOwnerStatement(url, password) { sql ->
            sql.executeFixture("""
                INSERT INTO studies (study_id, title) VALUES (?, 'Concurrent replay');
                WITH candidate AS (INSERT INTO candidates(candidate_id) VALUES (gen_random_uuid()) RETURNING candidate_id)
                INSERT INTO study_participants(study_id,participant_id,candidate_id,participation_status)
                SELECT ?,'fixture',candidate_id,'ENROLLED' FROM candidate;
                INSERT INTO devices(study_id,participant_id,random_device_id,device_type,source_device)
                VALUES (?,'fixture',?,'Android','{}');
            """, study, study, study, phone)
            writer().use { first -> writer().use { second -> test(sql, first, second) } }
        }
    }

    private fun withOwnerStatement(url: String, password: String?, block: (Statement) -> Unit) {
        DriverManager.getConnection(url, "fresh_owner", password).use { db -> db.createStatement().use(block) }
    }

    private fun replayThreeTimes(
        sql: Statement,
        first: HikariDataSource,
        second: HikariDataSource,
        bodySize: Int,
        samples: List<BatterySample>,
    ) {
        replayBattery(first, second, bodySize, samples)
        checkReplay(sql) { first.connection.use { peer -> repeat(requests) { submitBattery(peer, bodySize, samples) } } }
        checkReplay(sql) { replayBattery(first, second, bodySize, samples) }
        checkReplayCounts(sql, samples.size)
    }

    private fun submitBattery(peer: Connection, bodySize: Int, samples: List<BatterySample>) {
        peer.autoCommit = false
        val ingest = StorageIngest(peer, request, bodySize, bodySize)
        assertEquals(samples.size, ingest.batterySample(samples))
        peer.commit()
    }

    private fun replayBattery(first: HikariDataSource, second: HikariDataSource, bodySize: Int, samples: List<BatterySample>) {
        val start = CyclicBarrier(requests)
        Executors.newVirtualThreadPerTaskExecutor().use { pool ->
            val calls = List(requests) { index ->
                pool.submit {
                    start.await(30, TimeUnit.SECONDS)
                    val writer = if (index % 2 == 0) first else second
                    writer.connection.use { peer -> submitBattery(peer, bodySize, samples) }
                }
            }
            calls.forEach { it.get(180, TimeUnit.SECONDS) }
        }
    }

    // Each retry creates an upload receipt. Every other sequence must stay still.
    private fun checkReplay(sql: Statement, batch: () -> Unit) {
        val expected = sequences(sql).toMutableMap()
        val uploads = "uploads_upload_id_seq"
        expected[uploads] = checkNotNull(expected[uploads]) + requests
        batch()
        assertEquals(expected, sequences(sql))
    }

    private fun checkReplayCounts(sql: Statement, sampleCount: Int) {
        sql.executeQuery("""
            SELECT count(*), sum(records_stored), sum(records_duplicate),
                (SELECT count(*) FROM android_battery_readings JOIN streams USING(stream_id) WHERE study_id = '$study')
            FROM uploads JOIN devices USING(device_id) WHERE study_id = '$study' AND family = 5
        """).use { rows ->
            check(rows.next())
            assertEquals(3 * requests, rows.getInt(1))
            assertEquals(sampleCount, rows.getInt(2))
            assertEquals((3 * requests - 1) * sampleCount, rows.getInt(3))
            assertEquals(sampleCount, rows.getInt(4))
        }
    }

    private fun sequences(sql: Statement) =
        sql.executeQuery("SELECT sequencename, last_value FROM pg_sequences WHERE schemaname = 'public'").use { rows ->
            buildMap { while (rows.next()) put(rows.getString(1), rows.getObject(2, Long::class.javaObjectType)) }
        }
}
