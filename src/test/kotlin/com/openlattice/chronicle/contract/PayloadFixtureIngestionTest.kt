package com.openlattice.chronicle.contract

import com.openlattice.chronicle.contract.PayloadFixtureContext.SHARED_STUDY_ID
import com.openlattice.chronicle.contract.PayloadFixtureContext.family
import com.openlattice.chronicle.contract.PayloadFixtureContext.invalidFixtures
import com.openlattice.chronicle.contract.PayloadFixtureContext.mapper
import com.openlattice.chronicle.contract.PayloadFixtureContext.moverDependencies
import com.openlattice.chronicle.contract.PayloadFixtureContext.participantFor
import com.openlattice.chronicle.contract.PayloadFixtureContext.storageResolver
import com.openlattice.chronicle.contract.PayloadFixtureContext.validFixture
import com.openlattice.chronicle.collection.HealthConnectRecordType
import com.openlattice.chronicle.android.AndroidSensorSample
import com.openlattice.chronicle.collection.AndroidActivityRecognitionEvent
import com.openlattice.chronicle.collection.AndroidAppNetworkUsageEvent
import com.openlattice.chronicle.collection.AndroidAudioActivityEvent
import com.openlattice.chronicle.collection.AndroidAudioContentEvent
import com.openlattice.chronicle.collection.AndroidConnectivityStateEvent
import com.openlattice.chronicle.collection.AndroidDeviceSettingsEvent
import com.openlattice.chronicle.collection.AndroidHealthMetricEvent
import com.openlattice.chronicle.collection.AndroidInteractionEvent
import com.openlattice.chronicle.collection.AndroidNotificationActivityEvent
import com.openlattice.chronicle.collection.AndroidSleepEvent
import com.openlattice.chronicle.collection.BatterySample
import com.openlattice.chronicle.services.delete.DataDeletionOrchestrator
import com.openlattice.chronicle.services.delete.DataDeletionMode
import com.openlattice.chronicle.auditing.AuditingManager
import com.openlattice.chronicle.services.upload.ActivityRecognitionEventsUploadService
import com.openlattice.chronicle.services.upload.AndroidSensorDataUploadService
import com.openlattice.chronicle.services.upload.UploadRowRejectedException
import com.openlattice.chronicle.services.upload.UploadType
import com.openlattice.chronicle.services.upload.AppAudioActivityUploadService
import com.openlattice.chronicle.services.upload.AppAudioContentUploadService
import com.openlattice.chronicle.services.upload.AppNetworkUsageUploadService
import com.openlattice.chronicle.services.upload.BatteryTelemetryUploadService
import com.openlattice.chronicle.services.upload.ConnectivityStateEventsUploadService
import com.openlattice.chronicle.services.upload.DeviceSettingsUploadService
import com.openlattice.chronicle.services.studies.AuthorizedHealthScope
import com.openlattice.chronicle.services.upload.HealthMetricsUploadService
import com.openlattice.chronicle.services.upload.InteractionEventsUploadService
import com.openlattice.chronicle.services.upload.NotificationActivityUploadService
import com.openlattice.chronicle.services.upload.SleepEventsUploadService
import com.openlattice.chronicle.storage.ChroniclePostgresTables
import com.openlattice.chronicle.storage.tasks.MoveAndroidSensorDataToStorageTask
import com.openlattice.chronicle.storage.tasks.MoveToEventStorageTaskDependencies
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import org.junit.Rule
import com.openlattice.chronicle.storage.rls.RLSFixtureContext
import org.mockito.kotlin.mock
import java.io.File
import java.time.OffsetDateTime
import java.util.UUID

