package com.openlattice.chronicle.services.upload

import com.openlattice.chronicle.services.delete.ServerSweepTestFixture
import com.openlattice.chronicle.storage.ChroniclePostgresTables.Companion.IOS_SCREEN_TIME_USAGE
import com.openlattice.chronicle.storage.PostgresColumns.Companion.UPLOADED_AT
import com.openlattice.chronicle.storage.ScreenTimeUsageCaptures
import java.time.OffsetDateTime
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test

/** What one upload stores in `ios_screen_time_usage`, against the migrated schema. */
class ScreenTimeUsageUploadServiceTest : ServerSweepTestFixture() {
    private val start = OffsetDateTime.parse("2026-06-24T01:00:00Z")
    private val end = start.plusHours(1)
    private val device = UUID.randomUUID()

    private fun app(name: String?, bundle: String? = null) = ScreenTimeUsageRecord(
        id = UUID.randomUUID(),
        rowKind = ScreenTimeUsageRowKind.application,
        capturedAt = end.plusMinutes(5),
        observationStart = start,
        observationEnd = end,
        timezoneIdentifier = "America/Santiago",
        appName = name,
        bundleIdentifier = bundle,
        categoryName = "Social",
        durationSeconds = 120,
    )

    private fun envelope(vararg records: ScreenTimeUsageRecord) = ScreenTimeUsageEnvelope(
        generatedAt = end,
        records = records.toList(),
    )

    private fun envelopeV2(vararg records: ScreenTimeUsageRecord) =
        envelope(*records).copy(schemaVersion = ScreenTimeUsageEnvelope.MAX_SCHEMA_VERSION)

    /** The whole phone's hour (ActivitySegment totals), as record schema 2 sends it. */
    private fun deviceHour() = ScreenTimeUsageRecord(
        id = UUID.randomUUID(),
        rowKind = ScreenTimeUsageRowKind.DEVICE_HOUR,
        capturedAt = end.plusMinutes(5),
        observationStart = start,
        observationEnd = end,
        timezoneIdentifier = "America/Santiago",
        durationSeconds = 1_800,
        firstPickupAt = start.plusMinutes(3),
        longestActivityStart = start.plusMinutes(10),
        longestActivityEnd = start.plusMinutes(25),
        pickupsWithoutAppCount = 2,
        screenTimeUpdatedAt = end.plusMinutes(4),
        deviceModel = "iPhone",
    )

    /** One category's hour (CategoryActivity.totalActivityDuration). */
    private fun categoryHour(name: String? = "Social") = ScreenTimeUsageRecord(
        id = UUID.randomUUID(),
        rowKind = ScreenTimeUsageRowKind.CATEGORY_HOUR,
        capturedAt = end.plusMinutes(5),
        observationStart = start,
        observationEnd = end,
        timezoneIdentifier = "America/Santiago",
        categoryName = name,
        durationSeconds = 900,
        screenTimeUpdatedAt = end.plusMinutes(4),
        deviceModel = "iPad",
    )

    private fun storedCount(study: UUID): Int = postgres.createConnection("").use { connection ->
        connection.prepareStatement("SELECT count(*) FROM ios_screen_time_usage WHERE study_id = ?").use {
            it.setObject(1, study)
            it.executeQuery().use { rows -> rows.next(); rows.getInt(1) }
        }
    }

    /** Every stored row of [study] by row kind, as column name to value. */
    private fun storedRows(study: UUID): Map<String, Map<String, Any?>> = postgres.createConnection("").use { connection ->
        connection.prepareStatement("SELECT * FROM ios_screen_time_usage WHERE study_id = ?").use {
            it.setObject(1, study)
            it.executeQuery().use { rows ->
                generateSequence {
                    if (!rows.next()) return@generateSequence null
                    val columns = (1..rows.metaData.columnCount).associate { index ->
                        rows.metaData.getColumnName(index) to rows.getObject(index)
                    }
                    rows.getString("row_kind") to columns
                }.toMap()
            }
        }
    }

    private fun withStudy(test: (UUID, ScreenTimeUsageUploadService) -> Unit) {
        val study = UUID.randomUUID()
        seed(study, PARTICIPANT)
        pool("screen-time-upload").use { test(study, ScreenTimeUsageUploadService(resolver(it))) }
    }

