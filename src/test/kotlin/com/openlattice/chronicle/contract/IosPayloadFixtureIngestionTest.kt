package com.openlattice.chronicle.contract

import com.openlattice.chronicle.collection.IosBatteryEvent
import com.openlattice.chronicle.collection.IosCollectionSource
import com.openlattice.chronicle.collection.IosMotionActivitySample
import com.openlattice.chronicle.collection.IosNetworkPathEvent
import com.openlattice.chronicle.collection.IosPedometerBin
import com.openlattice.chronicle.collection.IosScreenStateEvent
import com.openlattice.chronicle.collection.IosSoundClassificationWindow
import com.openlattice.chronicle.collection.IosUserIdentificationPrompt
import com.openlattice.chronicle.fixtures.FixtureFamily
import com.openlattice.chronicle.collection.IosSourceRecord
import com.openlattice.chronicle.contract.PayloadFixtureContext.SHARED_STUDY_ID
import com.openlattice.chronicle.contract.PayloadFixtureContext.family
import com.openlattice.chronicle.contract.PayloadFixtureContext.invalidFixtures
import com.openlattice.chronicle.contract.PayloadFixtureContext.mapper
import com.openlattice.chronicle.contract.PayloadFixtureContext.participantFor
import com.openlattice.chronicle.contract.PayloadFixtureContext.storageResolver
import com.openlattice.chronicle.contract.PayloadFixtureContext.validFixture
import com.openlattice.chronicle.services.upload.IosSourceUploadService
import com.openlattice.chronicle.services.upload.IosSourceUploadServices
import com.openlattice.chronicle.services.upload.ScreenTimeUsageEnvelope
import com.openlattice.chronicle.services.upload.ScreenTimeUsageRecord
import com.openlattice.chronicle.services.upload.ScreenTimeUsageRowKind
import com.openlattice.chronicle.services.upload.ScreenTimeUsageUploadService
import com.openlattice.chronicle.storage.rls.RLSFixtureContext
import com.openlattice.chronicle.util.RandomDeviceIdUtils
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.time.OffsetDateTime
import java.util.UUID

/**
 * The iOS payload fixture families against the real database (see [PayloadFixtureContext]): each iOS source other
 * than Screen Time through its own upload service into its own table, and both Screen Time record schemas into
 * ios_screen_time_usage with their capture key and delta projection.
 */
class IosPayloadFixtureIngestionTest {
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
    // The seven iOS source families: each through its own service into its own table
    // -------------------------------------------------------------------------

    /**
     * Every iOS source but Screen Time has one fixture family, one upload service and one table. valid.json is stored
     * once per record with its device time and zone as captured, a resend stores nothing new, and every invalid-*.json
     * is refused at decode and stores nothing.
     */
    @Test
    fun `ios source fixtures ingest through their own service into their own table`() {
        val services = IosSourceUploadServices(storageResolver)
        val families = PayloadFixtureContext.families.filter { family ->
            family.collectionSource?.let { IosCollectionSource.fromIdOrNull(it) } in services.bySource.keys
        }
        assertEquals("one fixture family per iOS source service", services.bySource.keys.map { it.id }.toSet(),
            families.mapNotNull { it.collectionSource }.toSet())
        val driven = listOf(
            assertSourceFamily(families, services.screenState, IosScreenStateEvent::class.java),
            assertSourceFamily(families, services.motionActivity, IosMotionActivitySample::class.java),
            assertSourceFamily(families, services.pedometer, IosPedometerBin::class.java),
            assertSourceFamily(families, services.battery, IosBatteryEvent::class.java),
            assertSourceFamily(families, services.networkPath, IosNetworkPathEvent::class.java),
            assertSourceFamily(families, services.soundClassification, IosSoundClassificationWindow::class.java),
            assertSourceFamily(families, services.userIdentification, IosUserIdentificationPrompt::class.java),
        )
        assertEquals("every iOS source service is driven once", services.bySource.keys, driven.toSet())
        assertEquals(driven.size, driven.toSet().size)
    }