// =============================================================================
// The canonical cross-language payload fixtures live in
// chronicle-models/fixtures/payloads/ (registry.json, chronicle-fixture-registry/v1).
// This suite proves, against a REAL Percona PG 18 (V17 predecessor) with the framework schema plus the
// full Flyway corpus applied (same bootstrap as CollectionModuleCoverageMatrixDbTest),
// that for every currently enabled fixture family with a payload upload path in chronicle-server:
//
//   1. the family's valid.json decodes into the JVM DTOs with the server's REAL
//      upload-path ObjectMapper (JacksonSecurityConfig.secureObjectMapper — the
//      exact mapper Spring MVC uses to read upload request bodies), and the REAL
//      upload service persists it into the matrix table;
//   2. rows carry the expected study/participant scoping and the fixture's event
//      timestamps survive round-trip to TIMESTAMPTZ exactly (instant equality);
//   3. re-ingesting the same fixture is idempotent per the matrix semantics
//      (PK + ON CONFLICT DO NOTHING for the dedicated collection tables,
//      sample_id PK for android_sensor_data, and the capture key of
//      ios_screen_time_usage);
//   4. every invalid-*.json fixture is REJECTED by the ingestion path (Jackson
//      decode -> DTO init require(...) validation) and persists nothing.
//
// Android sensor samples are committed directly to their final table. A separate Android
// legacy-buffer test proves pre-upgrade rows still drain. The iOS families (the iOS sources and
// both Screen Time record schemas) are proved the same way by IosPayloadFixtureIngestionTest;
// both suites share PayloadFixtureContext.
//
// ios-device is the one registry family not exercised by either suite: its backendHandler is
// EnrollmentService (device registration), not a payload upload service; it is
// covered by the enrollment-surface tests, not the payload-ingestion matrix.
// =============================================================================
class PayloadFixtureIngestionTest {
    @get:Rule
    val fixtureContext = RLSFixtureContext()