    private fun storedApps(study: UUID): List<String?> = postgres.createConnection("").use { connection ->
        connection.prepareStatement(
            "SELECT coalesce(app_name, web_domain) FROM ios_screen_time_usage WHERE study_id = ?",
        ).use {
            it.setObject(1, study)
            it.executeQuery().use { rows -> generateSequence { if (rows.next()) rows.getString(1) else null }.toList() }
        }
    }

    @Test fun everyRecordFieldIsStoredAsSent() = withStudy { study, service ->
        val record = app("Chronicle for Research").copy(notificationCount = 3, pickupCount = 4)
        assertEquals(1, service.upload(study, PARTICIPANT, device, envelope(record)))
        postgres.createConnection("").use { connection ->
            connection.prepareStatement("SELECT * FROM ios_screen_time_usage WHERE study_id = ?").use {
                it.setObject(1, study)
                it.executeQuery().use { row ->
                    row.next()
                    assertEquals(PARTICIPANT, row.getString("participant_id"))
                    assertEquals(device, row.getObject("random_device_id", UUID::class.java))
                    assertEquals(record.id, row.getObject("record_id", UUID::class.java))
                    assertEquals("application", row.getString("row_kind"))
                    assertEquals(record.capturedAt.toInstant(), row.getObject("captured_at", OffsetDateTime::class.java).toInstant())
                    assertEquals(start.toInstant(), row.getObject("observation_start", OffsetDateTime::class.java).toInstant())
                    assertEquals(end.toInstant(), row.getObject("observation_end", OffsetDateTime::class.java).toInstant())
                    assertEquals("America/Santiago", row.getString("timezone"))
                    assertEquals("Chronicle for Research", row.getString("app_name"))
                    assertEquals("a missing bundle id stays missing", null, row.getString("bundle_identifier"))
                    assertEquals(null, row.getString("web_domain"))
                    assertEquals("Social", row.getString("category_name"))
                    assertEquals(120, row.getInt("duration_seconds"))
                    assertEquals(3, row.getInt("notification_count"))
                    assertEquals(4, row.getInt("pickup_count"))
                    assertNotNull(row.getObject("uploaded_at"))
                }
            }
        }
    }

    /** An app row names an app and no domain; a web-domain row names a domain and no app. */
    @Test fun labelsContradictingTheRowKindRejectTheRow() = withStudy { study, service ->
        val web = app(null).copy(rowKind = ScreenTimeUsageRowKind.webDomain, webDomain = "example.com")
        listOf(
            app("Maps").copy(webDomain = "example.com"),
            app(null),
            app(" ", ""),
            web.copy(webDomain = null),
            web.copy(appName = "Safari"),
            web.copy(bundleIdentifier = "com.apple.mobilesafari"),
        ).forEach { invalid ->
            assertThrows(invalid.toString(), UploadRowRejectedException::class.java) {
                service.upload(study, PARTICIPANT, device, envelope(app("Instagram", "com.burbn.instagram"), invalid))
            }
        }
        assertEquals("a refused batch stores none of its rows", emptyList<String>(), storedApps(study))
        assertEquals(3, service.upload(study, PARTICIPANT, device,
            envelope(app("Instagram"), app(null, "com.burbn.instagram"), web)))
    }

