package com.openlattice.chronicle.services.upload

import com.geekbeast.mappers.mappers.ObjectMappers
import com.openlattice.chronicle.android.AndroidDeviceSensorAvailability
import com.openlattice.chronicle.android.AndroidSensorSample
import com.openlattice.chronicle.android.ChronicleUsageEvent
import com.openlattice.chronicle.android.UploadRowRejectionReason
import com.openlattice.chronicle.collection.AndroidReleaseDiagnostics
import com.openlattice.chronicle.collection.AndroidUploadDiagnosticEvent
import com.openlattice.chronicle.collection.CollectionPlatform
import com.openlattice.chronicle.collection.IosUploadDiagnostics
import com.openlattice.chronicle.collection.UploadReleaseSpan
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
import com.openlattice.chronicle.collection.IosNetworkInterface
import com.openlattice.chronicle.collection.IosNetworkPathEvent
import com.openlattice.chronicle.collection.IosPedometerBin
import com.openlattice.chronicle.collection.IosScreenStateEvent
import com.openlattice.chronicle.collection.IosSoundClassificationWindow
import com.openlattice.chronicle.collection.IosUserIdentificationPrompt
import com.openlattice.chronicle.notifications.StudyNotificationSettings
import com.openlattice.chronicle.services.enrollment.EnrollmentService
import com.openlattice.chronicle.services.studies.CollectionUploadRequest
import com.openlattice.chronicle.services.studies.CollectionHaltedException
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
import java.io.File
import java.sql.DriverManager
import java.sql.Statement
import java.time.OffsetDateTime
import java.util.UUID
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class StorageIngestTest {
    private val mapper = ObjectMappers.newJsonMapper()

    private inline fun <reified T> fixture(name: String): T =
        mapper.readValue(File("../chronicle-models/fixtures/payloads/$name/valid.json"), T::class.java)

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
                fun count(query: String) = sql.executeQuery(query).use { it.next(); it.getInt(1) }
                fun writer() = StorageIngest(db, request, 800, 320)
                val battery = fixture<Array<BatterySample>>("battery-telemetry").toList()
                db.commit()
                sql.execute("SET LOCAL app.authorized_studies = '$study'; SET LOCAL ROLE chronicle_app")
                val before = db.setSavepoint()
                writer().batterySample(battery)
                db.rollback(before)
                assertEquals(0, count("SELECT count(*) FROM uploads"))
                assertEquals(0, count("SELECT count(*) FROM client_record_ids"))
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
                checkNativeRetries(sql, ::writer, battery.first())
                db.rollback(before)
                val diagnostics = UploadDiagnosticsUploadService(Mockito.mock(StorageResolver::class.java))
                repeat(2) {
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
                assertEquals(23, count("SELECT count(DISTINCT family) FROM uploads"))
                assertEquals(23, count("SELECT count(*) FROM uploads WHERE records_duplicate > 0 AND records_stored = 0"))
                assertEquals(2, count("SELECT sum(records_rejected) FROM uploads"))
                assertEquals(46, count("SELECT count(*) FROM uploads WHERE body_bytes=800 AND wire_bytes=320 AND decision_seq=12"))
                val original = fixture<ScreenTimeUsageEnvelope>("screen-time-usage")
                val richer = original.records.first().copy(id = UUID.randomUUID(), deviceModel = "iPad")
                writer().screenTime(original.copy(schemaVersion = 2, records = listOf(richer)))
                assertEquals(1, count("SELECT count(*) FROM ios_screen_time_captures WHERE device_model = 'iPad'"))
                val changed = battery.first().copy(temperatureDeciC = battery.first().temperatureDeciC + 1)
                val refusal = assertThrows(UploadRowRejectedException::class.java) { writer().batterySample(listOf(changed)) }
                assertEquals(changed.id, refusal.rejectedRows.single().id)
                assertEquals(47, count("SELECT count(*) FROM uploads"))
                val ios = fixture<IOSDevice>("ios-device")
                val iosId = UUID.randomUUID()
                repeat(2) { attempt ->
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
                val availability = fixture<AndroidDeviceSensorAvailability>("android-sensor-availability")
                val capabilities = AndroidSensorAvailabilityRepository(db)
                assertEquals(1, capabilities.upsert(study, "fixture", device, availability))
                writer().receipt(25, 1, 1, 1)
                assertEquals(availability.screenHeightPixels, capabilities.listForStudy(study).single().screenHeightPixels)
                assertEquals(25, count("SELECT count(DISTINCT family) FROM uploads"))
                val retryPoint = db.setSavepoint()
                checkSensorRetries(sql, ::writer)
                checkDiagnosticRetries(sql, ::writer, diagnostics)
                db.rollback(retryPoint)
                checkIosDiagnostics(sql, ::writer, diagnostics)
                db.rollback(retryPoint)
                checkScreenEnvelope(sql, ::writer)
                db.rollback(retryPoint)
                checkScreenClockCollision(sql, ::writer)
                db.rollback(retryPoint)
                checkDiagnosticPrecision(sql, ::writer, diagnostics)
                db.rollback(retryPoint)
                checkConvertedEquivalence(sql, ::writer, diagnostics)
                db.rollback(retryPoint)
                checkCutoverRetries(sql, ::writer)
                db.rollback(retryPoint)
                checkCompliance(sql, study, device, iosId)
                db.rollback()

                // Independent connections compete for the first insert and replay across transactions.
                val start = CyclicBarrier(8)
                Executors.newFixedThreadPool(8).use { pool ->
                    val tasks = List(8) {
                        pool.submit {
                            DriverManager.getConnection(url, "chronicle", System.getenv("SENSOR_FIXTURE_PASSWORD")).use { peer ->
                                peer.createStatement().use {
                                    it.execute("SET app.authorized_studies = '$study'; SET ROLE chronicle_app")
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
                assertEquals(battery.size, count("SELECT count(*) FROM android_battery_readings"))
                assertEquals(1000, count("SELECT count(*) FROM uploads WHERE family = 5"))
                assertEquals(999, count("SELECT count(*) FROM uploads WHERE records_stored = 0 AND records_duplicate > 0"))
            }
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
        sql.executeQuery("""
            SELECT (SELECT count(*) FROM client_record_ids), (SELECT count(*) FROM uploads),
                   (SELECT count(*) FROM export_battery_telemetry WHERE sample_id = '$id')
        """).use { rows ->
            check(rows.next() && rows.getInt(1) == 0 && rows.getInt(2) == 2 && rows.getInt(3) == 1)
        }

        // The same key belongs to a different stream for another source or enrollment.
        val event = fixture<Array<AndroidInteractionEvent>>("interaction-events").first()
            .copy(id = id, timestamp = moved.timestamp)
        assertEquals(1, writer().androidInteractionEvent(listOf(event)))
        val other = writer().request.copy(randomDeviceId = UUID.randomUUID())
        sql.execute("""
            INSERT INTO devices(study_id,participant_id,random_device_id,device_type)
            VALUES ('${other.studyId}', 'fixture', '${other.randomDeviceId}', 'Android')
        """)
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
        sql.executeQuery("""
            SELECT count(*), count(DISTINCT random_device_id) FROM export_battery_telemetry WHERE sample_id = '$id'
        """).use { rows -> check(rows.next() && rows.getInt(1) == 2 && rows.getInt(2) == 2) }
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

    private fun releaseSpan(): UploadReleaseSpan {
        val at = OffsetDateTime.parse("2026-07-01T02:00:00.000000123Z")
        return UploadReleaseSpan(IngestRow("span", at).recordId(), at, at.minusHours(2), at.minusHours(1),
            "ios_screen_time", 2, "0/20", "123", 1)
    }

    @Test fun releasedCaptureBoundsAreInclusiveAndPausesAreHalfOpen() {
        val span = releaseSpan()
        check(!span.intersects(CaptureWindow(span.firstCapturedAt.minusHours(3), span.firstCapturedAt)))
        check(span.intersects(CaptureWindow(span.firstCapturedAt.plusMinutes(5), span.lastCapturedAt.minusMinutes(5))))
        check(span.intersects(CaptureWindow(span.lastCapturedAt)))
        check(!span.intersects(CaptureWindow(span.lastCapturedAt.plusNanos(1))))
    }

    private fun checkIosDiagnostics(sql: Statement, writer: () -> StorageIngest, service: UploadDiagnosticsUploadService) {
        val batch = fixture<IosUploadDiagnostics>("ios-upload-diagnostics")
        val event = batch.events.single()
        val counter = batch.lossCounts.single()
        fun upload(data: IosUploadDiagnostics) = service.uploadIos(writer(), data)
        assertThrows(CollectionHaltedException::class.java) { upload(batch) }
        sql.execute("UPDATE devices SET device_type = 'Ios', activated_at = '2026-06-01T00:00:00Z'")
        repeat(2) { assertEquals(setOf(event.id), upload(batch).acceptedIds) }
        val changed = event.copy(count = 9)
        val overlapping = event.copy(id = IngestRow("overlap", event.firstOccurredAt).recordId(),
            lastOccurredAt = event.lastOccurredAt.minusNanos(1))
        for (bad in listOf(changed, overlapping)) {
            val error = assertThrows(UploadRowRejectedException::class.java) { upload(batch.copy(events = listOf(bad))) }
            assertEquals(bad.id.toString(), error.rejectedRows.single().id)
        }
        val newer = counter.copy(counterSequence = 2, lossCount = 10)
        upload(batch.copy(events = emptyList(), lossCounts = listOf(newer)))
        upload(batch)
        assertThrows(UploadRowRejectedException::class.java) { upload(batch.copy(lossCounts = listOf(newer.copy(lossCount = 11)))) }
        sql.executeQuery("SELECT loss_count, counter_sequence FROM upload_loss_counts").use {
            check(it.next())
            assertEquals(10L, it.getLong(1))
            assertEquals(2L, it.getLong(2))
            check(!it.next())
        }
        sql.executeQuery("SELECT occurrence_count FROM upload_diagnostics JOIN uploads USING (upload_id) WHERE family = 26").use {
            check(it.next())
            assertEquals(event.count, it.getInt(1))
            check(!it.next())
        }
        sql.execute("""
            RESET ROLE;
            ALTER TABLE studies ADD COLUMN lifecycle_status text DEFAULT 'ACTIVE', ADD COLUMN collection_closed_at timestamptz,
                ADD COLUMN closed_capture_windows tstzmultirange DEFAULT '{}';
            ALTER TABLE study_participants ADD COLUMN closed_capture_windows tstzmultirange DEFAULT '{}',
                ADD COLUMN capture_cutoff_at timestamptz;
            CREATE TABLE study_limits (study_id uuid, study_ends_at timestamptz);
            GRANT SELECT ON study_limits TO chronicle_app;
            SET LOCAL ROLE chronicle_app;
        """)
        val span = sql.executeQuery("SELECT system_identifier, timeline, current_lsn::text FROM public.chronicle_coverage()").use {
            check(it.next())
            releaseSpan().copy(acceptSystemIdentifier = it.getLong(1).toULong().toString(),
                acceptTimeline = it.getInt(2), acceptMark = it.getString(3))
        }
        val mixed = batch.copy(releaseSpans = listOf(span))
        repeat(2) { assertEquals(setOf(event.id, span.id), upload(mixed).acceptedIds) }
        sql.executeQuery("SELECT count(*), sum(records_stored), sum(records_duplicate) FROM uploads WHERE family=26 AND records_sent=2").use {
            check(it.next())
            assertEquals(listOf(2, 1, 3), (1..3).map(it::getInt))
        }
        val changedSpan = assertThrows(UploadRowRejectedException::class.java) {
            upload(mixed.copy(releaseSpans = listOf(span.copy(rowCount = 3))))
        }
        assertEquals(span.id.toString(), changedSpan.rejectedRows.single().id)
        assertThrows(UploadRowRejectedException::class.java) {
            upload(mixed.copy(releaseSpans = listOf(span.copy(source = "ios_healthkit"))))
        }
        sql.executeQuery("SELECT row_count, released_ns, verdict FROM release_spans").use {
            check(it.next())
            assertEquals(2, it.getInt(1))
            assertEquals(123, it.getInt(2))
            check(it.getObject(3) == null && !it.next())
        }
        val cutoff = event.firstOccurredAt.plusMinutes(5)
        fun afterPurge(data: IosUploadDiagnostics) = writer().persistDiagnostics(CollectionPlatform.ios, data.events,
            data.lossCounts, data.releaseSpans, event.firstOccurredAt, cutoff)
        assertThrows(UploadRowRejectedException::class.java) { afterPurge(batch) }
        val discarded = afterPurge(mixed.copy(lossCounts = emptyList()))
        assertEquals(setOf(event.id, span.id), discarded.discardedIds)
        checkAndroidRelease(sql, writer, service, span)
    }

    private fun checkAndroidRelease(
        sql: Statement, writer: () -> StorageIngest, service: UploadDiagnosticsUploadService, proof: UploadReleaseSpan,
    ) {
        val fixture = fixture<AndroidReleaseDiagnostics>("android-release-diagnostics")
        val span = fixture.releaseSpans.single().copy(acceptMark = proof.acceptMark, acceptTimeline = proof.acceptTimeline,
            acceptSystemIdentifier = proof.acceptSystemIdentifier, coveredThroughAtRelease = null)
        val batch = fixture.copy(releaseSpans = listOf(span))
        fun upload(data: AndroidReleaseDiagnostics) = service.uploadAndroidRelease(writer(), data)
        assertThrows(CollectionHaltedException::class.java) { upload(batch) }
        sql.execute("UPDATE devices SET device_type = 'Android' WHERE device_id = ${writer().device}")
        repeat(2) { assertEquals(setOf(span.id), upload(batch).acceptedIds) }
        assertEquals(emptySet<UUID>(), upload(batch.copy(releaseSpans = emptyList())).acceptedIds)
        val changed = assertThrows(UploadRowRejectedException::class.java) {
            upload(batch.copy(releaseSpans = listOf(span.copy(rowCount = span.rowCount + 1))))
        }
        assertEquals(span.id.toString(), changed.rejectedRows.single().id)
        sql.executeQuery("""
            SELECT c.loss_count, r.row_count, b.platform, d.name FROM release_spans r
            JOIN uploads u USING (upload_id) JOIN streams s ON s.stream_id = r.stream_id
            JOIN sources d ON d.source_id = s.source_id JOIN builds b ON b.build_id = r.build_id
            JOIN upload_loss_counts c ON c.device_id = s.device_id AND c.source_id = r.source_id
            WHERE u.family = 27
        """).use {
            check(it.next())
            assertEquals(batch.lossCounts.single().lossCount, it.getLong(1))
            assertEquals(span.rowCount, it.getInt(2))
            assertEquals("android", it.getString(3))
            assertEquals("android_upload_diagnostics", it.getString(4))
            check(!it.next())
        }
    }

    private fun checkDiagnosticRetries(
        sql: Statement, writer: () -> StorageIngest, service: UploadDiagnosticsUploadService,
    ) {
        val base = fixture<Array<AndroidUploadDiagnosticEvent>>("android-upload-diagnostics").single()
        fun upload(vararg events: AndroidUploadDiagnosticEvent) = service.uploadModern(writer(), events.toList())
        val newer = base.copy(count = 5, httpStatus = 502, errorType = "ServerFailure")
        upload(newer)
        upload(newer)
        upload(base)
        val other = base.copy(id = IngestRow("native", base.firstOccurredAt).recordId().toString())
        upload(other)
        val moved = other.firstOccurredAt.plusSeconds(1)
        for (bad in listOf(
            other.copy(firstOccurredAt = moved, lastOccurredAt = moved),
            other.copy(issueCode = "TIMEOUT"), other.copy(moduleFamily = "BATTERY"),
            other.copy(day = other.day.plusDays(1)), other.copy(httpStatus = 501)
        )) {
            val failure = assertThrows(UploadRowRejectedException::class.java) { upload(newer.copy(count = 8), bad) }
            assertEquals(other.id, failure.rejectedRows.single().id)
        }
        sql.executeQuery("SELECT occurrence_count, http_status, error_type FROM upload_diagnostics ORDER BY upload_id").use { rows ->
            val values = buildList { while (rows.next()) add(Triple(rows.getInt(1), rows.getInt(2), rows.getString(3))) }
            assertEquals(listOf(Triple(5, 502, "ServerFailure"), Triple(base.count, base.httpStatus, null)), values)
        }
        sql.executeQuery("SELECT count(*), sum(records_stored) FROM uploads WHERE family = 24").use { rows ->
            check(rows.next())
            assertEquals(6, rows.getInt(1))
            assertEquals(2, rows.getInt(2))
        }
        val gap = base.copy(id = UUID.randomUUID().toString(), moduleFamily = "USAGE_LIFECYCLE",
            issueCode = "USAGE_HISTORY_EXPIRED", count = 1, httpStatus = null, errorType = null,
            lastOccurredAt = base.firstOccurredAt.plusDays(1), day = base.day.plusDays(11))
        repeat(2) { assertEquals(setOf(UUID.fromString(gap.id)), upload(gap).acceptedIds) }
        sql.executeQuery("""
            SELECT issue_code, first_occurred_at, last_occurred_at, diagnostic_day, occurrence_count
            FROM export_upload_diagnostics WHERE event_id = '${gap.id}'
        """).use { rows ->
            check(rows.next())
            assertEquals(gap.issueCode, rows.getString(1))
            assertEquals(gap.firstOccurredAt.toInstant(), rows.getTimestamp(2).toInstant())
            assertEquals(gap.lastOccurredAt.toInstant(), rows.getTimestamp(3).toInstant())
            assertEquals(gap.day.toString(), rows.getString(4))
            assertEquals(1, rows.getInt(5))
            check(!rows.next())
        }
        sql.executeQuery("SELECT count(*) FROM upload_loss_counts WHERE reason = 8").use { rows ->
            check(rows.next())
            assertEquals(0, rows.getInt(1))
        }
    }

    private fun installConversionView(sql: Statement) {
        // Populate the identity columns consumed by the real conversion view, without archive access.
        sql.execute("""
            RESET ROLE;
            CREATE SCHEMA chronicle_v17;
            INSERT INTO chronicle_storage_history VALUES ('v17-converted'), ('v17-cutover-approved');
            CREATE TABLE v17_record_identity(stream_id bigint, record_id uuid, original_id text, producer_version text);
            CREATE TABLE v17_diagnostic_identity(stream_id bigint, record_id uuid, event_id text);
            CREATE TABLE v17_usage_identity(stream_id bigint, record_id uuid, client_event_id text);
            CREATE TABLE v17_screen_time_identity(stream_id bigint, record_id uuid, client_record_id uuid,
                had_first_pickup boolean, had_longest_activity boolean, had_screen_time_update boolean);
            INSERT INTO v17_record_identity
                SELECT stream_id, record_id, client_id, '1.0 (7)' FROM client_record_ids
                JOIN ios_battery_readings USING (stream_id, record_id);
            INSERT INTO v17_record_identity
                SELECT stream_id, record_id, client_id, '1.0 (7)' FROM client_record_ids
                JOIN ios_network_path_events USING (stream_id, record_id);
            INSERT INTO v17_diagnostic_identity
                SELECT stream_id, record_id, client_id FROM client_record_ids
                JOIN upload_diagnostics USING (stream_id, record_id);
            INSERT INTO v17_usage_identity
                SELECT stream_id, record_id, client_id FROM client_record_ids
                JOIN android_usage_events USING (stream_id, record_id);
            INSERT INTO v17_screen_time_identity
                SELECT stream_id, record_id, client_id::uuid, first_pickup_at IS NOT NULL,
                    longest_activity_start_at IS NOT NULL, screen_time_updated_at IS NOT NULL FROM client_record_ids
                JOIN ios_screen_time_captures USING (stream_id, record_id);
        """)
        sql.execute(File("src/main/resources/db/storage-transition/exports.sql").readText())
        sql.execute("SET LOCAL ROLE chronicle_app")
    }

    private fun checkScreenEnvelope(sql: Statement, writer: () -> StorageIngest) {
        val app = fixture<ScreenTimeUsageEnvelope>("screen-time-usage")
        val bundle = "org.example.unseen"
        val first = app.records.first().copy(id = UUID.randomUUID(), bundleIdentifier = bundle,
            appName = bundle, deviceModel = "iPad")
        val second = first.copy(id = UUID.randomUUID(), appName = null, deviceModel = null,
            screenTimeUpdatedAt = first.capturedAt.minusMinutes(1))
        fun send(records: List<ScreenTimeUsageRecord>) =
            writer().screenTime(app.copy(schemaVersion = 2, records = records))
        for (pair in listOf(listOf(first, second), listOf(second, first), listOf(first, second.copy(appName = bundle)))) {
            val point = sql.connection.setSavepoint()
            val conflict = listOf(first, second.copy(deviceModel = "iPhone"))
            val refused = assertThrows(UploadRowRejectedException::class.java) { send(conflict) }
            assertEquals(2, refused.rejectedRows.size)
            assertEquals(2, send(pair))
            assertEquals(2, send(pair))
            assertEquals(2, send(pair.reversed()))
            assertThrows(UploadRowRejectedException::class.java) { send(conflict.reversed()) }
            sql.executeQuery("""
                SELECT record_id, app_name, device_model, screen_time_updated_at
                FROM export_ios_screen_time_usage WHERE bundle_identifier = '$bundle'
            """).use { rows ->
                check(rows.next())
                assertEquals(pair.first().id, rows.getObject(1, UUID::class.java))
                assertEquals(pair.first().appName, rows.getString(2))
                assertEquals("iPad", rows.getString(3))
                assertEquals(second.screenTimeUpdatedAt!!.toInstant(), rows.getObject(4, OffsetDateTime::class.java).toInstant())
                check(!rows.next())
            }
            sql.executeQuery("SELECT records_stored, records_duplicate FROM uploads ORDER BY upload_id DESC LIMIT 3").use { rows ->
                val facts = buildList { while (rows.next()) add(rows.getInt(1) to rows.getInt(2)) }
                assertEquals(listOf(0 to 2, 0 to 2, 1 to 1), facts)
            }
            sql.connection.rollback(point)
        }
    }

    private fun checkScreenClockCollision(sql: Statement, writer: () -> StorageIngest) {
        val app = fixture<ScreenTimeUsageEnvelope>("screen-time-usage")
        val point = sql.connection.setSavepoint()
        for (stamp in listOf("2026-07-01T11:59:59.123456789Z", "2026-07-01T23:59:59.999999999Z")) {
            val clock = OffsetDateTime.parse(stamp)
            val bundle = "org.example.clocks"
            val original = app.records.first().copy(id = UUID.randomUUID(), capturedAt = clock, bundleIdentifier = bundle,
                screenTimeUpdatedAt = clock)
            val nearby = original.copy(id = UUID.randomUUID(), capturedAt = clock.plusNanos(1000))
            fun send(row: ScreenTimeUsageRecord) = writer().screenTime(app.copy(schemaVersion = 2, records = listOf(row)))
            // The converted physical row uses the same floor + residual as live inserts.
            send(original)
            installConversionView(sql)
            send(original)
            send(nearby)
            send(nearby)
            sql.executeQuery("""
                SELECT record_id, captured_at, screen_time_updated_at FROM export_ios_screen_time_usage WHERE bundle_identifier = '$bundle'
            """).use { rows ->
                val clocks = buildMap {
                    while (rows.next()) put(rows.getObject(1, UUID::class.java),
                        rows.getObject(2, OffsetDateTime::class.java).toInstant() to rows.getObject(3, OffsetDateTime::class.java).toInstant())
                }
                val expected = clock.plusNanos(500).toInstant().truncatedTo(java.time.temporal.ChronoUnit.MICROS)
                val floor = clock.toInstant().truncatedTo(java.time.temporal.ChronoUnit.MICROS)
                assertEquals(mapOf(original.id to (expected to expected), nearby.id to (expected to floor)), clocks)
            }
            sql.executeQuery("""
                SELECT recorded_at, recorded_ns FROM ios_screen_time_captures
                JOIN screen_time_items USING (stream_id, screen_time_item_id)
                WHERE bundle_identifier = '$bundle' ORDER BY recorded_at
            """).use { rows ->
                val instants = buildList {
                    while (rows.next()) add(rows.getObject(1, OffsetDateTime::class.java).toInstant().plusNanos(rows.getLong(2)))
                }
                assertEquals(listOf(clock.toInstant(), nearby.capturedAt.toInstant()), instants)
            }
            sql.connection.rollback(point)
        }
    }

    private fun checkDiagnosticPrecision(
        sql: Statement, writer: () -> StorageIngest, service: UploadDiagnosticsUploadService,
    ) {
        val base = fixture<Array<AndroidUploadDiagnosticEvent>>("android-upload-diagnostics").single()
        val at = base.firstOccurredAt.withNano(123456789)
        val original = base.copy(id = UUID.randomUUID().toString(), firstOccurredAt = at, lastOccurredAt = at)
        val rounded = sql.connection.prepareStatement("SELECT ?::timestamptz").use { ps ->
            ps.setObject(1, at)
            ps.executeQuery().use { rows -> check(rows.next()); rows.getObject(1, OffsetDateTime::class.java) }
        }
        assertEquals(123457000, rounded.nano)
        fun upload(event: AndroidUploadDiagnosticEvent) = service.uploadModern(writer(), listOf(event))
        upload(original.copy(firstOccurredAt = rounded, lastOccurredAt = rounded))
        assertThrows(UploadRowRejectedException::class.java) { upload(original) }
        installConversionView(sql)
        upload(original)
        upload(original.copy(count = 5, httpStatus = 502))
        upload(original)
        val moved = at.plusNanos(1000)
        assertThrows(UploadRowRejectedException::class.java) {
            upload(original.copy(count = 6, firstOccurredAt = moved, lastOccurredAt = moved))
        }
        assertThrows(UploadRowRejectedException::class.java) { upload(original.copy(count = 5, httpStatus = 500)) }
        sql.executeQuery("""
            SELECT occurrence_count, http_status, first_occurred_at, first_occurred_ns, last_occurred_at, last_occurred_ns
            FROM upload_diagnostics JOIN client_record_ids USING (stream_id, record_id) WHERE client_id = '${original.id}'
        """).use { rows ->
            check(rows.next())
            assertEquals(5, rows.getInt(1))
            assertEquals(502, rows.getInt(2))
            for (clock in listOf(3, 5)) {
                assertEquals(rounded.toInstant(), rows.getObject(clock, OffsetDateTime::class.java).toInstant())
                assertEquals(0, rows.getInt(clock + 1))
            }
            check(!rows.next())
        }
        // A native row on a converted database still compares every nanosecond.
        val native = original.copy(id = UUID.randomUUID().toString())
        upload(native)
        upload(native.copy(count = 5))
        assertThrows(UploadRowRejectedException::class.java) {
            upload(native.copy(firstOccurredAt = at.plusNanos(1), lastOccurredAt = at.plusNanos(1)))
        }
    }

    private fun checkConvertedEquivalence(
        sql: Statement, writer: () -> StorageIngest, diagnostics: UploadDiagnosticsUploadService,
    ) {
        val template = fixture<ScreenTimeUsageEnvelope>("screen-time-usage")
        val bundle = "org.example.maps"
        val legacy = template.records.first().copy(id = UUID.randomUUID(), appName = bundle, bundleIdentifier = bundle)
        val sequenced = legacy.copy(id = UUID.randomUUID(), captureSequenceGeneration = UUID.randomUUID(), captureSequence = 1)
        val reduced = template.copy(records = listOf(legacy, sequenced))
        writer().screenTime(reduced)
        val before = sql.connection.setSavepoint()
        checkScreenLabels(sql, writer, reduced)
        sql.connection.rollback(before)

        // Capture the exact V17 JDBC round-trip, including the carry into the next second.
        val base = fixture<Array<IosBatteryEvent>>("ios-battery").first()
        val originals = listOf(123456499, 123456500, 123456789, 123456999, 999999999).map { nanos ->
            base.copy(recordId = UUID.randomUUID(), recordedAt = base.recordedAt.withNano(nanos))
        }
        val rounded = sql.connection.prepareStatement("SELECT ?::timestamptz").use { ps ->
            originals.map { original ->
                ps.setObject(1, original.recordedAt)
                val stored = ps.executeQuery().use { row -> check(row.next()); row.getObject(1, OffsetDateTime::class.java) }
                original.copy(recordedAt = stored)
            }
        }
        assertEquals(base.recordedAt.plusSeconds(1).toInstant(), rounded.last().recordedAt.toInstant())
        writer().iosBatteryEvent(rounded)
        val network = fixture<Array<IosNetworkPathEvent>>("ios-network-path").single().copy(
            interfaces = setOf(IosNetworkInterface.wifi, IosNetworkInterface.cellular),
        )
        sql.execute("RESET ROLE")
        for (row in originals) {
            assertEquals(1, sql.executeUpdate("""
                UPDATE ios_battery_readings r SET recorded_ns = ${row.recordedAt.nano % 1000}
                FROM client_record_ids c WHERE (c.stream_id, c.record_id) = (r.stream_id, r.record_id)
                AND c.client_id = '${row.recordId}'
            """))
        }
        sql.execute("""
            UPDATE ios_network_path_events SET interfaces = ARRAY[2,1]::smallint[];
            UPDATE upload_diagnostics SET occurrence_count = 5, http_status = 500;
            SET LOCAL ROLE chronicle_app
        """)
        assertThrows(UploadRowRejectedException::class.java) { writer().iosNetworkPathEvent(listOf(network)) }
        installConversionView(sql)
        checkScreenLabels(sql, writer, reduced)
        assertEquals(originals.size, writer().iosBatteryEvent(originals))
        for (delta in listOf(1L, 1000L)) {
            val changed = originals[2].copy(recordedAt = originals[2].recordedAt.plusNanos(delta))
            assertThrows(UploadRowRejectedException::class.java) { writer().iosBatteryEvent(listOf(changed)) }
        }
        assertEquals(1, writer().iosNetworkPathEvent(listOf(network)))
        assertThrows(UploadRowRejectedException::class.java) {
            writer().iosNetworkPathEvent(listOf(network.copy(interfaces = setOf(IosNetworkInterface.wifi))))
        }
        sql.executeQuery("SELECT interfaces = ARRAY[2,1]::smallint[] FROM ios_network_path_events").use {
            check(it.next() && it.getBoolean(1) && !it.next())
        }
        // V17 could retain the high count with stale error details. Do not guess which detail is newer.
        val report = fixture<Array<AndroidUploadDiagnosticEvent>>("android-upload-diagnostics").single()
        assertThrows(UploadRowRejectedException::class.java) {
            diagnostics.uploadModern(writer(), listOf(report.copy(count = 5, httpStatus = 502)))
        }
        sql.executeQuery("SELECT occurrence_count, http_status FROM upload_diagnostics").use {
            check(it.next() && it.getInt(1) == 5 && it.getInt(2) == 500 && !it.next())
        }
    }

    private fun checkScreenLabels(sql: Statement, writer: () -> StorageIngest, reduced: ScreenTimeUsageEnvelope) {
        val originals = reduced.records.map {
            it.copy(appName = null, screenTimeUpdatedAt = it.capturedAt.minusMinutes(1).withNano(123456789), deviceModel = "iPhone")
        }
        fun resend(vararg records: ScreenTimeUsageRecord) =
            writer().screenTime(reduced.copy(schemaVersion = 2, records = records.toList()))
        repeat(2) { assertEquals(2, resend(*originals.toTypedArray())) }
        sql.executeQuery("SELECT records_stored, records_duplicate FROM uploads ORDER BY upload_id DESC LIMIT 1").use {
            check(it.next() && it.getInt(1) == 0 && it.getInt(2) == 2)
        }
        assertEquals(1, resend(originals.first().copy(id = UUID.randomUUID())))
        assertEquals(2, writer().screenTime(reduced))
        for (record in originals) {
            for (changed in listOf(record.copy(appName = "Maps"), record.copy(bundleIdentifier = "other"),
                record.copy(categoryName = "Games"), record.copy(deviceModel = "iPad"),
                record.copy(screenTimeUpdatedAt = record.screenTimeUpdatedAt!!.withOffsetSameInstant(java.time.ZoneOffset.ofHours(2))))) {
                assertThrows(UploadRowRejectedException::class.java) { resend(changed) }
            }
        }
        sql.executeQuery("""
            SELECT count(*), bool_and((app_name = bundle_identifier AND device_model = 'iPhone'
                AND screen_time_updated_at = recorded_at - interval '1 minute' + interval '123456 microseconds'
                AND screen_time_updated_ns = 789) IS TRUE)
            FROM ios_screen_time_captures JOIN screen_time_items USING (stream_id, screen_time_item_id)
            WHERE bundle_identifier = 'org.example.maps'
        """).use { check(it.next() && it.getInt(1) == 2 && it.getBoolean(2)) }
        sql.executeQuery("""
            SELECT count(*) FROM export_ios_screen_time_usage WHERE bundle_identifier = 'org.example.maps'
                AND screen_time_updated_at = captured_at - interval '1 minute' + interval '123456 microseconds'
        """).use { check(it.next() && it.getInt(1) == 2) }
        sql.executeQuery("SELECT count(*) FROM screen_time_items WHERE bundle_identifier = 'org.example.maps'").use {
            check(it.next() && it.getInt(1) == 1)
        }
        // A different sequenced ID is an independent capture and retains the incoming label.
        assertEquals(1, resend(originals.last().copy(id = UUID.randomUUID())))
        sql.executeQuery("""
            SELECT count(*) FROM ios_screen_time_captures JOIN screen_time_items USING (stream_id, screen_time_item_id)
            WHERE bundle_identifier = 'org.example.maps' AND app_name IS NULL
        """).use { check(it.next() && it.getInt(1) == 1) }
    }

    private fun checkCutoverRetries(sql: Statement, writer: () -> StorageIngest) {
        val app = fixture<ScreenTimeUsageEnvelope>("screen-time-usage")
        val v2 = fixture<ScreenTimeUsageEnvelope>("screen-time-usage-v2")
        val usage = fixture<Array<ChronicleUsageEvent>>("android-usage-events").toList()
        val battery = fixture<Array<IosBatteryEvent>>("ios-battery").toList()
        val retry = app.records.first().copy(id = UUID.randomUUID())
        fun screen(row: ScreenTimeUsageRecord) = writer().screenTime(app.copy(records = listOf(row)))
        val shifted = retry.copy(capturedAt = retry.capturedAt.withOffsetSameInstant(java.time.ZoneOffset.ofHours(2)))
        // For a live row this hits the same unique key, but a changed offset is a real conflict.
        assertThrows(UploadRowRejectedException::class.java) { screen(shifted) }
        sql.execute("""
            RESET ROLE;
            INSERT INTO builds(platform, distribution, version, build_number) VALUES
                ('android', 'converted', 'archived', '42'), ('ios', 'converted', 'archived', '17');
            UPDATE ios_screen_time_captures SET offset_seconds = 3600, observation_start_offset_seconds = 3600,
                observation_end_offset_seconds = 3600, first_pickup_offset_seconds =
                    CASE WHEN first_pickup_at IS NOT NULL THEN 3600 END,
                build_id = (SELECT build_id FROM builds WHERE platform = 'ios' AND distribution = 'converted');
            UPDATE ios_battery_readings SET offset_seconds = 3600,
                build_id = (SELECT build_id FROM builds WHERE platform = 'ios' AND distribution = 'converted');
            UPDATE android_usage_events SET recorded_at = occurred_at + interval '1 hour', recorded_ns = 99,
                recorded_offset_seconds = 3600, offset_seconds = 3600, zone_provenance = 1,
                build_id = (SELECT build_id FROM builds WHERE platform = 'android' AND distribution = 'converted');
            INSERT INTO client_record_ids(stream_id, client_id, record_id)
                SELECT stream_id, record_id::text, record_id FROM android_usage_events ON CONFLICT DO NOTHING;
            SET LOCAL ROLE chronicle_app
        """)
        assertThrows(UploadRowRejectedException::class.java) { writer().iosBatteryEvent(battery) }
        assertThrows(UploadRowRejectedException::class.java) { writer().usageEvents(usage, usage.size) }
        installConversionView(sql)
        writer().iosBatteryEvent(battery)
        writer().usageEvents(usage, usage.size)
        writer().screenTime(app)
        writer().screenTime(v2)
        screen(retry)
        assertThrows(UploadRowRejectedException::class.java) {
            writer().iosBatteryEvent(listOf(battery.first().copy(producerVersion = "2.0")))
        }
        assertThrows(UploadRowRejectedException::class.java) {
            writer().usageEvents(listOf(usage.first().copy(appPackageName = "other")), 1)
        }
        assertThrows(UploadRowRejectedException::class.java) { screen(retry.copy(deviceModel = "other")) }
        assertThrows(UploadRowRejectedException::class.java) { screen(app.records.first().copy(durationSeconds = 1)) }
        val domain = app.records.last()
        val conflict = assertThrows(UploadRowRejectedException::class.java) {
            writer().screenTime(app.copy(schemaVersion = 2, records = listOf(
                domain.copy(deviceModel = "first"), domain.copy(id = UUID.randomUUID(), deviceModel = "second"),
            )))
        }
        assertEquals(2, conflict.rejectedRows.size)
        sql.executeQuery("""
            SELECT count(*), bool_and(records_stored = 0 AND records_duplicate = records_sent)
            FROM (SELECT * FROM uploads ORDER BY upload_id DESC LIMIT 5) retries
        """).use { rows -> check(rows.next() && rows.getInt(1) == 5 && rows.getBoolean(2)) }
        sql.executeQuery("""
            SELECT count(*), bool_and(offset_seconds = 3600 AND distribution = 'converted'
                AND (device_model IS NULL OR device_model NOT IN ('first', 'second')))
            FROM ios_screen_time_captures JOIN builds USING (build_id)
        """).use { rows -> check(rows.next() && rows.getInt(1) == app.records.size + v2.records.size && rows.getBoolean(2)) }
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

        sql.execute("""
            RESET ROLE;
            ALTER TABLE studies ADD COLUMN lifecycle_status text DEFAULT 'ACTIVE';
            ALTER TABLE study_participants ADD COLUMN updated_at timestamptz DEFAULT now() - interval '3 days';
            CREATE TABLE study_limits (study_id uuid, study_ends_at timestamptz);
            CREATE TABLE api_keys (study_id uuid, participant_id text, random_device_id uuid, created_at timestamptz,
                                   is_revoked boolean, expires_at timestamptz);
            INSERT INTO api_keys VALUES
                ('$study', 'fixture', '$device', now() - interval '2 days', false, now() + interval '1 day'),
                ('$study', 'fixture', '$revokedDevice', now() - interval '2 days', true, now() + interval '1 day');
            GRANT SELECT ON api_keys, study_limits TO chronicle_app;
            SET LOCAL ROLE chronicle_app
        """)
        sql.connection.prepareStatement(StudyComplianceService.activeParticipantSourcesSql(settings, modern = true)).use { ps ->
            ps.setInt(1, 10)
            ps.setInt(2, 0)
            val grace = ps.executeQuery().use { rows ->
                buildMap {
                    while (rows.next()) put(rows.getObject("random_device_id", UUID::class.java), rows.getBoolean("grace_elapsed"))
                }
            }
            assertEquals(mapOf(device to true, revokedDevice to false), grace)
        }
    }
}
