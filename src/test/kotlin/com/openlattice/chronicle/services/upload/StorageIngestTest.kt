package com.openlattice.chronicle.services.upload

import com.openlattice.chronicle.testing.executeFixture
import com.openlattice.chronicle.testing.queryFixture
import com.openlattice.chronicle.android.AndroidDeviceSensorAvailability
import com.openlattice.chronicle.android.AndroidSensorSample
import com.openlattice.chronicle.android.ChronicleUsageEvent
import com.openlattice.chronicle.android.UploadRowRejectionReason
import com.openlattice.chronicle.collection.AndroidUploadDiagnosticEvent
import com.openlattice.chronicle.collection.IosUploadDiagnostics
import com.openlattice.chronicle.data.CaptureWindow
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
import com.openlattice.chronicle.collection.IosBatteryEvent
import com.openlattice.chronicle.collection.IosMotionActivitySample
import com.openlattice.chronicle.collection.IosNetworkPathEvent
import com.openlattice.chronicle.collection.IosPedometerBin
import com.openlattice.chronicle.collection.IosScreenStateEvent
import com.openlattice.chronicle.collection.IosSoundClassificationWindow
import com.openlattice.chronicle.collection.IosUserIdentificationPrompt
import com.openlattice.chronicle.notifications.StudyNotificationSettings
import com.openlattice.chronicle.services.enrollment.EnrollmentService
import com.openlattice.chronicle.services.studies.CollectionUploadRequest
import com.openlattice.chronicle.services.studies.StudyComplianceService
import com.openlattice.chronicle.sources.IOSDevice
import com.openlattice.chronicle.sources.SourceDeviceType
import com.openlattice.chronicle.storage.AndroidSensorAvailabilityRepository
import com.openlattice.chronicle.storage.StorageResolver
import com.openlattice.chronicle.study.StudySettingType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assume.assumeNotNull
import org.junit.Test
import org.mockito.Mockito
import com.openlattice.chronicle.services.upload.StorageIngestFixtures.fixture
import com.openlattice.chronicle.services.upload.StorageIngestFixtures.installConversionView
import com.openlattice.chronicle.services.upload.StorageIngestFixtures.releaseSpan
import java.io.File
import java.sql.DriverManager
import java.sql.Statement
import java.time.OffsetDateTime
import java.util.UUID
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class StorageIngestTest {
    @Test fun retainsNativeIdAndSubMicrosecondClock() {
        val clock = OffsetDateTime.parse("2026-07-01T12:00:00.123456789+05:45")
        val generated = IngestRow("old-key", clock).recordId()
        assertEquals(7, generated.version())
        assertEquals(2, generated.variant())
        assertEquals(clock.toInstant().toEpochMilli(), generated.mostSignificantBits ushr 16)
        val row = IngestRow(generated.toString(), clock)
        assertEquals(generated, row.recordId())
        assertEquals(789, row.fields["recorded_ns"])
        assertEquals(20700, row.fields["offset_seconds"])
        assertEquals("2026-07-01T12:00:00.123456+05:45", row.fields["recorded_at"])
    }

    /** Empty disposable encrypted storage fixture after control.sql and the V/R scripts. */
    @Test fun uploadsFixturesAndRejectsChangedRetries() {
        val port = System.getenv("SENSOR_FIXTURE_PORT")
        assumeNotNull(port)
        val url = "jdbc:postgresql://127.0.0.1:${port.toInt()}/chronicle?socketTimeout=30"
        DriverManager.getConnection(url, "chronicle", System.getenv("SENSOR_FIXTURE_PASSWORD")).use { db ->
            db.autoCommit = false
            val study = UUID.randomUUID()
            val device = UUID.randomUUID()
            val request = CollectionUploadRequest(study, "fixture", device, 7, 12)
            db.createStatement().use { sql ->
                seedIngestFixture(sql, study, device)
                fun writer() = StorageIngest(db, request, 800, 320)
                val battery = fixture<Array<BatterySample>>("battery-telemetry").toList()
                db.commit()
                sql.executeFixture("SELECT set_config('app.authorized_studies', ?, true); SET LOCAL ROLE chronicle_app", study)
                checkBatteryReplays(sql, ::writer, battery)
                val diagnostics = UploadDiagnosticsUploadService(Mockito.mock(StorageResolver::class.java))
                repeat(2) { uploadEveryFixture(::writer, diagnostics) }
                checkFixtureUploads(sql, ::writer, battery)
                val iosId = UUID.randomUUID()
                repeat(2) { attempt -> registerIosDevice(sql, study, iosId, attempt) }
                checkSensorAvailability(sql, ::writer, study, device)
                runRetryChecks(sql, ::writer, diagnostics)
                checkCompliance(sql, study, device, iosId)
                db.rollback()

                // Independent connections compete for the first insert and replay across transactions.
                raceFirstBatteryInserts(url, request, battery)
                assertEquals(battery.size, sql.countOf("SELECT count(*) FROM android_battery_readings"))
                assertEquals(1000, sql.countOf("SELECT count(*) FROM uploads WHERE family = 5"))
                assertEquals(999, sql.countOf("SELECT count(*) FROM uploads WHERE records_stored = 0 AND records_duplicate > 0"))
            }
        }
    }

    private fun Statement.countOf(query: String) = executeQuery(query).use { it.next(); it.getInt(1) }

    private fun seedIngestFixture(sql: Statement, study: UUID, device: UUID) {
        sql.execute("""
            ALTER TABLE devices ADD COLUMN model text, ADD COLUMN os_version text,
                ADD COLUMN source_device jsonb, ADD COLUMN device_token text, ADD COLUMN activated_at timestamptz;
            GRANT SELECT (activated_at, device_type) ON devices TO chronicle_app;
            GRANT INSERT, UPDATE ON devices TO chronicle_app;
            CREATE POLICY fixture_device_insert ON devices FOR INSERT WITH CHECK (true);
            CREATE TABLE android_device_capabilities (
                study_id uuid, participant_id text, random_device_id uuid, available_sensors text[],
                screen_width_pixels integer, screen_height_pixels integer, screen_density_dpi integer,
                display_rotation integer, screen_xdpi real, screen_ydpi real, interaction_pointer_capture_capability text,
                reported_at timestamptz, PRIMARY KEY (study_id, participant_id, random_device_id)
            );
            GRANT SELECT, INSERT, UPDATE ON android_device_capabilities TO chronicle_app;
            CREATE TABLE chronicle_storage_history (baseline text);
            INSERT INTO chronicle_storage_history VALUES ('pg19-1');
            CREATE TABLE participant_purge_cutoffs(study_id uuid, participant_block_token text, cutoff_at timestamptz);
            CREATE TABLE upload_diagnostic_erasures(study_id uuid, participant_block_token text, event_id uuid);
            CREATE TABLE data_deletion_operations(study_id uuid, participant_id text, participant_block_token text,
                mode text, status text, started_at timestamptz, completed_at timestamptz);
            CREATE FUNCTION chronicle_participant_block_token(uuid,text) RETURNS text LANGUAGE sql AS 'SELECT $2';
            GRANT SELECT ON participant_purge_cutoffs, chronicle_storage_history, upload_diagnostic_erasures,
                data_deletion_operations TO chronicle_app;
            INSERT INTO studies(study_id, settings) VALUES ('$study',
                '{"DataCollection":{"android":{"sources":{"android_sensor_accelerometer":{"enabled":true}}}}}');
            INSERT INTO study_participants(study_id,participant_id) VALUES ('$study','fixture');
            INSERT INTO devices(study_id,participant_id,random_device_id) VALUES ('$study','fixture','$device');
            SET LOCAL app.authorized_studies = '$study';
            SELECT chronicle_sensor_partitions_ensure(study_key) FROM studies WHERE study_id = '$study';
            SET LOCAL ROLE chronicle_app;
        """)
    }

    private fun checkBatteryReplays(sql: Statement, writer: () -> StorageIngest, battery: List<BatterySample>) {
        val db = sql.connection
        val before = db.setSavepoint()
        writer().batterySample(battery)
        db.rollback(before)
        assertEquals(0, sql.countOf("SELECT count(*) FROM uploads"))
        assertEquals(0, sql.countOf("SELECT count(*) FROM client_record_ids"))
        val batch = parseIosBattery(batteryWireBytes())
        assertEquals(1, writer().storeBattery(batch))
        assertEquals(1, writer().storeBattery(batch)) // Accepted replay, no second row.
        sql.executeQuery("""
            SELECT level, recorded_ns, offset_seconds FROM ios_battery_readings JOIN builds USING (build_id)
            WHERE platform='ios' AND distribution='research' AND version='1.0 (102)' AND build_number='102'
        """).use { result ->
            check(result.next())
            assertEquals(0.37f.toDouble().toRawBits(), result.getDouble(1).toRawBits())
            assertEquals(789, result.getInt(2))
            assertEquals(20700, result.getInt(3))
            check(!result.next())
        }
        assertThrows(UploadRowRejectedException::class.java) {
            writer().storeBattery(batch.copy(buildNumber = "103"))
        }
        db.rollback(before)
        checkNativeRetries(sql, writer, battery.first())
        db.rollback(before)
    }

    private fun uploadEveryFixture(writer: () -> StorageIngest, diagnostics: UploadDiagnosticsUploadService) {
        writer().batterySample(fixture<Array<BatterySample>>("battery-telemetry").toList())
        writer().androidInteractionEvent(fixture<Array<AndroidInteractionEvent>>("interaction-events").toList())
        writer().androidAudioActivityEvent(fixture<Array<AndroidAudioActivityEvent>>("app-audio-activity").toList())
        writer().androidAudioContentEvent(fixture<Array<AndroidAudioContentEvent>>("app-audio-content").toList())
        writer().androidNotificationActivityEvent(fixture<Array<AndroidNotificationActivityEvent>>("notification-activity").toList())
        writer().androidSleepEvent(fixture<Array<AndroidSleepEvent>>("sleep-events").toList())
        writer().androidActivityRecognitionEvent(fixture<Array<AndroidActivityRecognitionEvent>>("activity-recognition").toList())
        writer().androidHealthMetricEvent(fixture<Array<AndroidHealthMetricEvent>>("health-metrics").toList())
        writer().androidConnectivityStateEvent(fixture<Array<AndroidConnectivityStateEvent>>("connectivity-state").toList())
        writer().androidAppNetworkUsageEvent(fixture<Array<AndroidAppNetworkUsageEvent>>("app-network-usage").toList())
        writer().androidDeviceSettingsEvent(fixture<Array<AndroidDeviceSettingsEvent>>("device-settings").toList())
        writer().iosScreenStateEvent(fixture<Array<IosScreenStateEvent>>("ios-screen-state").toList())
        writer().iosMotionActivitySample(fixture<Array<IosMotionActivitySample>>("ios-motion-activity").toList())
        writer().iosPedometerBin(fixture<Array<IosPedometerBin>>("ios-pedometer").toList())
        writer().iosBatteryEvent(fixture<Array<IosBatteryEvent>>("ios-battery").toList())
        writer().iosNetworkPathEvent(fixture<Array<IosNetworkPathEvent>>("ios-network-path").toList())
        writer().iosSoundClassificationWindow(fixture<Array<IosSoundClassificationWindow>>("ios-sound-classification").toList())
        writer().iosUserIdentificationPrompt(fixture<Array<IosUserIdentificationPrompt>>("ios-user-identification").toList())
        writer().screenTime(fixture("screen-time-usage"))
        writer().screenTime(fixture("screen-time-usage-v2"))
        val samples = fixture<Array<AndroidSensorSample>>("android-sensor-data").toList()
        writer().sensorSamples(samples, samples.size)
        val events = fixture<Array<ChronicleUsageEvent>>("android-usage-events").toList()
        writer().usageEvents(events, events.size + 1)
        diagnostics.uploadModern(writer(), fixture<Array<AndroidUploadDiagnosticEvent>>("android-upload-diagnostics").toList())
    }

    private fun checkFixtureUploads(sql: Statement, writer: () -> StorageIngest, battery: List<BatterySample>) {
        assertEquals(23, sql.countOf("SELECT count(DISTINCT family) FROM uploads"))
        assertEquals(23, sql.countOf("SELECT count(*) FROM uploads WHERE records_duplicate > 0 AND records_stored = 0"))
        assertEquals(2, sql.countOf("SELECT sum(records_rejected) FROM uploads"))
        assertEquals(46, sql.countOf("SELECT count(*) FROM uploads WHERE body_bytes=800 AND wire_bytes=320 AND decision_seq=12"))
        val original = fixture<ScreenTimeUsageEnvelope>("screen-time-usage")
        val richer = original.records.first().copy(id = UUID.randomUUID(), deviceModel = "iPad")
        writer().screenTime(original.copy(schemaVersion = 2, records = listOf(richer)))
        assertEquals(1, sql.countOf("SELECT count(*) FROM ios_screen_time_captures WHERE device_model = 'iPad'"))
        val changed = battery.first().copy(temperatureDeciC = battery.first().temperatureDeciC + 1)
        val refusal = assertThrows(UploadRowRejectedException::class.java) { writer().batterySample(listOf(changed)) }
        assertEquals(changed.id, refusal.rejectedRows.single().id)
        assertEquals(47, sql.countOf("SELECT count(*) FROM uploads"))
    }

    private fun registerIosDevice(sql: Statement, study: UUID, iosId: UUID, attempt: Int) {
        val ios = fixture<IOSDevice>("ios-device")
        val db = sql.connection
        val inserted = db.prepareStatement(EnrollmentService.insertDeviceSql(true)).use { ps ->
            listOf(study, iosId, "fixture", "Ios", "{}", "", ios.model, ios.version).forEachIndexed { i, v ->
                ps.setObject(i + 1, v)
            }
            ps.executeQuery().use { row -> check(row.next()); row.getBoolean(2) }
        }
        assertEquals(attempt == 0, inserted)
        val registration = CollectionUploadRequest(study, "fixture", iosId, null, null)
        StorageIngest(db, registration, 120, 90).receipt(15, 1, 1, if (inserted) 1 else 0)
    }

    private fun checkSensorAvailability(sql: Statement, writer: () -> StorageIngest, study: UUID, device: UUID) {
        val availability = fixture<AndroidDeviceSensorAvailability>("android-sensor-availability")
        val capabilities = AndroidSensorAvailabilityRepository(sql.connection)
        assertEquals(1, capabilities.upsert(study, "fixture", device, availability))
        writer().receipt(25, 1, 1, 1)
        assertEquals(availability.availableSensors, capabilities.listForStudy(study).single().availableSensors)
        assertEquals(25, sql.countOf("SELECT count(DISTINCT family) FROM uploads"))
    }

    private fun runRetryChecks(sql: Statement, writer: () -> StorageIngest, diagnostics: UploadDiagnosticsUploadService) {
        val db = sql.connection
        val retryPoint = db.setSavepoint()
        checkSensorRetries(sql, writer)
        StorageIngestDiagnosticChecks.checkDiagnosticRetries(sql, writer, diagnostics)
        db.rollback(retryPoint)
        StorageIngestDiagnosticChecks.checkIosDiagnostics(sql, writer, diagnostics)
        db.rollback(retryPoint)
        StorageIngestConvertedChecks.checkScreenEnvelope(sql, writer)
        db.rollback(retryPoint)
        StorageIngestConvertedChecks.checkScreenClockCollision(sql, writer)
        db.rollback(retryPoint)
        StorageIngestConvertedChecks.checkDiagnosticPrecision(sql, writer, diagnostics)
        db.rollback(retryPoint)
        StorageIngestConvertedChecks.checkConvertedEquivalence(sql, writer, diagnostics)
        db.rollback(retryPoint)
        StorageIngestConvertedChecks.checkCutoverRetries(sql, writer)
        db.rollback(retryPoint)
    }

    private fun raceFirstBatteryInserts(url: String, request: CollectionUploadRequest, battery: List<BatterySample>) {
        val start = CyclicBarrier(8)
        Executors.newFixedThreadPool(8).use { pool ->
            val tasks = List(8) {
                pool.submit {
                    DriverManager.getConnection(url, "chronicle", System.getenv("SENSOR_FIXTURE_PASSWORD")).use { peer ->
                        peer.createStatement().use {
                            it.executeFixture(
                                "SELECT set_config('app.authorized_studies', ?, false); SET ROLE chronicle_app", request.studyId,
                            )
                        }
                        peer.autoCommit = false
                        start.await(30, TimeUnit.SECONDS)
                        repeat(125) {
                            StorageIngest(peer, request, 800, 320).batterySample(battery)
                            peer.commit()
                        }
                    }
                }
            }
            tasks.forEach { it.get(180, TimeUnit.SECONDS) }
        }
    }

    private fun checkNativeRetries(sql: Statement, writer: () -> StorageIngest, battery: BatterySample) {
        val id = IngestRow("native", battery.timestamp).recordId().toString()
        val original = battery.copy(id = id)
        val moved = original.copy(timestamp = original.timestamp.plusSeconds(1))
        fun assertConflict(ingest: StorageIngest, sample: BatterySample) {
            val failure = assertThrows(UploadRowRejectedException::class.java) {
                ingest.batterySample(listOf(sample))
            }
            val rejected = failure.rejectedRows.single()
            assertEquals(id, rejected.id)
            assertEquals(UploadRowRejectionReason.CONTENT_DIFFERS, rejected.reason)
        }
        repeat(2) { assertEquals(1, writer().batterySample(listOf(original))) }
        assertConflict(writer(), moved)
        sql.queryFixture("""
            SELECT (SELECT count(*) FROM client_record_ids), (SELECT count(*) FROM uploads),
                   (SELECT count(*) FROM export_battery_telemetry WHERE sample_id = ?)
        """, id) { rows ->
            check(rows.next() && rows.getInt(1) == 0 && rows.getInt(2) == 2 && rows.getInt(3) == 1)
        }

        // The same key belongs to a different stream for another source or enrollment.
        val event = fixture<Array<AndroidInteractionEvent>>("interaction-events").first()
            .copy(id = id, timestamp = moved.timestamp)
        assertEquals(1, writer().androidInteractionEvent(listOf(event)))
        val other = writer().request.copy(randomDeviceId = UUID.randomUUID())
        sql.executeFixture("""
            INSERT INTO devices(study_id,participant_id,random_device_id,device_type)
            VALUES (?, 'fixture', ?, 'Android')
        """, other.studyId, other.randomDeviceId)
        fun peer() = StorageIngest(sql.connection, other, 800, 320)
        assertEquals(1, peer().batterySample(listOf(moved)))
        assertEquals(1, peer().batterySample(listOf(moved)))
        assertConflict(peer(), original)

        // Conversion can bind a historical client UUID to a different physical ID.
        // Re-seed its alias through the production conversion SQL.
        installConversionView(sql)
        sql.execute("""
            RESET ROLE;
            INSERT INTO v17_record_identity
                SELECT stream_id, record_id, client_id, NULL FROM client_record_ids
                JOIN android_battery_readings USING (stream_id, record_id);
            DELETE FROM client_record_ids WHERE stream_id IN (SELECT stream_id FROM v17_record_identity);
        """)
        sql.execute(File("src/main/resources/db/storage-transition/client-ids.sql").readText())
        sql.execute("SET LOCAL ROLE chronicle_app")
        assertEquals(1, peer().batterySample(listOf(moved)))
        assertConflict(peer(), original)
        assertConflict(peer(), moved.copy(timestamp = moved.timestamp.plusSeconds(1)))
        assertConflict(writer(), moved)
        sql.queryFixture("""
            SELECT count(*), count(DISTINCT random_device_id) FROM export_battery_telemetry WHERE sample_id = ?
        """, id) { rows -> check(rows.next() && rows.getInt(1) == 2 && rows.getInt(2) == 2) }
    }

    private fun checkSensorRetries(sql: Statement, writer: () -> StorageIngest) {
        val samples = fixture<Array<AndroidSensorSample>>("android-sensor-data")
        val original = samples.first()
        val new = original.copy(id = UUID.randomUUID())
        val different = new.copy(accuracy = 1)
        fun refused(first: AndroidSensorSample, second: AndroidSensorSample) {
            val failure = assertThrows(UploadRowRejectedException::class.java) {
                writer().sensorSamples(listOf(first, second), 2)
            }
            assertEquals(first.id.toString(), failure.rejectedRows.single().id)
        }
        refused(new, different)
        refused(different, new)
        refused(new, samples.last().copy(id = new.id))
        refused(original.copy(accuracy = 1), original)
        assertEquals(2, writer().sensorSamples(listOf(new, new), 2))
        assertEquals(2, writer().sensorSamples(listOf(new, new), 2))
        refused(different, different)
        sql.executeQuery("SELECT records_stored, records_duplicate FROM uploads WHERE family = 1 ORDER BY upload_id").use { rows ->
            val receipts = buildList { while (rows.next()) add(rows.getInt(1) to rows.getInt(2)) }
            assertEquals(listOf(samples.size to 0, 0 to samples.size, 1 to 1, 0 to 2), receipts)
        }
    }

    @Test fun diagnosticIntervalsAreHalfOpenAndScopedByKind() {
        val event = fixture<IosUploadDiagnostics>("ios-upload-diagnostics").events.single()
        val next = event.lastOccurredAt
        val adjacent = event.copy(id = IngestRow("next", next).recordId(), firstOccurredAt = next, lastOccurredAt = next.plusHours(1))
        checkBatchIntervals(listOf(adjacent, event, event.copy(issueCode = "APP_ANR")))
        val failure = assertThrows(UploadRowRejectedException::class.java) {
            checkBatchIntervals(listOf(adjacent, event.copy(lastOccurredAt = next.plusNanos(1))))
        }
        assertEquals(listOf(event.id.toString(), adjacent.id.toString()), failure.rejectedRows.map { it.id })
    }

    @Test fun processExitsOverlapOnlyWithinOneExitReason() {
        val event = fixture<IosUploadDiagnostics>("ios-upload-diagnostics").events.single()
        val memory = event.copy(issueCode = "PROCESS_EXIT", exitReason = "MEMORY_RESOURCE_LIMIT")
        val watchdog = memory.copy(id = IngestRow("watchdog", event.firstOccurredAt).recordId(), exitReason = "APP_WATCHDOG")
        checkBatchIntervals(listOf(memory, watchdog))
        val failure = assertThrows(UploadRowRejectedException::class.java) {
            checkBatchIntervals(listOf(memory, watchdog.copy(exitReason = memory.exitReason)))
        }
        assertEquals(setOf(memory.id.toString(), watchdog.id.toString()), failure.rejectedRows.mapTo(hashSetOf()) { it.id })
    }

    @Test fun releasedCaptureBoundsAreInclusiveAndPausesAreHalfOpen() {
        val span = releaseSpan()
        check(!span.intersects(CaptureWindow(span.firstCapturedAt.minusHours(3), span.firstCapturedAt)))
        check(span.intersects(CaptureWindow(span.firstCapturedAt.plusMinutes(5), span.lastCapturedAt.minusMinutes(5))))
        check(span.intersects(CaptureWindow(span.lastCapturedAt)))
        check(!span.intersects(CaptureWindow(span.lastCapturedAt.plusNanos(1))))
    }

    private fun checkCompliance(sql: Statement, study: UUID, device: UUID, revokedDevice: UUID) {
        val settings = mapOf(study to mapOf(StudySettingType.Notifications to StudyNotificationSettings("", "fixture")))
        fun receipts(platform: SourceDeviceType, appOnly: Boolean = false): List<String> {
            val query = StudyComplianceService.recentResearchUploadsSql(platform, settings, appOnly, modern = true)
            return sql.connection.prepareStatement("SELECT * FROM ($query) receipts WHERE participant_id = ANY(?)").use { ps ->
                ps.setArray(1, sql.connection.createArrayOf("text", arrayOf("fixture")))
                ps.executeQuery().use { rows ->
                    buildList {
                        while (rows.next()) {
                            assertEquals(study.toString(), rows.getString("study_id"))
                            add(rows.getString(if (platform == SourceDeviceType.Ios) "random_device_id" else "participant_id"))
                        }
                    }
                }
            }
        }
        assertEquals(listOf(device.toString()), receipts(SourceDeviceType.Ios))
        assertEquals(listOf("fixture"), receipts(SourceDeviceType.Android, appOnly = true))
        sql.execute("RESET ROLE; UPDATE android_usage_events SET app_package_name = 'android'; SET LOCAL ROLE chronicle_app")
        assertEquals(emptyList<String>(), receipts(SourceDeviceType.Android, appOnly = true))
        // Keep all duplicate-only uploads, registration, diagnostics and availability current.
        sql.execute("""
            RESET ROLE;
            UPDATE uploads SET received_at = now() - interval '2 days'
            WHERE records_stored > 0 AND family NOT IN (1, 15, 24, 25);
            SET LOCAL ROLE chronicle_app
        """)
        assertEquals(emptyList<String>(), receipts(SourceDeviceType.Ios))
        assertEquals(listOf("fixture"), receipts(SourceDeviceType.Android))
        sql.execute("RESET ROLE; DELETE FROM android_sensor_bursts; SET LOCAL ROLE chronicle_app")
        assertEquals(emptyList<String>(), receipts(SourceDeviceType.Android))

        sql.executeFixture("""
            RESET ROLE;
            ALTER TABLE studies ADD COLUMN lifecycle_status text DEFAULT 'ACTIVE';
            ALTER TABLE study_participants ADD COLUMN updated_at timestamptz DEFAULT now() - interval '3 days';
            CREATE TABLE study_limits (study_id uuid, study_ends_at timestamptz, data_expires_at timestamptz);
            CREATE TABLE api_keys (study_id uuid, participant_id text, random_device_id uuid, created_at timestamptz,
                                   is_revoked boolean, expires_at timestamptz);
            INSERT INTO api_keys VALUES
                (?, 'fixture', ?, now() - interval '2 days', false, now() + interval '1 day'),
                (?, 'fixture', ?, now() - interval '2 days', true, now() + interval '1 day');
            GRANT SELECT ON api_keys, study_limits TO chronicle_app;
            SET LOCAL ROLE chronicle_app
        """, study, device, study, revokedDevice)
        val grace = sql.queryFixture(StudyComplianceService.activeParticipantSourcesSql(settings, modern = true), 10, 0) { rows ->
            buildMap {
                while (rows.next()) put(rows.getObject("random_device_id", UUID::class.java), rows.getBoolean("grace_elapsed"))
            }
        }
        assertEquals(mapOf(device to true, revokedDevice to false), grace)
    }
}