    @Test fun deviceAndCategoryHoursStoreEverySchemaTwoColumn() = withStudy { study, service ->
        val device = deviceHour()
        val category = categoryHour()
        val app = app("Maps", "com.apple.Maps").copy(screenTimeUpdatedAt = end.plusMinutes(4), deviceModel = "iPhone")
        assertEquals(3, service.upload(study, PARTICIPANT, this.device, envelopeV2(device, category, app)))
        val stored = storedRows(study)
        fun instant(row: String, column: String) = (stored.getValue(row)[column] as? java.sql.Timestamp)?.toInstant()

        val deviceRow = stored.getValue("deviceHour")
        assertEquals(1_800, deviceRow["duration_seconds"])
        listOf("app_name", "bundle_identifier", "web_domain", "category_name").forEach {
            assertEquals("a device hour names nothing: $it", null, deviceRow[it])
        }
        assertEquals(device.firstPickupAt!!.toInstant(), instant("deviceHour", "first_pickup_at"))
        assertEquals(device.longestActivityStart!!.toInstant(), instant("deviceHour", "longest_activity_start"))
        assertEquals(device.longestActivityEnd!!.toInstant(), instant("deviceHour", "longest_activity_end"))
        assertEquals(2, deviceRow["pickups_without_app_count"])
        assertEquals(device.screenTimeUpdatedAt!!.toInstant(), instant("deviceHour", "screen_time_updated_at"))
        assertEquals("iPhone", deviceRow["device_model"])

        val categoryRow = stored.getValue("categoryHour")
        assertEquals("Social", categoryRow["category_name"])
        assertEquals(900, categoryRow["duration_seconds"])
        assertEquals("iPad", categoryRow["device_model"])
        listOf("first_pickup_at", "longest_activity_start", "longest_activity_end", "pickups_without_app_count").forEach {
            assertEquals("only a device hour carries $it", null, categoryRow[it])
        }
        assertEquals("iPhone", stored.getValue("application")["device_model"])
        assertEquals(app.screenTimeUpdatedAt!!.toInstant(), instant("application", "screen_time_updated_at"))

        // A retried capture of the hour totals conflicts on the capture key and writes nothing.
        assertEquals(3, service.upload(study, PARTICIPANT, this.device,
            envelopeV2(device.copy(id = UUID.randomUUID()), category.copy(id = UUID.randomUUID()), app)))
        assertEquals(3, storedCount(study))
    }

    /** A device hour names nothing; a category hour names only its category; device-only values stay on device hours. */
    @Test fun hourTotalsFollowTheirLabelAndColumnRules() = withStudy { study, service ->
        val valid = app("Instagram", "com.burbn.instagram")
        val device = deviceHour()
        listOf(
            device.copy(appName = "Maps"),
            device.copy(bundleIdentifier = "com.apple.Maps"),
            device.copy(webDomain = "example.com"),
            device.copy(categoryName = "Social"),
            categoryHour(null),
            categoryHour(" "),
            categoryHour().copy(appName = "Maps"),
            categoryHour().copy(bundleIdentifier = "com.apple.Maps"),
            categoryHour().copy(webDomain = "example.com"),
            categoryHour().copy(firstPickupAt = start),
            categoryHour().copy(pickupsWithoutAppCount = 1),
            valid.copy(longestActivityStart = start, longestActivityEnd = end),
            valid.copy(firstPickupAt = start),
            device.copy(longestActivityEnd = device.longestActivityStart),
            device.copy(longestActivityEnd = device.longestActivityStart!!.minusMinutes(1)),
            device.copy(longestActivityEnd = null),
            device.copy(longestActivityStart = null),
        ).forEach { invalid ->
            assertThrows(invalid.toString(), UploadRowRejectedException::class.java) {
                service.upload(study, PARTICIPANT, this.device, envelopeV2(valid, invalid))
            }
        }
        assertEquals("a refused batch stores none of its rows", emptyList<String>(), storedApps(study))
        assertEquals(2, service.upload(study, PARTICIPANT, this.device,
            envelopeV2(device.copy(longestActivityStart = null, longestActivityEnd = null, firstPickupAt = null), valid)))
    }

    /** Record schema 2 shapes need an envelope that declares schema 2; a schema-1 envelope keeps today's shape. */
    @Test fun schemaTwoRecordsNeedASchemaTwoEnvelope() = withStudy { study, service ->
        listOf(
            deviceHour(),
            categoryHour(),
            app("Maps").copy(deviceModel = "iPhone"),
            app("Maps").copy(screenTimeUpdatedAt = end),
        ).forEach { record ->
            assertThrows(record.toString(), UploadRowRejectedException::class.java) {
                service.upload(study, PARTICIPANT, device, envelope(record))
            }
        }
        assertEquals(emptyList<String>(), storedApps(study))
    }

    /** Selection rows have columns only in the PG19 layout; the V17 table refuses them rather than drop their counts. */
    @Test fun theLegacyLayoutRefusesSelectionRows() = withStudy { study, service ->
        val at = start.plusMinutes(7)
        val selection = ScreenTimeUsageRecord(UUID.randomUUID(), ScreenTimeUsageRowKind.SELECTION, end, at, at,
            "America/Santiago", durationSeconds = 0, selectedAppCount = 2, selectedCategoryCount = 0,
            selectedWebDomainCount = 1, selectionChangedAt = at)
        assertThrows(UploadRowRejectedException::class.java) {
            service.upload(study, PARTICIPANT, device, envelopeV2(app("Maps"), selection))
        }
        assertEquals(emptyList<String>(), storedApps(study))
    }