    internal companion object {
        @BeforeClass
        @JvmStatic
        fun setUp() = PayloadFixtureContext.setUp()

        @AfterClass
        @JvmStatic
        fun tearDown() = PayloadFixtureContext.tearDown()
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    /** (id -> event timestamp) pairs straight from the fixture JSON — the wire truth. */
    private fun fixtureEventTimestamps(file: File): Map<String, OffsetDateTime> =
        mapper.readTree(file).associate { node ->
            node.path("id").asText() to OffsetDateTime.parse(node.path("timestamp").asText())
        }

    /** (event id -> persisted event timestamp) for one study/participant scope. */
    private fun persistedEventTimestamps(
        table: String,
        idColumn: String,
        studyId: UUID,
        participantId: String,
    ): Map<String, OffsetDateTime> = hds().connection.use { c ->
        c.prepareStatement(
            "SELECT $idColumn, sample_timestamp FROM $table WHERE study_id = ? AND participant_id = ?",
        ).use { ps ->
            ps.setObject(1, studyId)
            ps.setString(2, participantId)
            ps.executeQuery().use { rs ->
                val out = mutableMapOf<String, OffsetDateTime>()
                while (rs.next()) {
                    out[rs.getString(1)] = rs.getObject(2, OffsetDateTime::class.java)
                }
                out
            }
        }
    }

    private fun assertTimestampsPreserved(
        family: String,
        expected: Map<String, OffsetDateTime>,
        persisted: Map<String, OffsetDateTime>,
    ) {
        assertEquals(
            "$family: persisted row count must equal the fixture payload count",
            expected.keys,
            persisted.keys,
        )
        for ((id, expectedTs) in expected) {
            val actual = persisted.getValue(id)
            assertEquals(
                "$family: event $id timestamp not preserved (expected $expectedTs, got $actual)",
                expectedTs.toInstant(),
                actual.toInstant(),
            )
        }
    }

    /**
     * The full family contract for the twelve direct-write collection modules:
     * valid.json ingests through the real upload service, rows land scoped with
     * timestamps preserved, double-ingest is deduped by the table PK, and every
     * invalid-*.json is rejected persisting nothing.
     */
    private fun assertDirectFamilyContract(
        familyName: String,
        expectedHandler: Class<*>,
        idColumn: String,
        ingest: (UUID, String, File) -> Int,
    ) {
        val registryEntry = family(familyName)
        assertEquals(
            "$familyName: registry backendHandler drifted from the driven service",
            expectedHandler.simpleName,
            registryEntry.backendHandler,
        )
        val table = registryEntry.backendTable
        val participantId = participantFor(familyName)
        val valid = validFixture(familyName)
        val expected = fixtureEventTimestamps(valid)

        // 1) Valid ingestion: rows persisted, scoped, timestamps preserved.
        val accepted = ingest(SHARED_STUDY_ID, participantId, valid)
        assertEquals("$familyName: upload must accept the full valid batch", expected.size, accepted)
        assertTimestampsPreserved(
            familyName,
            expected,
            persistedEventTimestamps(table, idColumn, SHARED_STUDY_ID, participantId),
        )

        // 2) Idempotency: identical re-ingest adds no rows (PK + ON CONFLICT DO NOTHING).
        ingest(SHARED_STUDY_ID, participantId, valid)
        assertEquals(
            "$familyName: re-ingesting the same fixture must not create duplicate rows",
            expected.size,
            scopedCount(table, SHARED_STUDY_ID, participantId),
        )

        // 3) Malformed fixtures: rejected, nothing persisted.
        for (invalid in invalidFixtures(familyName)) {
            assertIngestionRejects(familyName, invalid) { f -> ingest(SHARED_STUDY_ID, participantId, f) }
            assertEquals(
                "$familyName: rejected fixture ${invalid.name} must persist nothing",
                expected.size,
                scopedCount(table, SHARED_STUDY_ID, participantId),
            )
        }
        // Replay behavior uses an actual purge, including ledger minimization after completion.
        val orchestrator = DataDeletionOrchestrator(storageResolver, mock<AuditingManager>())
        val operation = orchestrator.quarantineParticipant(SHARED_STUDY_ID, participantId,
            DataDeletionMode.COLLECTED_DATA_PURGE, "fixture-purge", UUID.randomUUID())
        assertEquals("COMPLETED", orchestrator.eraseNow(operation, SHARED_STUDY_ID, "test-owner").status)
        // A batch with any row from before the erasure is refused whole, so the device keeps it to retry.
        assertThrows("$familyName: old-only retry must be refused", UploadRowRejectedException::class.java) {
            ingest(SHARED_STUDY_ID, participantId, valid)
        }
        assertEquals("$familyName: a refused retry stores nothing", 0, scopedCount(table, SHARED_STUDY_ID, participantId))
        val old = mapper.readTree(valid).first()
        fun freshEvent(days: Long) = old.deepCopy<com.fasterxml.jackson.databind.node.ObjectNode>().apply {
            val observed = OffsetDateTime.now().plusDays(days)
            put("id", UUID.randomUUID().toString()); put("timestamp", observed.toString())
            // A reread time does not make an old health record, network window or sleep segment fresh.
            listOf("startMillis" to "endMillis", "bucketStartMillis" to "bucketEndMillis",
                "segmentStartMillis" to "segmentEndMillis").forEach { (start, end) ->
                if (has(start) && has(end)) {
                    val duration = path(end).asLong() - path(start).asLong()
                    val endMillis = observed.toInstant().toEpochMilli()
                    put(start, endMillis - duration); put(end, endMillis)
                }
            }
        }
        val fresh = freshEvent(1)
        val newest = freshEvent(2)
        val fixtureDir = File("build/purge-fixtures").apply { mkdirs() }
        val mixed = File(fixtureDir, "$familyName-${UUID.randomUUID()}.json")
        try {
            mapper.writeValue(mixed, listOf(old, fresh, newest))
            assertThrows("$familyName: mixed retry must be refused", UploadRowRejectedException::class.java) {
                ingest(SHARED_STUDY_ID, participantId, mixed)
            }
            assertEquals("$familyName: a refused mixed retry stores nothing", 0, scopedCount(table, SHARED_STUDY_ID, participantId))
            mapper.writeValue(mixed, listOf(fresh, newest))
            assertEquals(2, ingest(SHARED_STUDY_ID, participantId, mixed))
            assertEquals("$familyName: the fresh-only retry is stored", 2, scopedCount(table, SHARED_STUDY_ID, participantId))
            val stop = OffsetDateTime.parse(fresh.path("timestamp").asText()).plusHours(12)
            for (status in listOf("PAUSED", "COLLECTION_COMPLETED")) {
                stopParticipant(SHARED_STUDY_ID, participantId, status)
                hds().connection.use { connection ->
                    connection.prepareStatement("UPDATE study_participants SET capture_cutoff = ? WHERE study_id = ? AND participant_id = ?").use {
                        it.setObject(1, stop); it.setObject(2, SHARED_STUDY_ID); it.setString(3, participantId); it.executeUpdate()
                    }
                    connection.prepareStatement("DELETE FROM $table WHERE study_id = ? AND participant_id = ?").use {
                        it.setObject(1, SHARED_STUDY_ID); it.setString(2, participantId); it.executeUpdate()
                    }
                }
                mapper.writeValue(mixed, listOf(fresh, newest))
                assertEquals("$familyName: the entire $status batch is acknowledged", 2, ingest(SHARED_STUDY_ID, participantId, mixed))
                // One clock: the phone drops rows inside its windows; the server stores the queue.
                assertEquals("$familyName: every queued capture is stored", 2, scopedCount(table, SHARED_STUDY_ID, participantId))
                assertEquals(2, ingest(SHARED_STUDY_ID, participantId, mixed))
                assertEquals("$familyName: retries store each capture once", 2, scopedCount(table, SHARED_STUDY_ID, participantId))
            }
        } finally { mixed.delete() }
    }

    // -------------------------------------------------------------------------
    // The twelve direct-write collection-module families
    // -------------------------------------------------------------------------

    @Test
    fun `device-settings fixtures ingest through DeviceSettingsUploadService`() {
        val service = DeviceSettingsUploadService(storageResolver)
        assertDirectFamilyContract("device-settings", service::class.java, "event_id") { s, p, f ->
            service.upload(s, p, decodeList(f, AndroidDeviceSettingsEvent::class.java))
        }
    }

    @Test
    fun `battery-telemetry fixtures ingest through BatteryTelemetryUploadService`() {
        val service = BatteryTelemetryUploadService(storageResolver)
        val deviceId = UUID.randomUUID()
        // The Android battery route uses the exact receipt, which refuses a batch with an erased row.
        assertDirectFamilyContract("battery-telemetry", service::class.java, "sample_id") { s, p, f ->
            service.uploadWithExactReceipt(s, p, deviceId, decodeList(f, BatterySample::class.java))
        }
    }

    @Test
    fun `interaction-events fixtures ingest through InteractionEventsUploadService`() {
        val service = InteractionEventsUploadService(storageResolver)
        assertDirectFamilyContract("interaction-events", service::class.java, "event_id") { s, p, f ->
            service.upload(s, p, decodeList(f, AndroidInteractionEvent::class.java))
        }
    }

    @Test
    fun `app-audio-activity fixtures ingest through AppAudioActivityUploadService`() {
        val service = AppAudioActivityUploadService(storageResolver)
        assertDirectFamilyContract("app-audio-activity", service::class.java, "event_id") { s, p, f ->
            service.upload(s, p, decodeList(f, AndroidAudioActivityEvent::class.java))
        }
    }

    @Test
    fun `app-audio-content fixtures ingest through AppAudioContentUploadService`() {
        val service = AppAudioContentUploadService(storageResolver)
        assertDirectFamilyContract("app-audio-content", service::class.java, "event_id") { s, p, f ->
            service.upload(s, p, decodeList(f, AndroidAudioContentEvent::class.java))
        }
    }

    @Test
    fun `notification-activity fixtures ingest through NotificationActivityUploadService`() {
        val service = NotificationActivityUploadService(storageResolver)
        assertDirectFamilyContract("notification-activity", service::class.java, "event_id") { s, p, f ->
            service.upload(s, p, decodeList(f, AndroidNotificationActivityEvent::class.java))
        }
    }

    @Test
    fun `sleep-events fixtures ingest through SleepEventsUploadService`() {
        val service = SleepEventsUploadService(storageResolver)
        assertDirectFamilyContract("sleep-events", service::class.java, "event_id") { s, p, f ->
            service.upload(s, p, decodeList(f, AndroidSleepEvent::class.java))
        }
    }

    @Test
    fun `activity-recognition fixtures ingest through ActivityRecognitionEventsUploadService`() {
        val service = ActivityRecognitionEventsUploadService(storageResolver)
        assertDirectFamilyContract("activity-recognition", service::class.java, "event_id") { s, p, f ->
            service.upload(s, p, decodeList(f, AndroidActivityRecognitionEvent::class.java))
        }
    }

    @Test
    fun `health-metrics fixtures ingest through HealthMetricsUploadService`() {
        val service = HealthMetricsUploadService(storageResolver)
        assertDirectFamilyContract("health-metrics", service::class.java, "event_id") { s, p, f ->
            service.upload(AuthorizedHealthScope(s, p, UUID.randomUUID(), HealthConnectRecordType.entries.toSet()),
                decodeList(f, AndroidHealthMetricEvent::class.java))
        }
    }

    @Test
    fun `connectivity-state fixtures ingest through ConnectivityStateEventsUploadService`() {
        val service = ConnectivityStateEventsUploadService(storageResolver)
        assertDirectFamilyContract("connectivity-state", service::class.java, "event_id") { s, p, f ->
            service.upload(s, p, decodeList(f, AndroidConnectivityStateEvent::class.java))
        }
    }

    @Test
    fun `app-network-usage fixtures ingest through AppNetworkUsageUploadService`() {
        val service = AppNetworkUsageUploadService(storageResolver)
        assertDirectFamilyContract("app-network-usage", service::class.java, "event_id") { s, p, f ->
            service.upload(s, p, decodeList(f, AndroidAppNetworkUsageEvent::class.java))
        }
    }

    // -------------------------------------------------------------------------
    // Direct Android sensor ingestion and legacy-buffer compatibility
    // -------------------------------------------------------------------------

    private fun bufferCount(studyId: UUID, participantId: String): Int =
        scopedCount(ChroniclePostgresTables.UPLOAD_BUFFER.name, studyId, participantId)

    private fun stopParticipant(studyId: UUID, participantId: String, status: String): OffsetDateTime =
        hds().connection.use { connection ->
            connection.prepareStatement("""UPDATE study_participants SET participation_status = ?
                WHERE study_id = ? AND participant_id = ? RETURNING capture_cutoff""").use {
                it.setString(1, status); it.setObject(2, studyId); it.setString(3, participantId)
                it.executeQuery().use { rows -> assertTrue(rows.next()); rows.getObject(1, OffsetDateTime::class.java) }
            }
        }

    @Test
    fun `android-sensor-data fixtures commit directly and idempotently to final storage`() {
        val registryEntry = family("android-sensor-data")
        val service = AndroidSensorDataUploadService(storageResolver)
        assertEquals(
            "android-sensor-data: registry backendHandler drifted",
            service::class.java.simpleName,
            registryEntry.backendHandler,
        )
        val table = registryEntry.backendTable
        val participantId = participantFor("android-sensor-data")
        val randomDeviceId = UUID.fromString("00000000-0000-4000-8000-0000000000d0")
        val valid = validFixture("android-sensor-data")
        val expected = fixtureEventTimestamps(valid)

        fun ingest(file: File): Int =
            service.upload(SHARED_STUDY_ID, participantId, randomDeviceId, decodeList(file, AndroidSensorSample::class.java))

        // 1) The service must not acknowledge before final-table rows are visible.
        assertEquals(expected.size, ingest(valid))
        assertEquals("android-sensor-data: direct upload must not stage a buffer row", 0, bufferCount(SHARED_STUDY_ID, participantId))
        assertTimestampsPreserved(
            "android-sensor-data",
            expected,
            persistedEventTimestamps(table, "sample_id", SHARED_STUDY_ID, participantId),
        )
        hds().connection.use { c ->
            c.prepareStatement(
                "SELECT count(*) FROM $table WHERE study_id = ? AND participant_id = ? AND random_device_id = ?",
            ).use { ps ->
                ps.setObject(1, SHARED_STUDY_ID)
                ps.setString(2, participantId)
                ps.setObject(3, randomDeviceId)
                ps.executeQuery().use { rs ->
                    rs.next()
                    assertEquals(
                        "android-sensor-data: rows must carry the uploading random device id",
                        expected.size,
                        rs.getInt(1),
                    )
                }
            }
        }

        // 2) Ambiguous-response retries are idempotent on sample_id.
        ingest(valid)
        assertEquals(
            "android-sensor-data: duplicate samples must be dropped by the sample_id PK",
            expected.size,
            scopedCount(table, SHARED_STUDY_ID, participantId),
        )

        // 3) Malformed fixtures (bad uuid, bad date) are rejected before persistence.
        for (invalid in invalidFixtures("android-sensor-data")) {
            assertIngestionRejects("android-sensor-data", invalid, ::ingest)
            assertEquals(0, bufferCount(SHARED_STUDY_ID, participantId))
            assertEquals(expected.size, scopedCount(table, SHARED_STUDY_ID, participantId))
        }
        val permitted = expected.toMutableMap()
        val template = decodeList(valid, AndroidSensorSample::class.java).first()
        for ((index, status) in listOf("PAUSED", "COLLECTION_COMPLETED").withIndex()) {
            val cutoff = stopParticipant(SHARED_STUDY_ID, participantId, status)
            val before = template.copy(id = UUID.randomUUID(), timestamp = cutoff.minusSeconds(index + 1L))
            val after = template.copy(id = UUID.randomUUID(), timestamp = cutoff.plusSeconds(1))
            assertEquals(2, service.upload(SHARED_STUDY_ID, participantId, randomDeviceId, listOf(before, after)))
            // One clock: the server stores the queue; the phone drops rows inside its windows.
            permitted[before.id.toString()] = before.timestamp
            permitted[after.id.toString()] = after.timestamp
            assertTimestampsPreserved("android-sensor-data", permitted,
                persistedEventTimestamps(table, "sample_id", SHARED_STUDY_ID, participantId))
        }
    }

    @Test
    fun `android sensor buffer rows drain transactionally`() {
        val participantId = participantFor("android-sensor-data-legacy-buffer")
        val randomDeviceId = UUID.fromString("00000000-0000-4000-8000-0000000000d1")
        val samples = decodeList(validFixture("android-sensor-data"), AndroidSensorSample::class.java)
            .mapIndexed { index, sample ->
                sample.copy(id = UUID.nameUUIDFromBytes("legacy-android-sensor-$index".toByteArray()))
            }
        hds().connection.use { connection ->
            connection.prepareStatement(
                """
                INSERT INTO upload_buffer
                    (study_id, participant_id, data, uploaded_at, upload_type, random_device_id)
                VALUES (?, ?, ?::jsonb, now(), 'AndroidSensor', ?)
                """.trimIndent(),
            ).use { ps ->
                ps.setObject(1, SHARED_STUDY_ID)
                ps.setString(2, participantId)
                ps.setString(3, mapper.writeValueAsString(samples))
                ps.setObject(4, randomDeviceId)
                assertEquals(1, ps.executeUpdate())

                ps.setString(3, "{\"not\":\"a sensor sample list\"}")
                assertEquals(1, ps.executeUpdate())
            }
        }

        FixtureDrivenAndroidSensorMover(moverDependencies).runTask()

        assertEquals("malformed data must be retained outside the retry queue", 1, bufferCount(SHARED_STUDY_ID, participantId))
        assertEquals(
            samples.size,
            scopedCount("android_sensor_data", SHARED_STUDY_ID, participantId),
        )
        hds().connection.use { connection ->
            connection.prepareStatement(
                """
                SELECT count(*)
                FROM upload_buffer
                WHERE study_id = ? AND participant_id = ? AND upload_type = 'AndroidSensorRejected'
                """.trimIndent(),
            ).use { ps ->
                ps.setObject(1, SHARED_STUDY_ID)
                ps.setString(2, participantId)
                ps.executeQuery().use { rs ->
                    rs.next()
                    assertEquals("one poison row must be quarantined exactly once", 1, rs.getInt(1))
                }
            }
        }
    }

    @Test
    fun `android sensor buffer drain keeps the server receipt of the buffer row`() {
        val participantId = participantFor("android-sensor-data-receipt")
        val randomDeviceId = UUID.fromString("00000000-0000-4000-8000-0000000000d2")
        val received = OffsetDateTime.now().minusDays(2).truncatedTo(java.time.temporal.ChronoUnit.MICROS)
        val samples = decodeList(validFixture("android-sensor-data"), AndroidSensorSample::class.java)
            .mapIndexed { index, sample -> sample.copy(id = UUID.nameUUIDFromBytes("receipt-android-sensor-$index".toByteArray())) }
        hds().connection.use { connection ->
            connection.prepareStatement(
                """
                INSERT INTO upload_buffer (study_id, participant_id, data, uploaded_at, upload_type, random_device_id)
                VALUES (?, ?, ?::jsonb, ?, 'AndroidSensor', ?)
                """.trimIndent(),
            ).use { ps ->
                ps.setObject(1, SHARED_STUDY_ID)
                ps.setString(2, participantId)
                ps.setString(3, mapper.writeValueAsString(samples))
                ps.setObject(4, received)
                ps.setObject(5, randomDeviceId)
                assertEquals(1, ps.executeUpdate())
            }
        }

        FixtureDrivenAndroidSensorMover(moverDependencies).runTask()

        hds().connection.use { connection ->
            connection.prepareStatement(
                "SELECT DISTINCT uploaded_at FROM android_sensor_data WHERE study_id = ? AND participant_id = ?",
            ).use { ps ->
                ps.setObject(1, SHARED_STUDY_ID)
                ps.setString(2, participantId)
                ps.executeQuery().use { rs ->
                    val receipts = generateSequence { if (rs.next()) rs.getObject(1, OffsetDateTime::class.java).toInstant() else null }
                    assertEquals("the drain must carry the buffer receipt, not stamp the move time",
                        listOf(received.toInstant()), receipts.toList())
                }
            }
        }
    }

    @Test
    fun `buffer claim is bounded by rows rather than participant pairs`() {
        val participantId = participantFor("android-sensor-data-bounded-drain")
        hds().connection.use { connection ->
            connection.autoCommit = false
            try {
                insertSensorBufferRows(connection, participantId, 5)
                val claimed = connection.createStatement().use { statement ->
                    val rs = statement.executeQuery(ChroniclePostgresTables.getMoveSql(2, UploadType.AndroidSensor))
                    generateSequence { rs.takeIf { it.next() } }.count() // closed with its statement
                }
                assertEquals("move SQL must claim no more than its row limit", 2, claimed)
                assertEquals("three rows from the same participant must remain", 3, bufferRows(connection, participantId))
            } finally {
                connection.rollback()
            }
        }
    }

    private fun insertSensorBufferRows(connection: java.sql.Connection, participantId: String, rows: Int) {
        connection.prepareStatement(
            """
            INSERT INTO upload_buffer
                (study_id, participant_id, data, uploaded_at, upload_type, random_device_id)
            VALUES (?, ?, '[]'::jsonb, '2000-01-01T00:00:00Z', 'AndroidSensor', ?)
            """.trimIndent(),
        ).use { ps ->
            repeat(rows) {
                ps.setObject(1, SHARED_STUDY_ID)
                ps.setString(2, participantId)
                ps.setObject(3, UUID.randomUUID())
                ps.addBatch()
            }
            assertEquals(rows, ps.executeBatch().sum())
        }
    }

    private fun bufferRows(connection: java.sql.Connection, participantId: String): Int =
        connection.prepareStatement("SELECT count(*) FROM upload_buffer WHERE study_id = ? AND participant_id = ?").use { ps ->
            ps.setObject(1, SHARED_STUDY_ID)
            ps.setString(2, participantId)
            val rs = ps.executeQuery() // closed with its statement
            rs.next()
            rs.getInt(1)
        }

}

/** Production Android sensor mover with its dependencies pinned for the test. */
private class FixtureDrivenAndroidSensorMover(
    private val deps: MoveToEventStorageTaskDependencies,
) : MoveAndroidSensorDataToStorageTask() {
    override fun getDependency(): MoveToEventStorageTaskDependencies = deps
}