    /**
     * One iOS source family through its own typed service: the registry names that service, its table and the record
     * class the service takes; valid.json is stored as sent and once, and each invalid fixture stores nothing.
     * Returns the source it drove.
     */
    private fun <T : IosSourceRecord> assertSourceFamily(
        families: List<FixtureFamily>,
        service: IosSourceUploadService<T>,
        recordClass: Class<T>,
    ): IosCollectionSource {
        val source = service.table.source
        val family = families.single { it.collectionSource == source.id }
        assertEquals("${family.family}: handler", service::class.java.simpleName, family.backendHandler)
        assertEquals("${family.family}: table", service.table.name, family.backendTable)
        assertEquals("${family.family}: record class", recordClass.name, family.jvmClass)
        val participantId = participantFor(family.family)
        val device = UUID.randomUUID()
        fun ingest(file: File): Int = service.upload(SHARED_STUDY_ID, participantId, device, decodeList(file, recordClass))

        val valid = validFixture(family.family)
        val sent = mapper.readTree(valid).associate { record ->
            record.path("recordId").asText() to
                (OffsetDateTime.parse(record.path("recordedAt").asText()).toInstant() to record.path("zone").asText())
        }
        assertEquals("${family.family}: the whole valid batch is stored", sent.size, ingest(valid))
        assertEquals("${family.family}: device time and zone are stored as captured", sent, storedTimes(service.table.name, participantId))
        assertEquals("${family.family}: a resend confirms every row", sent.size, ingest(valid))
        assertEquals("${family.family}: a resend stores nothing new", sent.size, scopedCount(service.table.name, SHARED_STUDY_ID, participantId))
        for (invalid in invalidFixtures(family.family)) {
            assertIngestionRejects(family.family, invalid) { ingest(it) }
            assertEquals("${family.family}: ${invalid.name} stores nothing", sent.size,
                scopedCount(service.table.name, SHARED_STUDY_ID, participantId))
        }
        return source
    }

    /** record_id -> (recorded_at instant, zone id) for one participant of [table]. */
    private fun storedTimes(table: String, participantId: String): Map<String, Pair<java.time.Instant, String>> =
        hds().connection.use { connection ->
            connection.prepareStatement("""
                SELECT record_id::text, recorded_at, timezone FROM $table WHERE study_id = ? AND participant_id = ?
            """.trimIndent()).use { statement ->
                statement.setObject(1, SHARED_STUDY_ID)
                statement.setString(2, participantId)
                statement.executeQuery().use { rows ->
                    buildMap {
                        while (rows.next()) {
                            put(rows.getString(1), rows.getObject(2, OffsetDateTime::class.java).toInstant() to rows.getString(3))
                        }
                    }
                }
            }
        }