    /** A schema-1 envelope from an app that predates the hour totals is stored exactly as before. */
    @Test fun aSchemaOneEnvelopeIsStoredUnchanged() = withStudy { study, service ->
        val record = app("Maps", "com.apple.Maps").copy(notificationCount = 1, pickupCount = 0, durationSeconds = 0)
        assertEquals(1, service.upload(study, PARTICIPANT, device, envelope(record)))
        val row = storedRows(study).getValue("application")
        assertEquals(0, row["duration_seconds"])
        assertEquals(1, row["notification_count"])
        listOf(
            "first_pickup_at", "longest_activity_start", "longest_activity_end", "pickups_without_app_count",
            "screen_time_updated_at", "device_model",
        ).forEach { assertEquals("a schema-1 row leaves $it empty", null, row[it]) }
    }

    @Test fun appleLabelsWithMissingBundleIdsAndEmptyDomainsAreStored() = withStudy { study, service ->
        val application = app("Application")
        val web = app(null).copy(rowKind = ScreenTimeUsageRowKind.webDomain, webDomain = "")
        assertEquals(2, service.upload(study, PARTICIPANT, device, envelope(application, web)))
        assertEquals(setOf("Application", ""), storedApps(study).toSet())
    }

    /** An app hour as record schema 2 captures it, under [sequence] of one generation when given. */
    private fun original(name: String?, sequence: Long? = null) = app(name, "com.apple.Maps").copy(
        screenTimeUpdatedAt = end.plusMinutes(4), deviceModel = "iPhone",
        captureSequenceGeneration = sequence?.let { GENERATION }, captureSequence = sequence,
    )

    /**
     * The copy the iPhone app sends a server that stores only record schema 1 (chronicle-ios ScreenTimeUsageRecord
     * `projected(toSchema:)`): the same record ID and capture, no schema 2 values, and the bundle id as the app name
     * when Apple gave none.
     */
    private fun ScreenTimeUsageRecord.reduced() = copy(
        appName = if (rowKind == ScreenTimeUsageRowKind.application) appName ?: bundleIdentifier else appName,
        firstPickupAt = null, longestActivityStart = null, longestActivityEnd = null, pickupsWithoutAppCount = null,
        screenTimeUpdatedAt = null, deviceModel = null,
    )

    /** Every stored row of [study] in storage order, with its row version (xmin), which changes when the row is rewritten. */
    private fun storedVersions(study: UUID): List<Map<String, Any?>> = postgres.createConnection("").use { connection ->
        connection.prepareStatement(
            "SELECT xmin::text AS row_version, * FROM ios_screen_time_usage WHERE study_id = ? ORDER BY capture_order",
        ).use {
            it.setObject(1, study)
            it.executeQuery().use { rows ->
                generateSequence {
                    if (!rows.next()) return@generateSequence null
                    (1..rows.metaData.columnCount).associate { index ->
                        rows.metaData.getColumnName(index) to rows.getObject(index).let { value ->
                            if (value is ByteArray) value.toList() else value
                        }
                    }
                }.toList()
            }
        }
    }

    private fun instant(row: Map<String, Any?>, column: String) = (row[column] as? java.sql.Timestamp)?.toInstant()

    private val schemaTwoColumns = ScreenTimeUsageCaptures.SCHEMA_TWO_VALUES.map { it.name }

    /**
     * A schema-2 upload of the original of a row a schema-1 server stored in reduced form fills that row's schema 2
     * values and adds no row, for a legacy and a sequenced capture. Nothing else in the row changes.
     */
    @Test fun aSchemaTwoOriginalCompletesItsReducedRowWithoutAddingOne() = listOf(null, 1L).forEach { sequence ->
        withStudy { study, service ->
            val original = original("Maps", sequence)
            assertEquals(1, service.upload(study, PARTICIPANT, device, envelope(original.reduced())))
            val reduced = storedVersions(study).single()
            schemaTwoColumns.forEach { assertEquals("the reduced row has no $it", null, reduced[it]) }

            assertEquals(1, service.upload(study, PARTICIPANT, device, envelopeV2(original)))
            val completed = storedVersions(study).single()
            assertEquals("iPhone", completed["device_model"])
            assertEquals(original.screenTimeUpdatedAt!!.toInstant(), instant(completed, "screen_time_updated_at"))
            assertEquals("identity, times, zone, counts and uploaded_at stay as stored",
                reduced - schemaTwoColumns - "row_version", completed - schemaTwoColumns - "row_version")

            assertEquals(1, service.upload(study, PARTICIPANT, device, envelopeV2(original)))
            assertEquals("a repeated original rewrites nothing", listOf(completed), storedVersions(study))
        }
    }

