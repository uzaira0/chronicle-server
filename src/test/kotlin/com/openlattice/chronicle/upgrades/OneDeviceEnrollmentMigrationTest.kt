package com.openlattice.chronicle.upgrades

import com.openlattice.chronicle.contract.ChronicleContractTestSchema
import com.openlattice.chronicle.contract.seedEnrolledParticipant
import java.sql.Connection
import java.sql.SQLException
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import org.testcontainers.containers.PostgreSQLContainer

class OneDeviceEnrollmentMigrationTest {
    @Test
    fun migrationPreservesTwoExistingDevicesAndRefusesAThirdBinding() {
        ChronicleContractTestSchema.legacyPostgresContainer("e13_enrollment_migration").use { postgres ->
            postgres.start()
            ChronicleContractTestSchema.waitForQueryReady(postgres)
            val configuration = FlywayMigrationService.baseConfiguration()
                .dataSource(postgres.jdbcUrl, postgres.username, postgres.password)
            postgres.createConnection("").use(ChronicleContractTestSchema::applyFrameworkBootstrap)
            configuration.target("14").load().migrate()
            val participantId = "legacy-two-device-participant"
            val (devices, history) = postgres.createConnection("").use { connection ->
                val studyId = seedStudy(connection, participantId)
                val devices = List(2) { pendingDevice(connection, studyId, participantId) }
                devices.forEach { device ->
                    acknowledgeDevice(connection, device)
                    storeUsage(connection, device)
                }
                devices to historicalRows(connection, studyId, participantId)
            }
            val studyId = devices.first().studyId
            assertEquals(4, history.size)

            assertEquals(1, configuration.target("15").load().migrate().migrationsExecuted)
            postgres.createConnection("").use { connection ->
                assertEquals(history, historicalRows(connection, studyId, participantId))
                assertEquals(devices.map { it.deviceId }.toSet(), activeDeviceIds(connection, studyId, participantId))
                // Both existing keys still admit requests through the persisted live-key predicate.
                connection.prepareStatement("""
                    UPDATE api_keys SET usage_count = usage_count + 1
                    WHERE study_id = ? AND participant_id = ? AND NOT revoked AND expires_at > now()
                """.trimIndent()).use {
                    it.setObject(1, studyId)
                    it.setString(2, participantId)
                    assertEquals(2, it.executeUpdate())
                }
                val refused = assertThrows(SQLException::class.java) {
                    insertBinding(connection, studyId, participantId, UUID.randomUUID())
                }
                assertEquals("CB015", refused.sqlState)
            }
        }
    }

    private fun activeDeviceIds(connection: Connection, studyId: UUID, participantId: String): Set<UUID> =
        connection.prepareStatement("""
            SELECT random_device_id FROM chronicle_active_enrollment_devices WHERE study_id = ? AND participant_id = ?
        """.trimIndent()).use {
            it.setObject(1, studyId)
            it.setString(2, participantId)
            it.executeQuery().use { rows -> buildSet { while (rows.next()) add(rows.getObject(1, UUID::class.java)) } }
        }

    private fun storeUsage(connection: Connection, device: PendingDevice) {
        connection.prepareStatement("""
            INSERT INTO chronicle_usage_events (
                study_id, participant_id, random_device_id, app_package_name, interaction_type, event_type, event_timestamp,
                timezone, username, application_label, uploaded_at, client_event_id
            ) VALUES (?, ?, ?, 'org.example.historical', 'Activity Resumed', 1, '2026-10-30T12:15:00Z',
                      'America/Santiago', '', 'Previous release', '2026-10-30T12:16:00Z', ?)
        """.trimIndent()).use {
            it.setString(1, device.studyId.toString())
            it.setString(2, device.participantId)
            it.setObject(3, device.deviceId)
            it.setString(4, UUID.randomUUID().toString())
            assertEquals(1, it.executeUpdate())
        }
    }

    private fun historicalRows(connection: Connection, studyId: UUID, participantId: String): List<String> =
        connection.prepareStatement("""
            SELECT to_jsonb(usage)::text AS row FROM chronicle_usage_events usage WHERE study_id = ? AND participant_id = ?
            UNION ALL
            SELECT to_jsonb(ack)::text FROM participant_collection_acknowledgment ack WHERE study_id = ? AND participant_id = ?
            ORDER BY 1
        """.trimIndent()).use {
            it.setString(1, studyId.toString())
            it.setString(2, participantId)
            it.setObject(3, studyId)
            it.setString(4, participantId)
            it.executeQuery().use { rows -> buildList { while (rows.next()) add(rows.getString(1)) } }
        }

