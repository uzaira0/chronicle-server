package com.openlattice.chronicle.services.upload

import com.openlattice.chronicle.testing.queryFixture
import com.openlattice.chronicle.android.ChronicleUsageEvent
import com.openlattice.chronicle.collection.AndroidUploadDiagnosticEvent
import com.openlattice.chronicle.collection.IosBatteryEvent
import com.openlattice.chronicle.collection.IosNetworkInterface
import com.openlattice.chronicle.collection.IosNetworkPathEvent
import com.openlattice.chronicle.services.upload.StorageIngestFixtures.fixture
import com.openlattice.chronicle.services.upload.StorageIngestFixtures.installConversionView
import java.sql.Statement
import java.time.OffsetDateTime
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows

/** Retries against converted (V17) rows run inside [StorageIngestTest.uploadsFixturesAndRejectsChangedRetries]. */
internal object StorageIngestConvertedChecks {
    fun checkScreenEnvelope(sql: Statement, writer: () -> StorageIngest) {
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

    fun checkScreenClockCollision(sql: Statement, writer: () -> StorageIngest) {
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

    fun checkDiagnosticPrecision(
        sql: Statement, writer: () -> StorageIngest, service: UploadDiagnosticsUploadService,
    ) {
        val base = fixture<Array<AndroidUploadDiagnosticEvent>>("android-upload-diagnostics").first()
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
        sql.queryFixture("""
            SELECT occurrence_count, http_status, first_occurred_at, first_occurred_ns, last_occurred_at, last_occurred_ns
            FROM upload_diagnostics JOIN client_record_ids USING (stream_id, record_id) WHERE client_id = ?
        """, original.id) { rows ->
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

    fun checkConvertedEquivalence(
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
        val rounded = roundThroughJdbc(sql, originals)
        assertEquals(base.recordedAt.plusSeconds(1).toInstant(), rounded.last().recordedAt.toInstant())
        writer().iosBatteryEvent(rounded)
        val network = fixture<Array<IosNetworkPathEvent>>("ios-network-path").single().copy(
            interfaces = setOf(IosNetworkInterface.wifi, IosNetworkInterface.cellular),
        )
        rewriteAsV17Rows(sql, originals)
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
        checkStaleDiagnosticDetails(sql, writer, diagnostics)
    }

    private fun roundThroughJdbc(sql: Statement, originals: List<IosBatteryEvent>): List<IosBatteryEvent> =
        sql.connection.prepareStatement("SELECT ?::timestamptz").use { ps ->
            originals.map { original ->
                ps.setObject(1, original.recordedAt)
                val stored = ps.executeQuery().use { row -> check(row.next()); row.getObject(1, OffsetDateTime::class.java) }
                original.copy(recordedAt = stored)
            }
        }

    private fun rewriteAsV17Rows(sql: Statement, originals: List<IosBatteryEvent>) {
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
            UPDATE upload_diagnostics SET occurrence_count = 5, http_status = 500 WHERE http_status IS NOT NULL;
            SET LOCAL ROLE chronicle_app
        """)
    }

    // V17 could retain the high count with stale error details. Do not guess which detail is newer.
    private fun checkStaleDiagnosticDetails(sql: Statement, writer: () -> StorageIngest, diagnostics: UploadDiagnosticsUploadService) {
        val report = fixture<Array<AndroidUploadDiagnosticEvent>>("android-upload-diagnostics").first()
        assertThrows(UploadRowRejectedException::class.java) {
            diagnostics.uploadModern(writer(), listOf(report.copy(count = 5, httpStatus = 502)))
        }
        sql.executeQuery("SELECT occurrence_count, http_status FROM upload_diagnostics WHERE http_status IS NOT NULL").use {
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
            for (changed in changedLabels(record)) {
                assertThrows(UploadRowRejectedException::class.java) { resend(changed) }
            }
        }
        checkStoredScreenLabels(sql)
        // A different sequenced ID is an independent capture and retains the incoming label.
        assertEquals(1, resend(originals.last().copy(id = UUID.randomUUID())))
        sql.executeQuery("""
            SELECT count(*) FROM ios_screen_time_captures JOIN screen_time_items USING (stream_id, screen_time_item_id)
            WHERE bundle_identifier = 'org.example.maps' AND app_name IS NULL
        """).use { check(it.next() && it.getInt(1) == 1) }
    }

    private fun changedLabels(record: ScreenTimeUsageRecord) = listOf(record.copy(appName = "Maps"),
        record.copy(bundleIdentifier = "other"), record.copy(categoryName = "Games"), record.copy(deviceModel = "iPad"),
        record.copy(screenTimeUpdatedAt = record.screenTimeUpdatedAt!!.withOffsetSameInstant(java.time.ZoneOffset.ofHours(2))))

    private fun checkStoredScreenLabels(sql: Statement) {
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
    }

    fun checkCutoverRetries(sql: Statement, writer: () -> StorageIngest) {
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
}