    /** A stored value stays when a later copy of the capture carries another; only empty values are filled. */
    @Test fun aResentOriginalNeverReplacesAStoredValue() = withStudy { study, service ->
        val original = original("Maps", 1L)
        assertEquals(1, service.upload(study, PARTICIPANT, device, envelope(original.reduced())))
        assertEquals(1, service.upload(study, PARTICIPANT, device, envelopeV2(original.copy(screenTimeUpdatedAt = null))))
        val partial = storedVersions(study).single()
        assertEquals("iPhone", partial["device_model"])
        assertEquals(null, partial["screen_time_updated_at"])

        val differing = original.copy(deviceModel = "iPad", screenTimeUpdatedAt = end.plusMinutes(9))
        assertEquals(1, service.upload(study, PARTICIPANT, device, envelopeV2(differing)))
        val filled = storedVersions(study).single()
        assertEquals("the stored device model stays", "iPhone", filled["device_model"])
        assertEquals("the empty value is filled", differing.screenTimeUpdatedAt!!.toInstant(),
            instant(filled, "screen_time_updated_at"))

        assertEquals(1, service.upload(study, PARTICIPANT, device, envelopeV2(original)))
        assertEquals("a complete row is not rewritten", listOf(filled), storedVersions(study))
    }

    /**
     * When Apple gave no app name, the reduced copy carries the bundle id as the name and the original carries none.
     * [ScreenTimeUsageCaptures.WINDOW_ENTRY_SQL] reads the two as one label, so the original completes the stored row
     * instead of adding a second one, and the stored name stays: it is part of the stored identity, every grouped read
     * already reads it as no name, and rows from app versions before record schema 2 carry the same stand-in.
     */
    @Test fun anOriginalWithoutAppNameCompletesTheRowStoredUnderTheBundleId() = listOf(null, 1L).forEach { sequence ->
        withStudy { study, service ->
            val original = original(null, sequence)
            assertEquals("com.apple.Maps", original.reduced().appName)
            assertEquals(1, service.upload(study, PARTICIPANT, device, envelope(original.reduced())))
            assertEquals(1, service.upload(study, PARTICIPANT, device, envelopeV2(original)))
            val stored = storedVersions(study).single()
            assertEquals("com.apple.Maps", stored["app_name"])
            assertEquals("com.apple.Maps", stored["bundle_identifier"])
            assertEquals("iPhone", stored["device_model"])
            assertEquals(original.screenTimeUpdatedAt!!.toInstant(), instant(stored, "screen_time_updated_at"))
        }
    }

    /**
     * Completion stays inside one device's captures, and a sequenced capture with another record ID is another capture
     * even when its values are equal; both are stored as rows of their own and leave the reduced row as it was.
     */
    @Test fun onlyTheSameCaptureOfTheSameDeviceCompletesARow() = withStudy { study, service ->
        val original = original("Maps", 1L)
        assertEquals(1, service.upload(study, PARTICIPANT, device, envelope(original.reduced())))
        val reduced = storedVersions(study).single()
        assertEquals(1, service.upload(study, PARTICIPANT, UUID.randomUUID(), envelopeV2(original)))
        assertEquals(1, service.upload(study, PARTICIPANT, device,
            envelopeV2(original.copy(id = UUID.randomUUID(), captureSequence = 2))))
        val rows = storedVersions(study)
        assertEquals(3, rows.size)
        assertEquals(reduced, rows.first())
        assertEquals(listOf("iPhone", "iPhone"), rows.drop(1).map { it["device_model"] })
    }

    @Test fun everyColumnButTheReceiptInstantIsBoundOnce() {
        val bound = ScreenTimeUsageUploadService.BINDINGS.map { it.first.name }
        assertEquals(bound.distinct(), bound)
        assertEquals((IOS_SCREEN_TIME_USAGE.columns - UPLOADED_AT).map { it.name }.toSet() +
            ScreenTimeUsageCaptures.CAPTURE_SEQUENCE_GENERATION_COLUMN + ScreenTimeUsageCaptures.CAPTURE_SEQUENCE_COLUMN, bound.toSet())
    }