    @Test
    fun `screen-time-usage fixtures ingest through ScreenTimeUsageUploadService`() {
        val registryEntry = family("screen-time-usage")
        val service = ScreenTimeUsageUploadService(storageResolver)
        assertEquals(
            "screen-time-usage: registry backendHandler drifted",
            service::class.java.simpleName,
            registryEntry.backendHandler,
        )
        val table = registryEntry.backendTable

        // The envelope DTO lives in chronicle-server (no chronicle-models jvmClass);
        // the fixture must decode with the server's hardened upload mapper.
        val valid = validFixture("screen-time-usage")
        val envelope = mapper.readValue(valid, ScreenTimeUsageEnvelope::class.java)
        val studyId = UUID.fromString(envelope.studyId)
        val participantId = envelope.participantId
        val randomDeviceId = RandomDeviceIdUtils.deriveRandomDeviceId(studyId, participantId, envelope.randomDeviceId)

        fun ingest(candidate: ScreenTimeUsageEnvelope = envelope): Int =
            service.upload(studyId, participantId, randomDeviceId, candidate)

        // 1) Valid ingestion end to end: one row per record, every wire field kept.
        assertEquals(envelope.records.size, ingest())
        assertEquals(envelope.records.associate { it.id to it.capturedAt.toInstant() }, storedCaptures(table, studyId, participantId))

        // 2) Idempotency: the capture key admits a retried envelope once.
        ingest()
        assertEquals(
            "screen-time-usage: re-ingesting the same envelope must not create duplicate rows",
            envelope.records.size,
            scopedCount(table, studyId, participantId),
        )

        // 3) A later capture of the same Apple window is a new row, even when every
        // entity key is unchanged. Replaying that exact capture is still idempotent.
        val directRecord = envelope.records.single { it.rowKind == ScreenTimeUsageRowKind.application }
        val laterCapture = envelope.copy(
            generatedAt = envelope.generatedAt.plusMinutes(15),
            records = listOf(
                directRecord.copy(
                    id = UUID.randomUUID(),
                    capturedAt = directRecord.capturedAt.plusMinutes(15),
                    durationSeconds = directRecord.durationSeconds + 60,
                    notificationCount = directRecord.notificationCount?.plus(1),
                    pickupCount = directRecord.pickupCount?.plus(1),
                )
            ),
        )
        assertEquals(1, ingest(laterCapture))
        assertEquals(envelope.records.size + 1, scopedCount(table, studyId, participantId))
        assertEquals(1, ingest(laterCapture.copy(records = laterCapture.records.map { it.copy(id = UUID.randomUUID()) })))
        assertEquals(
            "screen-time-usage: retrying one capture must not duplicate that row",
            envelope.records.size + 1,
            scopedCount(table, studyId, participantId),
        )

        assertDirectRowDelta(studyId, participantId, directRecord)
    }

    /**
     * Record schema 2: the device hour, a category hour, an app that only sent notifications (0 seconds) and the
     * schema-1 kinds all ingest with their new columns, a retry stores nothing, and each invalid fixture is refused
     * with nothing persisted.
     */
    @Test
    fun `screen-time-usage-v2 fixtures ingest through ScreenTimeUsageUploadService`() {
        val registryEntry = family("screen-time-usage-v2")
        val service = ScreenTimeUsageUploadService(storageResolver)
        assertEquals(service::class.java.simpleName, registryEntry.backendHandler)
        assertEquals(family("screen-time-usage").backendTable, registryEntry.backendTable)
        assertEquals(ScreenTimeUsageEnvelope.MAX_SCHEMA_VERSION, registryEntry.payloadSchemaVersion)
        val table = registryEntry.backendTable

        val envelope = mapper.readValue(validFixture("screen-time-usage-v2"), ScreenTimeUsageEnvelope::class.java)
        assertEquals(registryEntry.payloadSchemaVersion, envelope.schemaVersion)
        val studyId = UUID.fromString(envelope.studyId)
        val participantId = envelope.participantId
        val randomDeviceId = RandomDeviceIdUtils.deriveRandomDeviceId(studyId, participantId, envelope.randomDeviceId)
        fun ingest(file: File): Int = service.upload(
            studyId, participantId, randomDeviceId, mapper.readValue(file, ScreenTimeUsageEnvelope::class.java),
        )

        for (invalid in invalidFixtures("screen-time-usage-v2")) {
            assertIngestionRejects("screen-time-usage-v2", invalid, ::ingest)
            assertEquals("${invalid.name} must persist nothing", 0, scopedCount(table, studyId, participantId))
        }

        assertEquals(envelope.records.size, ingest(validFixture("screen-time-usage-v2")))
        assertEquals(envelope.records.associate { it.id to it.capturedAt.toInstant() }, storedCaptures(table, studyId, participantId))
        assertEquals(
            setOf(
                ScreenTimeUsageRowKind.DEVICE_HOUR, ScreenTimeUsageRowKind.CATEGORY_HOUR,
                ScreenTimeUsageRowKind.application, ScreenTimeUsageRowKind.webDomain,
            ),
            envelope.records.map { it.rowKind }.toSet(),
        )
        assertEquals(envelope.records.size, ingest(validFixture("screen-time-usage-v2")))
        assertEquals("a retried schema-2 envelope stores nothing new", envelope.records.size, scopedCount(table, studyId, participantId))

        val device = envelope.records.single { it.rowKind == ScreenTimeUsageRowKind.DEVICE_HOUR }
        hds().connection.use { assertStoredDeviceHour(it, table, studyId, participantId, device) }
    }