    @Test
    fun simultaneousAcknowledgmentsWaitForCommitOrRollbackWithinTheStudy() {
        ChronicleContractTestSchema.legacyPostgresContainer("e13_enrollment_race").use { postgres ->
            postgres.start()
            ChronicleContractTestSchema.waitForQueryReady(postgres)
            postgres.createConnection("").use(ChronicleContractTestSchema::applyFrameworkBootstrap)
            val configuration = FlywayMigrationService.baseConfiguration()
                .dataSource(postgres.jdbcUrl, postgres.username, postgres.password)
            configuration.target("14").load().migrate()
            postgres.createConnection("").use { observer ->
                val participantId = "same-participant"
                val commitStudy = seedStudy(observer, participantId)
                val rollbackStudy = seedStudy(observer, participantId)
                val otherStudy = seedStudy(observer, participantId)
                val commitDevices = List(2) { pendingDevice(observer, commitStudy, participantId) }
                val rollbackDevices = List(2) { pendingDevice(observer, rollbackStudy, participantId) }
                val otherDevice = pendingDevice(observer, otherStudy, participantId)
                assertEquals(1, configuration.target("15").load().migrate().migrationsExecuted)

                assertAcknowledgmentRace(postgres, observer, commitDevices, otherDevice, commitFirst = true)
                assertAcknowledgmentRace(postgres, observer, rollbackDevices, otherDevice = null, commitFirst = false)
                assertActiveDevices(observer, setOf(commitDevices.first(), rollbackDevices.last(), otherDevice))
            }
        }
    }

    private fun assertActiveDevices(observer: Connection, expected: Set<PendingDevice>) {
        observer.createStatement().use { statement ->
            statement.executeQuery("""
                SELECT count(*), array_agg(key_id) FILTER (
                    WHERE key_id IN (SELECT key_id FROM chronicle_active_enrollment_devices)
                )
                FROM api_keys WHERE participant_id = 'same-participant' AND NOT revoked
            """.trimIndent()).use { rows ->
                check(rows.next())
                assertEquals(5, rows.getInt(1))
                val active = (rows.getArray(2).array as Array<*>).map { it.toString() }.toSet()
                assertEquals(expected.map { it.deviceId.toString() }.toSet(), active)
            }
        }
    }

    private fun assertAcknowledgmentRace(
        postgres: PostgreSQLContainer<*>,
        observer: Connection,
        pending: List<PendingDevice>,
        otherDevice: PendingDevice?,
        commitFirst: Boolean,
    ) {
        postgres.createConnection("").use { first ->
            postgres.createConnection("").use { second ->
                resolveAcknowledgmentRace(first, second, observer, pending, otherDevice, commitFirst)
            }
        }
    }

    private fun resolveAcknowledgmentRace(
        first: Connection, second: Connection, observer: Connection, pending: List<PendingDevice>,
        otherDevice: PendingDevice?, commitFirst: Boolean,
    ) {
        val secondPid = backendPid(second)
        first.autoCommit = false
        val firstPid = backendPid(first)
        val worker = Executors.newSingleThreadExecutor()
        try {
            acknowledgeDevice(first, pending.first())
            val waiting = worker.submit<Throwable?> {
                runCatching { acknowledgeDevice(second, pending.last()) }.exceptionOrNull()
            }
            awaitAdvisoryLock(observer, secondPid, firstPid)
            otherDevice?.let {
                acknowledgeDevice(observer, it)
                assertFalse("Other study committed while the second device waited", waiting.isDone)
            }
            if (commitFirst) first.commit() else first.rollback()
            val failure = waiting.get(15, TimeUnit.SECONDS)
            if (commitFirst) assertEquals("CB015", (failure as? SQLException)?.sqlState)
            else assertNull(failure)
        } finally {
            first.rollback()
            worker.shutdownNow()
        }
    }

    private fun backendPid(connection: Connection): Int = connection.createStatement().use { statement ->
        statement.executeQuery("SELECT pg_backend_pid()").use { rows -> check(rows.next()); rows.getInt(1) }
    }