    @Test fun theTableHoldsTheWirePayloadAndStorageMetadata() {
        val columns = postgres.createConnection("").use { connection ->
            connection.prepareStatement(
                "SELECT column_name FROM information_schema.columns WHERE table_name = 'ios_screen_time_usage'",
            ).use { it.executeQuery().use { rows -> generateSequence { if (rows.next()) rows.getString(1) else null }.toSet() } }
        }
        assertEquals(
            setOf(
                "study_id", "participant_id", "random_device_id", "record_id", "row_kind", "captured_at",
                "observation_start", "observation_end", "timezone", "app_name", "bundle_identifier", "web_domain",
                "category_name", "duration_seconds", "notification_count", "pickup_count", "uploaded_at",
                "capture_labels_hash", "capture_order", "capture_sequence_generation", "capture_sequence",
                "first_pickup_at", "longest_activity_start", "longest_activity_end",
                "pickups_without_app_count", "screen_time_updated_at", "device_model",
            ),
            columns,
        )
    }

    /** [ScreenTimeUsageCaptures.sameCaptureSql] compares the other capture key columns with `=`, which never matches a NULL. */
    @Test fun theCaptureKeyColumnsComparedWithEqualsAreNotNull() {
        val nullable = postgres.createConnection("").use { connection ->
            connection.prepareStatement("""
                SELECT column_name FROM information_schema.columns
                WHERE table_name = 'ios_screen_time_usage' AND is_nullable = 'YES'
            """.trimIndent()).use { it.executeQuery().use { rows -> generateSequence { if (rows.next()) rows.getString(1) else null }.toSet() } }
        }
        assertEquals(ScreenTimeUsageCaptures.CAPTURE_KEY.map { it.name }.filter { it in nullable }.toSet(),
            ScreenTimeUsageCaptures.NULLABLE_CAPTURE_COLUMNS.map { it.name }.toSet())
    }

    @Test fun newerPhoneTimezoneDoesNotRefuseItsRecordOrItsNeighbor() = withStudy { study, service ->
        // A region name newer than this JVM's tzdb. The device's UTC instant and unrecognized name are preserved.
        val name = "America/Chronicle_Future"
        val futureZone = app("Maps").copy(timezoneIdentifier = name)
        assertEquals(2, service.upload(study, PARTICIPANT, device, envelope(futureZone, app("Calendar"))))
        assertEquals(setOf("Maps", "Calendar"), storedApps(study).toSet())
        postgres.createConnection("").use { connection ->
            connection.prepareStatement("SELECT timezone, captured_at FROM ios_screen_time_usage WHERE study_id = ? AND record_id = ?").use {
                it.setObject(1, study)
                it.setObject(2, futureZone.id)
                it.executeQuery().use { rows ->
                    assertTrue(rows.next())
                    assertEquals(name, rows.getString(1))
                    assertEquals(futureZone.capturedAt.toInstant(), rows.getObject(2, OffsetDateTime::class.java).toInstant())
                }
            }
        }
    }

    @Test fun malformedTimezoneStillRejectsTheRow() = withStudy { study, service ->
        assertThrows(UploadRowRejectedException::class.java) {
            service.upload(study, PARTICIPANT, device, envelope(app("Maps").copy(timezoneIdentifier = "Bad zone!")))
        }
        assertEquals(emptyList<String>(), storedApps(study))
    }

    @Test fun captureLabelHashesPreserveFieldBoundariesAndMissingValues() = withStudy { study, service ->
        val records = arrayOf(app("a", "bc"), app("ab", "c"), app("same"), app("same", ""))
        assertEquals(4, service.upload(study, PARTICIPANT, device, envelope(*records)))
        assertEquals(4, service.upload(study, PARTICIPANT, device,
            envelope(*records.map { it.copy(id = UUID.randomUUID()) }.toTypedArray())))
        assertEquals(4, storedApps(study).size)
    }

    private companion object {
        const val PARTICIPANT = "screen-time-service"
        val GENERATION: UUID = UUID.fromString("5f0c1d2e-3a4b-4c5d-8e6f-708192a3b4c5")
    }
}