    /** The delta view keeps the newest of the app window's two captures; the web-domain row has its own delta. */
    private fun assertDirectRowDelta(studyId: UUID, participantId: String, directRecord: ScreenTimeUsageRecord) {
        hds().connection.use { connection ->
            connection.prepareStatement(
                """
                SELECT row_kind, usage_delta_seconds, notification_delta_count, pickup_delta_count,
                       interval_start_utc, interval_end_utc, delta_status
                FROM screen_time_usage_deltas
                WHERE study_id = ? AND participant_id = ?
                ORDER BY row_kind
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, studyId)
                statement.setString(2, participantId)
                statement.executeQuery().use { rows ->
                    assertTrue("screen-time-usage: delta projection should contain the app row", rows.next())
                    assertEquals("application", rows.getString("row_kind"))
                    assertEquals(960.0, rows.getDouble("usage_delta_seconds"), 0.001)
                    assertEquals(4, rows.getInt("notification_delta_count"))
                    assertEquals(6, rows.getInt("pickup_delta_count"))
                    assertEquals(
                        directRecord.observationStart.toInstant(),
                        rows.getObject("interval_start_utc", OffsetDateTime::class.java).toInstant(),
                    )
                    assertEquals(
                        directRecord.observationEnd.toInstant(),
                        rows.getObject("interval_end_utc", OffsetDateTime::class.java).toInstant(),
                    )
                    assertEquals("ok", rows.getString("delta_status"))
                    assertTrue("screen-time-usage: delta projection should contain the web-domain row", rows.next())
                    assertEquals("webDomain", rows.getString("row_kind"))
                    assertEquals(300.0, rows.getDouble("usage_delta_seconds"), 0.001)
                    assertTrue("screen-time-usage: one delta row per app or domain window", !rows.next())
                }
            }
        }
    }

    /** record id -> captured_at of every stored row of one participant. */
    private fun storedCaptures(table: String, studyId: UUID, participantId: String): Map<UUID, java.time.Instant> =
        hds().connection.use { connection ->
            connection.prepareStatement("SELECT record_id, captured_at FROM $table WHERE study_id = ? AND participant_id = ?").use {
                it.setObject(1, studyId); it.setString(2, participantId)
                it.executeQuery().use { rows ->
                    buildMap {
                        while (rows.next()) {
                            put(rows.getObject(1, UUID::class.java), rows.getObject(2, OffsetDateTime::class.java).toInstant())
                        }
                    }
                }
            }
        }
}

/** The record schema 2 columns of the participant's one stored device hour equal those of [device]. */
private fun assertStoredDeviceHour(
    connection: java.sql.Connection,
    table: String,
    studyId: UUID,
    participantId: String,
    device: ScreenTimeUsageRecord,
) = connection.prepareStatement(
    """
    SELECT first_pickup_at, longest_activity_start, longest_activity_end, pickups_without_app_count,
           screen_time_updated_at, device_model
    FROM $table WHERE study_id = ? AND participant_id = ? AND row_kind = 'deviceHour'
    """.trimIndent(),
).use { statement ->
    statement.setObject(1, studyId)
    statement.setString(2, participantId)
    statement.executeQuery().use { rows ->
        assertTrue(rows.next())
        assertEquals(device.firstPickupAt!!.toInstant(), rows.getObject(1, OffsetDateTime::class.java).toInstant())
        assertEquals(device.longestActivityStart!!.toInstant(), rows.getObject(2, OffsetDateTime::class.java).toInstant())
        assertEquals(device.longestActivityEnd!!.toInstant(), rows.getObject(3, OffsetDateTime::class.java).toInstant())
        assertEquals(device.pickupsWithoutAppCount, rows.getInt(4))
        assertEquals(device.screenTimeUpdatedAt!!.toInstant(), rows.getObject(5, OffsetDateTime::class.java).toInstant())
        assertEquals(device.deviceModel, rows.getString(6))
    }
}