    private fun awaitAdvisoryLock(observer: Connection, waitingPid: Int, blockingPid: Int) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        observer.prepareStatement("""
            SELECT 1 FROM pg_stat_activity
            WHERE pid = ? AND wait_event_type = 'Lock' AND wait_event = 'advisory'
              AND ? = ANY(pg_blocking_pids(pid))
        """.trimIndent()).use { statement ->
            statement.setInt(1, waitingPid)
            statement.setInt(2, blockingPid)
            fun isWaiting() = statement.executeQuery().use { it.next() }
            while (System.nanoTime() < deadline && !isWaiting()) Thread.sleep(10)
            if (isWaiting()) return
        }
        throw AssertionError("Second device acknowledgment did not wait on the first device's advisory lock")
    }

    private fun seedStudy(connection: Connection, participantId: String): UUID {
        val studyId = UUID.randomUUID()
        connection.prepareStatement("INSERT INTO studies (study_id, title) VALUES (?, 'Enrollment fixture')").use {
            it.setObject(1, studyId)
            it.executeUpdate()
        }
        seedEnrolledParticipant(connection, studyId, participantId)
        return studyId
    }

    private data class PendingDevice(val studyId: UUID, val participantId: String, val deviceId: UUID, val codeId: UUID)

    private fun pendingDevice(connection: Connection, studyId: UUID, participantId: String): PendingDevice {
        val deviceId = UUID.randomUUID()
        val accessCodeId = insertBinding(connection, studyId, participantId, deviceId)
        connection.prepareStatement("""
            INSERT INTO api_keys (key_id, study_id, key_hash, key_prefix, scope, created_by,
                                  expires_at, participant_id, random_device_id)
            VALUES (?, ?, ?, 'legacy', 'WRITE', 'test', now() + interval '1 day', ?, ?)
        """.trimIndent()).use {
            it.setObject(1, deviceId)
            it.setObject(2, studyId)
            it.setString(3, deviceId.toString().replace("-", "").repeat(2))
            it.setString(4, participantId)
            it.setObject(5, deviceId)
            it.executeUpdate()
        }
        return PendingDevice(studyId, participantId, deviceId, accessCodeId)
    }

    private fun acknowledgeDevice(connection: Connection, device: PendingDevice) {
        connection.prepareStatement("""
            INSERT INTO participant_collection_acknowledgment (
                id, study_id, participant_id, source_random_device_id, acknowledged_modules, acknowledged_at,
                recorded_at, settings_version, collection_trigger, decision_seq, platform, build,
                evidence_access_code_id, evidence_api_key_id
            ) VALUES (gen_random_uuid(), ?, ?, ?, '[]', now(), now(), 1, 'ENROLLMENT', 1, 'android', 'research', ?, ?)
        """.trimIndent()).use {
            it.setObject(1, device.studyId)
            it.setString(2, device.participantId)
            it.setString(3, device.deviceId.toString())
            it.setObject(4, device.codeId)
            it.setObject(5, device.deviceId)
            assertEquals(1, it.executeUpdate())
        }
    }

    private fun insertBinding(connection: Connection, studyId: UUID, participantId: String, deviceId: UUID): UUID {
        val codeId = UUID.randomUUID()
        connection.prepareStatement("""
            INSERT INTO participant_form_access_codes (
                access_code_id, token_hash, study_id, participant_id, form_kind, issuer_type, issued_by,
                expires_at, exchanged_at, enrollment_attempt_id, enrollment_random_device_id,
                enrollment_source_device_hash, enrollment_manifest_digest, enrollment_request_hash,
                enrollment_proposed_key_hash, enrollment_replay_expires_at
            ) VALUES (?, sha256(uuid_send(?)), ?, ?, 'ENROLLMENT', 'RESEARCHER', 'test', now() + interval '1 day',
                      now(), gen_random_uuid(), ?, repeat('a', 64), repeat('b', 64), repeat('c', 64), ?,
                      now() + interval '1 day')
        """.trimIndent()).use {
            it.setObject(1, codeId)
            it.setObject(2, codeId)
            it.setObject(3, studyId)
            it.setString(4, participantId)
            it.setObject(5, deviceId)
            it.setString(6, deviceId.toString().replace("-", "").repeat(2))
            it.executeUpdate()
        }
        return codeId
    }
}
