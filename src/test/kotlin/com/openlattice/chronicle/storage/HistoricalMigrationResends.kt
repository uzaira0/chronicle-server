package com.openlattice.chronicle.storage

import com.openlattice.chronicle.android.ChronicleUsageEvent
import com.openlattice.chronicle.android.UploadRowRejectionReason
import com.openlattice.chronicle.collection.AndroidUploadDiagnosticEvent
import com.openlattice.chronicle.collection.BatteryChargingState
import com.openlattice.chronicle.collection.BatteryHealth
import com.openlattice.chronicle.collection.BatteryPlugType
import com.openlattice.chronicle.collection.BatterySample
import com.openlattice.chronicle.collection.IosBatteryEvent
import com.openlattice.chronicle.collection.IosBatteryState
import com.openlattice.chronicle.collection.IosObservation
import com.openlattice.chronicle.services.studies.CollectionUploadRequest
import com.openlattice.chronicle.services.upload.ScreenTimeUsageEnvelope
import com.openlattice.chronicle.services.upload.ScreenTimeUsageRecord
import com.openlattice.chronicle.services.upload.ScreenTimeUsageRowKind
import com.openlattice.chronicle.services.upload.StorageIngest
import com.openlattice.chronicle.services.upload.UploadDiagnosticsUploadService
import com.openlattice.chronicle.services.upload.UploadRowRejectedException
import com.openlattice.chronicle.services.upload.batterySample
import com.openlattice.chronicle.services.upload.iosBatteryEvent
import com.openlattice.chronicle.services.upload.screenTime
import com.openlattice.chronicle.services.upload.usageEvents
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.mockito.Mockito
import java.sql.Connection
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/** The client side of resend-v17.sql. Only the migration may allocate identities and convert the rows. */
internal fun verifyConvertedResends(db: Connection) {
    fun id(suffix: Int) = UUID.fromString("00000000-0000-4000-8000-${suffix.toString().padStart(12, '0')}")
    val study = id(1)
    val android = id(2)
    val ios = id(3)
    val observed = OffsetDateTime.parse("2026-01-01T01:00Z")
    val received = observed.plusHours(1)
    val battery = BatterySample(id(14).toString(), OffsetDateTime.parse("2026-01-01T06:45:00.000000321+05:45"),
        "Asia/Kathmandu", 73, BatteryChargingState.CHARGING, BatteryPlugType.AC, 251, 4123, BatteryHealth.GOOD,
        "2026.01.01 (17)")
    val iosBattery = IosBatteryEvent(id(25), OffsetDateTime.parse("2026-01-01T06:45:00.123456500+05:45"),
        "Asia/Kathmandu", "2026.01.01 (17)", 0.64, IosBatteryState.unplugged, false, IosObservation.launch_snapshot)
    val usage = ChronicleUsageEvent("org.example", "Activity Paused", 2, observed, "Etc/UTC",
        "guest", "Example", clientEventId = id(15), usageIdentityVersion = 2, uncertainReread = true)
    val diagnostic = AndroidUploadDiagnosticEvent(id(16).toString(), observed.toLocalDate(), "SENSOR",
        "HTTP_SERVER_ERROR", 3, observed, observed, httpStatus = 503)
    val screen = ScreenTimeUsageRecord(id(21), ScreenTimeUsageRowKind.application, received, observed, received,
        "Etc/UTC", appName = "  Exact.Ö  ", bundleIdentifier = "org.example.ios", deviceModel = "FixturePhone",
        durationSeconds = 137, pickupCount = 4, notificationCount = 2)
    val diagnostics = UploadDiagnosticsUploadService(Mockito.mock(StorageResolver::class.java))
    db.createStatement().use { sql ->
        fun values(query: String) = sql.executeQuery(query).use { rows ->
            buildList { while (rows.next()) add(rows.getString(1)) }
        }
        // Snapshot all archive tables, all five targets, aliases, evidence and original receipts.
        val archive = values("SELECT tablename FROM pg_tables WHERE schemaname = 'chronicle_v17'")
        val protected = archive.map { "chronicle_v17.$it" } + listOf(
            "android_battery_readings", "android_usage_events", "upload_diagnostics", "ios_screen_time_captures",
            "ios_battery_readings", "screen_time_items", "client_record_ids", "streams",
        ) + listOf("record", "usage", "diagnostic", "screen_time").flatMap {
            listOf("v17_${it}_identity", "v17_${it}_evidence")
        }
        val lastUpload = values("SELECT max(upload_id) FROM uploads").single().toLong()
        fun snapshot() = (protected + "uploads").associateWith { table ->
            val filter = if (table == "uploads") "WHERE upload_id <= $lastUpload" else ""
            values("SELECT encode(sha256(record_send(t)), 'hex') FROM $table t $filter ORDER BY 1")
        }
        val original = snapshot()
        assertEquals(6, original.getValue("client_record_ids").size)
        db.withTransaction {
            sql.execute("SET LOCAL app.authorized_studies = '$study'; SET LOCAL ROLE chronicle_app")
            check(StorageLayout.isModern(db))
            assertEquals(listOf(14, 15, 16, 21, 25, 30).map { id(it).toString() }, values("""
                SELECT c.client_id FROM client_record_ids c JOIN export_historical_ids h
                    USING (stream_id, record_id, client_id) ORDER BY c.client_id
            """))
            fun writer(device: UUID) = StorageIngest(db, CollectionUploadRequest(study, "fixture", device, 7, 12), 300, 200)
            assertEquals(1, writer(android).batterySample(listOf(battery)))
            assertEquals(setOf(id(15)), writer(android).usageEvents(listOf(usage), 1))
            assertEquals(setOf(id(16)), diagnostics.uploadModern(writer(android), listOf(diagnostic)).acceptedIds)
            for (record in listOf(screen, screen.copy(id = id(22)))) {
                val envelope = ScreenTimeUsageEnvelope(2, received, listOf(record))
                assertEquals(1, writer(ios).screenTime(envelope))
            }
            // Prove the rounded V17 clock and its independently recovered remainder coexist.
            assertEquals(listOf(iosBattery.producerVersion), values("""
                SELECT h.producer_version FROM ios_battery_readings r
                JOIN export_historical_ids h USING (stream_id, record_id)
                JOIN time_zones z USING (zone_id)
                WHERE h.client_id = '${iosBattery.recordId}' AND z.name = 'Asia/Kathmandu'
                  AND r.recorded_at = '2026-01-01 01:00:00.123457Z' AND r.recorded_ns = 500
                  AND r.offset_seconds = 20700 AND r.level = 0.64::float8
            """))
            assertEquals(1, writer(ios).iosBatteryEvent(listOf(iosBattery)))
            for (changed in listOf(
                iosBattery.copy(producerVersion = "2026.01.01 (18)"),
                iosBattery.copy(zone = "Etc/UTC"),
                iosBattery.copy(level = Math.nextUp(0.64)),
                iosBattery.copy(recordedAt = iosBattery.recordedAt.plusNanos(1)),
                iosBattery.copy(recordedAt = iosBattery.recordedAt.plusNanos(1000)),
            )) {
                val refusal = assertThrows(UploadRowRejectedException::class.java) {
                    writer(ios).iosBatteryEvent(listOf(changed))
                }.rejectedRows.single()
                assertEquals(iosBattery.recordId.toString(), refusal.id)
                assertEquals(UploadRowRejectionReason.CONTENT_DIFFERS, refusal.reason)
            }
            db.commit()
        }
        assertEquals(listOf(5, 23, 24, 3, 3, 19).map { "$it/1/0/1/0" }, values("""
            SELECT concat_ws('/', family, records_sent, records_stored, records_duplicate, records_rejected)
            FROM uploads WHERE upload_id > $lastUpload ORDER BY upload_id
        """))
        // Complete only missing details, then roll back so the migration can still recheck the original bytes.
        db.withTransaction(rollbackOnSuccess = true) {
            sql.execute("SET LOCAL app.authorized_studies = '$study'; SET LOCAL ROLE chronicle_app")
            val pickup = observed.plusMinutes(1).plusNanos(123)
            val start = observed.plusMinutes(2).plusNanos(456)
            val end = observed.plusMinutes(3).plusNanos(789)
            val updated = received.minusMinutes(1).plusNanos(321)
            val app = screen.copy(screenTimeUpdatedAt = updated)
            val hour = screen.copy(id = id(30), rowKind = ScreenTimeUsageRowKind.DEVICE_HOUR,
                appName = null, bundleIdentifier = null, firstPickupAt = pickup,
                longestActivityStart = start, longestActivityEnd = end)
            fun resend(record: ScreenTimeUsageRecord) {
                record.requireDeviceHourValues()
                val envelope = ScreenTimeUsageEnvelope(2, received, listOf(record))
                val writer = StorageIngest(db, CollectionUploadRequest(study, "fixture", ios, 7, 12), 300, 200)
                assertEquals(1, writer.screenTime(envelope))
            }
            fun completedRows() = values("""
                SELECT encode(sha256(record_send(c)), 'hex') FROM ios_screen_time_captures c
                JOIN export_historical_ids h USING (stream_id, record_id)
                WHERE (h.client_id = '${app.id}' AND screen_time_updated_offset_seconds = 0 AND screen_time_updated_ns = 321)
                   OR (h.client_id = '${hour.id}' AND first_pickup_offset_seconds = 0 AND first_pickup_ns = 123
                       AND longest_activity_start_offset_seconds = 0 AND longest_activity_start_ns = 456
                       AND longest_activity_end_offset_seconds = 0 AND longest_activity_end_ns = 789)
                ORDER BY h.client_id
            """)
            resend(app)
            resend(hour)
            val completed = completedRows()
            assertEquals(2, completed.size)
            resend(app)
            resend(hour)
            assertEquals(completed, completedRows())
            val shifted = ZoneOffset.ofHours(2)
            for (changed in listOf(
                app.copy(screenTimeUpdatedAt = updated.withOffsetSameInstant(shifted)),
                hour.copy(firstPickupAt = pickup.withOffsetSameInstant(shifted)),
                hour.copy(longestActivityStart = start.withOffsetSameInstant(shifted)),
                hour.copy(longestActivityEnd = end.withOffsetSameInstant(shifted)),
            )) {
                val refusal = assertThrows(UploadRowRejectedException::class.java) { resend(changed) }.rejectedRows.single()
                assertEquals(changed.id.toString(), refusal.id)
                assertEquals(UploadRowRejectionReason.CONTENT_DIFFERS, refusal.reason)
                assertEquals(completed, completedRows())
            }
        }
        val after = snapshot()
        original.forEach { (table, rows) -> assertEquals(table, rows, after.getValue(table)) }
    }
}
