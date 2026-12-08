package com.openlattice.chronicle.storage.tasks

import com.openlattice.chronicle.contract.seedCandidate
import com.fasterxml.jackson.databind.JsonMappingException
import com.openlattice.chronicle.android.ChronicleData
import com.openlattice.chronicle.configuration.JacksonSecurityConfig
import com.openlattice.chronicle.services.download.DataDownloadService
import java.time.LocalDate
import java.time.LocalDateTime
import java.sql.PreparedStatement
import java.time.ZoneId

import com.codahale.metrics.MetricRegistry
import com.codahale.metrics.health.HealthCheckRegistry
import com.geekbeast.configuration.postgres.PostgresConfiguration
import com.geekbeast.configuration.postgres.PostgresFlavor
import com.geekbeast.jdbc.DataSourceManager
import com.geekbeast.mappers.mappers.ObjectMappers
import com.geekbeast.postgres.PostgresDatatype
import com.openlattice.chronicle.ScopedLogCapture
import com.openlattice.chronicle.android.ANDROID_USAGE_IDENTITY_VERSION
import com.openlattice.chronicle.android.AndroidSensorSample
import com.openlattice.chronicle.android.AndroidSensorType
import com.openlattice.chronicle.android.ChronicleUsageEvent
import com.openlattice.chronicle.collection.AndroidUploadDiagnosticEvent
import com.openlattice.chronicle.collection.BatterySample
import com.openlattice.chronicle.collection.BatteryChargingState
import com.openlattice.chronicle.collection.BatteryPlugType
import com.openlattice.chronicle.collection.BatteryHealth
import com.hazelcast.core.HazelcastInstance
import com.hazelcast.map.IMap
import com.openlattice.chronicle.mapstores.stats.HazelcastParticipantStatsCache
import com.openlattice.chronicle.mapstores.stats.ParticipantKey
import com.openlattice.chronicle.mapstores.stats.ParticipantStatsMapstore
import com.openlattice.chronicle.participants.ParticipantStats
import com.openlattice.chronicle.configuration.ChronicleStorageConfiguration
import com.openlattice.chronicle.contract.ChronicleContractTestSchema
import com.openlattice.chronicle.controllers.TestSecurityUtils
import com.openlattice.chronicle.services.studies.StudyManager
import com.openlattice.chronicle.services.upload.AndroidSensorDataUploadService
import com.openlattice.chronicle.services.upload.AppDataUploadService
import com.openlattice.chronicle.services.upload.UsageEventColumn
import com.openlattice.chronicle.services.upload.BatteryTelemetryUploadService
import com.openlattice.chronicle.services.upload.UploadDiagnosticsUploadService
import com.openlattice.chronicle.storage.PinnedPlatformConnection
import com.openlattice.chronicle.storage.StorageResolver
import com.openlattice.chronicle.storage.rls.RLSFixtureContext
import org.apache.logging.log4j.Level
import org.junit.After
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.BeforeClass
import org.junit.ClassRule
import org.junit.Rule
import org.junit.Test
import org.mockito.Mockito
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.Properties
import java.util.UUID

/**
 * The server committed a batch, the response was lost, and the phone serialized the same queued rows again.
 * Each phone-assigned row identity must be stored exactly once.
 */
class AndroidUploadRetryTest {
    @get:Rule
    val fixtureContext = RLSFixtureContext()

    companion object {
        @ClassRule
        @JvmField
        val postgres = ChronicleContractTestSchema.prodPostgresContainer("android_upload_retry")
        private lateinit var manager: DataSourceManager
        private lateinit var storage: StorageResolver
        private val mapper = ObjectMappers.newJsonMapper()
        private const val KILL_FUNCTION = "CREATE OR REPLACE FUNCTION test_kill_inserting_session() RETURNS trigger " +
            "LANGUAGE plpgsql AS \$\$ BEGIN PERFORM pg_terminate_backend(pg_backend_pid()); RETURN NULL; END \$\$"
        private const val KILL_FINAL_INSERT = "CREATE TRIGGER test_kill_final_insert AFTER INSERT ON chronicle_usage_events " +
            "FOR EACH STATEMENT EXECUTE FUNCTION test_kill_inserting_session()"
        private const val DROP_FINAL_KILL = "DROP TRIGGER test_kill_final_insert ON chronicle_usage_events"
        private const val KILL_BUFFER_INSERT = "CREATE TRIGGER test_kill_buffer_insert AFTER INSERT ON upload_buffer " +
            "FOR EACH STATEMENT EXECUTE FUNCTION test_kill_inserting_session()"
        private const val DROP_BUFFER_KILL = "DROP TRIGGER test_kill_buffer_insert ON upload_buffer"

        @BeforeClass
        @JvmStatic
        fun setUp() {
            ChronicleContractTestSchema.applyFrameworkSchemaAndMigrations(postgres)
            val configuration = PostgresConfiguration(Properties().apply {
                setProperty("jdbcUrl", postgres.jdbcUrl)
                setProperty("username", postgres.username)
                setProperty("password", postgres.password)
                setProperty("maximumPoolSize", "1")
            }, usingCitus = false, flavor = PostgresFlavor.VANILLA, initializeIndices = false, initializeTables = false)
            manager = DataSourceManager(mapOf("default" to configuration, "chronicle" to configuration),
                HealthCheckRegistry(), MetricRegistry())
            storage = StorageResolver(manager, ChronicleStorageConfiguration(defaultEventStorage = "default"))
        }

        @AfterClass
        @JvmStatic
        fun tearDown() {
            if (::manager.isInitialized) manager.dataSources.values.forEach { it.close() }
        }
    }

    private val participant = "upload-retry"
    private val device = UUID.randomUUID()
    private val study: UUID = UUID.randomUUID()

    @Before fun seed() {
        TestSecurityUtils.setupSecurityContext()
        postgres.createConnection("").use { connection ->
            connection.prepareStatement("INSERT INTO studies (study_id, title) VALUES (?, 'Upload retry')").use {
                it.setObject(1, study); it.executeUpdate()
            }
            connection.prepareStatement("INSERT INTO study_participants (study_id, participant_id, candidate_id, " +
                "participation_status) VALUES (?, ?, ?, 'ENROLLED')").use {
                it.setObject(1, study); it.setString(2, participant); it.setObject(3, seedCandidate(connection)); it.executeUpdate()
            }
        }
    }

    @After fun clear() = TestSecurityUtils.clearSecurityContext()

    @Test
    fun usageReceiptTimeSurvivesDelayedMovesAndNewerTelemetry() {
        val hazelcast = Mockito.mock(HazelcastInstance::class.java)
        val map = org.mockito.kotlin.mock<IMap<ParticipantKey, ParticipantStats>>()
        Mockito.`when`(hazelcast.getMap<ParticipantKey, ParticipantStats>("PARTICIPANT_STATS")).thenReturn(map)
        val cache = HazelcastParticipantStatsCache(storage, hazelcast)
        val studies = Mockito.mock(StudyManager::class.java)
        Mockito.doAnswer { cache.merge(it.getArgument(0)); null }.`when`(studies)
            .insertOrUpdateParticipantStats(org.mockito.kotlin.any())
        val upload = AppDataUploadService(storage, studies)
        val received = OffsetDateTime.parse("2026-09-01T12:00:00Z")
        val event = ChronicleUsageEvent(studyId = study, participantId = participant, appPackageName = "com.example.receipt",
            interactionType = "Move to Foreground", timestamp = received.minusDays(1),
            timezone = "UTC", user = "", applicationLabel = "Receipt", clientEventId = UUID.randomUUID(),
            usageIdentityVersion = 2, uncertainReread = false)

        upload.uploadAndroidUsageEvents(study, participant, device, listOf(event), received)
        assertEquals(received.toInstant(), cache.get(study, participant)?.androidLastPing?.toInstant())
        upload.drainEventStorage()
        assertEquals(received.toInstant(), cache.get(study, participant)?.androidLastPing?.toInstant())

        upload.uploadAndroidUsageEvents(study, participant, device,
            listOf(event.copy(clientEventId = UUID.randomUUID())), received.minusHours(1))
        BatteryTelemetryUploadService(storage).upload(study, participant, device, listOf(battery()))
        val latest = receiptTime("battery_telemetry")
        assertEquals(latest, cache.get(study, participant)?.androidLastPing?.toInstant())
        upload.drainEventStorage()
        assertEquals(latest, cache.get(study, participant)?.androidLastPing?.toInstant())
    }

    @Test
    fun telemetryOnlyReceiptsUseTheirStoredInstantAndRollBackWithTheirOwner() {
        val stats = ParticipantStatsMapstore(storage.getPlatformStorage())
        val key = ParticipantKey(study, participant)
        assertNull(stats.load(key)?.androidLastPing)
        val batteryUpload = BatteryTelemetryUploadService(storage)
        val sample = battery()
        val source = storage.getPlatformStorage()
        source.connection.use { owner ->
            owner.autoCommit = false
            assertThrows(IllegalStateException::class.java) {
                PinnedPlatformConnection.committing(source, owner) {
                    batteryUpload.upload(study, participant, device, listOf(sample))
                    assertTrue(stats.readUsing(owner, key)?.androidLastPing != null)
                    error("Roll back the receipt and its stats")
                }
            }
            owner.rollback()
        }
        assertNull(stats.load(key)?.androidLastPing)
        batteryUpload.upload(study, participant, device, listOf(sample))
        assertEquals(receiptTime("battery_telemetry"),
            stats.load(key)?.androidLastPing?.toInstant())
        val event = AndroidUploadDiagnosticEvent(UUID.randomUUID().toString(), sample.timestamp.toLocalDate(),
            "BATTERY", "TIMEOUT", 1, sample.timestamp, sample.timestamp)
        UploadDiagnosticsUploadService(storage).upload(study, participant, device, listOf(event))
        // Diagnostics are not research data; a phone that only reports failures must not look fresh.
        assertEquals(receiptTime("battery_telemetry"),
            stats.load(key)?.androidLastPing?.toInstant())
    }

    private fun battery() = BatterySample(UUID.randomUUID().toString(), OffsetDateTime.now().minusMinutes(1),
        "UTC", 80, BatteryChargingState.DISCHARGING, BatteryPlugType.UNPLUGGED, 220, 4000, BatteryHealth.GOOD)

    private fun receiptTime(table: String): java.time.Instant = postgres.createConnection("").use { connection ->
        connection.prepareStatement("SELECT uploaded_at FROM $table WHERE study_id = ?").use { statement ->
            statement.setObject(1, study)
            statement.executeQuery().use { rows ->
                assertTrue(rows.next())
                rows.getObject(1, OffsetDateTime::class.java).toInstant()
            }
        }
    }

    @Test
    fun usageRetryAfterALostResponseStoresEachClientEventOnce() {
        val upload = AppDataUploadService(storage, Mockito.mock(StudyManager::class.java))
        val event = ChronicleUsageEvent(studyId = study, participantId = participant, appPackageName = "com.example.retry",
            interactionType = "Move to Foreground", timestamp = OffsetDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.MICROS),
            timezone = "UTC", user = "", applicationLabel = "Retry", clientEventId = UUID.randomUUID(),
            usageIdentityVersion = 2, uncertainReread = false)
        upload.uploadAndroidUsageEvents(study, participant, device, listOf(event))
        upload.drainEventStorage()
        // The phone re-serializes the queued row; its resolved label changed after an app update.
        val reserialized = mapper.readValue(mapper.writeValueAsBytes(event.copy(applicationLabel = "Retry 2")),
            ChronicleUsageEvent::class.java)
        upload.uploadAndroidUsageEvents(study, participant, device, listOf(reserialized))
        upload.drainEventStorage()
        assertEquals(listOf(event.clientEventId.toString()), column("chronicle_usage_events", "client_event_id"))
    }

    @Test
    fun logicalDuplicatesAreCountedWhenRemoved() {
        val upload = AppDataUploadService(storage, Mockito.mock(StudyManager::class.java))
        val event = ChronicleUsageEvent(studyId = study, participantId = participant, appPackageName = "com.example.twice",
            interactionType = "Move to Foreground", timestamp = OffsetDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.MICROS),
            timezone = "UTC", user = "", applicationLabel = "Twice", clientEventId = UUID.randomUUID(),
            usageIdentityVersion = 2, uncertainReread = false)
        val received = OffsetDateTime.now()
        seedPublishedBuffer(device, received, listOf(event))
        upload.drainEventStorage()
        seedPublishedBuffer(device, received.plusSeconds(1), listOf(event.copy(clientEventId = UUID.randomUUID())))
        ScopedLogCapture(AppDataUploadService::class.java, Level.INFO).use { logs ->
            upload.drainEventStorage()
            assertTrue(logs.messages.toString(), logs.messages.any { it.startsWith("Removed 1 logical duplicate usage events") })
        }
        assertEquals(1, column("chronicle_usage_events", "client_event_id").size)
    }

    @Test
    fun santiagoCivilDayExportKeepsBothRepeatedHoursAndTheFirstHourAfterSkippedMidnight() {
        val upload = AppDataUploadService(storage, Mockito.mock(StudyManager::class.java))
        val dateTimes = listOf("2027-04-03T23:30-03:00", "2027-04-03T23:30-04:00",
            "2027-09-04T23:59-04:00", "2027-09-05T01:00-03:00").map(OffsetDateTime::parse)
        val events = dateTimes.map { usageEvent("com.example.clock").copy(timestamp = it, timezone = "America/Santiago") }
        upload.uploadAndroidUsageEvents(study, participant, device, events)
        upload.drainEventStorage()
        val zone = java.time.ZoneId.of("America/Santiago")
        val exports = com.openlattice.chronicle.services.download.DataDownloadService(storage)
        for (day in dateTimes.map { it.toLocalDate() }.distinct()) {
            val range = com.openlattice.chronicle.services.surveys.AppUsageDays.bounds(day, zone)
            val rows = exports.getParticipantsUsageEventsData(study, setOf(participant),
                range.start.atOffset(ZoneOffset.UTC), range.endExclusive.atOffset(ZoneOffset.UTC))
            assertEquals(dateTimes.filter { it.toLocalDate() == day }, rows.map { it["event_timestamp"] })
        }
    }

    @Test
    fun serverJvmAndPostgresUseTheExpectedSouthernZoneRulesIndependentOfSessionZone() {
        val summer = OffsetDateTime.parse("2027-01-15T03:30Z")
        val winter = OffsetDateTime.parse("2027-06-15T03:30Z")
        val offsets = mapOf("America/Santiago" to listOf(-3, -4), "Pacific/Easter" to listOf(-5, -6),
            "America/Coyhaique" to listOf(-3, -3), "America/Punta_Arenas" to listOf(-3, -3))
        postgres.createConnection("").use { connection ->
            connection.createStatement().use { it.execute("SET TIME ZONE 'Asia/Tokyo'") }
            connection.prepareStatement("SELECT timezone(?, ?::timestamptz)").use { statement ->
                for ((name, expected) in offsets) {
                    assertSeasonalLocalTimes(statement, name, listOf(summer, winter), expected)
                }
            }
        }
    }

    private fun assertSeasonalLocalTimes(
        statement: PreparedStatement,
        name: String,
        instants: List<OffsetDateTime>,
        offsets: List<Int>,
    ) {
        for ((instant, offset) in instants.zip(offsets)) {
            assertPostgresAndJvmLocalTime(statement, name, instant, offset)
        }
    }

    private fun assertPostgresAndJvmLocalTime(statement: PreparedStatement, name: String, instant: OffsetDateTime, offset: Int) {
        val local = instant.withOffsetSameInstant(ZoneOffset.ofHours(offset)).toLocalDateTime()
        assertEquals(name, local, instant.atZoneSameInstant(ZoneId.of(name)).toLocalDateTime())
        statement.setString(1, name)
        statement.setObject(2, instant)
        statement.executeQuery().use { rows ->
            assertTrue(rows.next())
            assertEquals(name, local, rows.getObject(1, LocalDateTime::class.java))
        }
    }

    @Test
    fun retryBufferedAfterServerClockRewindKeepsFirstReceipt() {
        val service = AppDataUploadService(storage, Mockito.mock(StudyManager::class.java))
        val received = OffsetDateTime.parse("2026-11-29T12:00:00Z")
        val event = usageEvent("com.example.rewind").copy(timestamp = received.minusDays(2))
        service.uploadAndroidUsageEvents(study, participant, device, listOf(event), received)
        service.uploadAndroidUsageEvents(study, participant, device, listOf(event), received.minusDays(1))
        service.drainEventStorage()
        assertEquals(mapOf(event.clientEventId.toString() to received.toInstant()), storedReceipts())
    }

    @Test
    fun earlierReceiptWinsWhenAClockRewindRetryWouldEnterThePriorDrainBatch() {
        val service = AppDataUploadService(storage, Mockito.mock(StudyManager::class.java))
        val received = OffsetDateTime.parse("2026-11-29T12:00:00Z")
        val event = usageEvent("com.example.rewind").copy(timestamp = received.minusDays(3))
        service.uploadAndroidUsageEvents(study, participant, device, listOf(event), received)
        repeat(AppDataUploadService.MOVE_BATCH_SIZE - 1) { index ->
            val filler = usageEvent("com.example.filler$index").copy(timestamp = received.minusDays(3))
            service.uploadAndroidUsageEvents(study, participant, device, listOf(filler), received.minusDays(2))
        }
        service.uploadAndroidUsageEvents(study, participant, device, listOf(event), received.minusDays(1))
        assertEquals(AppDataUploadService.MOVE_BATCH_SIZE + 1, bufferedRows())

        service.drainEventStorage()

        val receipts = storedReceipts()
        assertEquals(AppDataUploadService.MOVE_BATCH_SIZE, receipts.size)
        assertEquals(received.toInstant(), receipts[event.clientEventId.toString()])
    }

    @Test
    fun usageRetryAfterAYearOfflineRetainsTheOriginalRowAndReceipt() {
        val service = AppDataUploadService(storage, Mockito.mock(StudyManager::class.java))
        val received = OffsetDateTime.parse("2025-11-29T12:00:00Z")
        val event = usageEvent("com.example.offline").copy(timestamp = received.minusMinutes(2))
        service.uploadAndroidUsageEvents(study, participant, device, listOf(event), received)
        service.drainEventStorage()
        service.uploadAndroidUsageEvents(study, participant, device, listOf(event), received.plusYears(1))
        service.drainEventStorage()
        assertEquals(listOf(event.clientEventId.toString()), column("chronicle_usage_events", "client_event_id"))
        assertEquals(received.toInstant(), postgres.createConnection("").use { connection ->
            connection.prepareStatement("SELECT uploaded_at FROM chronicle_usage_events WHERE study_id = ?").use {
                it.setString(1, study.toString())
                it.executeQuery().use { rows -> assertTrue(rows.next()); rows.getObject(1, OffsetDateTime::class.java).toInstant() }
            }
        })
    }

    @Test
    fun sensorRetryAfterALostResponseStoresEachSampleOnce() {
        val upload = AndroidSensorDataUploadService(storage)
        val sample = AndroidSensorSample(UUID.randomUUID(), AndroidSensorType.light,
            OffsetDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.MICROS), "UTC", x = 1f)
        upload.upload(study, participant, device, listOf(sample))
        val reserialized = mapper.readValue(mapper.writeValueAsBytes(sample), AndroidSensorSample::class.java)
        upload.upload(study, participant, device, listOf(reserialized))
        assertEquals(listOf(sample.id.toString()), column("android_sensor_data", "sample_id"))
    }

    /**
     * The database session dies while the mover holds a batch, after the final rows are written and before
     * the move commits. The buffer keeps the batch; the next server's drain stores each acknowledged row once with its
     * original receipt time, and the phone's resend of the same rows after its lost response stores nothing twice.
     */
    @Test
    fun aMoveKilledBeforeCommitLeavesTheBatchBufferedAndTheNextDrainStoresItOnce() {
        val received = OffsetDateTime.parse("2026-09-01T12:00:00Z")
        val events = (1..3).map { usageEvent("com.example.killed$it") }
        val upload = AppDataUploadService(storage, Mockito.mock(StudyManager::class.java))
        assertEquals(events.mapTo(hashSetOf()) { it.clientEventId }, upload.uploadAndroidUsageEvents(study, participant, device, events, received))
        killingInserts(KILL_FINAL_INSERT, DROP_FINAL_KILL) { assertThrows(Exception::class.java) { upload.drainEventStorage() } }
        assertEquals("the killed move left the whole batch buffered", events.size, bufferedRows())
        assertEquals(emptyList<String>(), storedReceipts().keys.toList())

        val restarted = AppDataUploadService(storage, Mockito.mock(StudyManager::class.java))
        restarted.drainEventStorage()
        restarted.uploadAndroidUsageEvents(study, participant, device, events, received.plusMinutes(5))
        restarted.drainEventStorage()
        assertEquals(events.associate { it.clientEventId.toString() to received.toInstant() }, storedReceipts())
        assertEquals("no acknowledged row is stranded", 0, bufferedRows())
    }

    /**
     * A session killed inside the buffer write acknowledges nothing and keeps nothing; a buffer write that
     * committed before its response was lost is resent before the drain runs. Each row is stored once, at the receipt
     * time of the first committed upload.
     */
    @Test
    fun aKilledBufferWriteAndAResendBeforeTheDrainStoreEachRowOnceAtItsFirstReceipt() {
        val received = OffsetDateTime.parse("2026-09-02T08:00:00Z")
        val events = (1..2).map { usageEvent("com.example.resent$it") }
        val upload = AppDataUploadService(storage, Mockito.mock(StudyManager::class.java))
        killingInserts(KILL_BUFFER_INSERT, DROP_BUFFER_KILL) {
            assertThrows(Exception::class.java) { upload.uploadAndroidUsageEvents(study, participant, device, events, received.minusMinutes(1)) }
        }
        assertEquals("a killed buffer write keeps nothing", 0, bufferedRows())
        val restarted = AppDataUploadService(storage, Mockito.mock(StudyManager::class.java))
        restarted.uploadAndroidUsageEvents(study, participant, device, events, received)
        restarted.uploadAndroidUsageEvents(study, participant, device, events, received.plusMinutes(10))
        restarted.drainEventStorage()
        assertEquals(events.associate { it.clientEventId.toString() to received.toInstant() }, storedReceipts())
        assertEquals(0, bufferedRows())
    }

    private fun usageJson(at: String, id: UUID, zoneMember: String) = """[{
        "@class":"com.openlattice.chronicle.android.ChronicleUsageEvent",
        "studyId":"$study","participantId":"$participant","appPackageName":"com.example.travel",
        "interactionType":"Move to Foreground","eventType":1,"timestamp":"$at",$zoneMember
        "user":"","applicationLabel":"Travel","clientEventId":"$id",
        "usageIdentityVersion":2,"uncertainReread":false
    }]"""

    @Test fun usageWireDistinguishesUndisclosedZoneFromAnInvalidEnvelope() {
        val mapper = JacksonSecurityConfig().secureObjectMapper()
        val event = UUID.randomUUID()
        fun read(zone: String) = mapper.readValue(usageJson("2026-11-29T14:18:40.335Z", event, zone),
            ChronicleData::class.java)
        for (zone in listOf("", """"timezone":null,""")) {
            assertThrows(JsonMappingException::class.java) { read(zone) }
        }
        assertEquals("", (read(""""timezone":"",""").single() as ChronicleUsageEvent).timezone)
    }

    private fun wireUsageEvent(at: String, zone: String) = JacksonSecurityConfig().secureObjectMapper()
        .readValue(usageJson(at, UUID.randomUUID(), """"timezone":"$zone","""), ChronicleData::class.java)
        .single() as ChronicleUsageEvent

    /**
     * Export contract: an Android usage row exports the zone it was recorded in. Android build 92 sent UsageStats rows
     * with a blank zone; such a row takes the device's nearest-in-time recorded zone, else the study time zone.
     */
    @Test fun exportContractAndroidUsageRowsCarryTheRecordedZone() {
        postgres.createConnection("").use { connection ->
            connection.prepareStatement("UPDATE studies SET settings = jsonb_build_object('TimeUseDiary', " +
                "jsonb_build_object('timeZone', ?::text)) WHERE study_id = ?").use {
                it.setString(1, "America/Bogota"); it.setObject(2, study); assertEquals(1, it.executeUpdate())
            }
        }
        val service = AppDataUploadService(storage, Mockito.mock(StudyManager::class.java))
        val received = OffsetDateTime.parse("2026-11-30T02:00Z")
        val alone = wireUsageEvent("2026-11-20T12:00:00Z", "")
        seedPublishedBuffer(device, received, listOf(alone))
        service.drainEventStorage()
        val santiago = wireUsageEvent("2026-11-29T14:00:00Z", "America/Santiago")
        val auckland = wireUsageEvent("2026-11-30T00:00:00Z", "Pacific/Auckland")
        val nearSantiago = wireUsageEvent("2026-11-29T15:00:00Z", "")
        val nearAuckland = wireUsageEvent("2026-11-29T23:00:00Z", "")
        val otherDevice = wireUsageEvent("2026-11-29T15:00:00Z", "Europe/Berlin")
        seedPublishedBuffer(UUID.randomUUID(), received.plusMinutes(1), listOf(otherDevice))
        seedPublishedBuffer(device, received.plusMinutes(1), listOf(santiago, auckland, nearSantiago, nearAuckland))
        service.drainEventStorage()

        val rows = DataDownloadService(storage).getParticipantsUsageEventsData(study, setOf(participant),
            OffsetDateTime.parse("2026-11-01T00:00Z"), OffsetDateTime.parse("2026-12-01T00:00Z")).toList()
        val expected = mapOf(alone to "America/Bogota", santiago to "America/Santiago", auckland to "Pacific/Auckland",
            nearSantiago to "America/Santiago", nearAuckland to "Pacific/Auckland", otherDevice to "Europe/Berlin")
        assertEquals(expected.map { (event, zone) -> event.clientEventId.toString() to zone }.toMap(),
            rows.associate { it["client_event_id"] to it["timezone"] })
        for ((event, zone) in expected) {
            val row = rows.single { it["client_event_id"] == event.clientEventId.toString() }
            assertEquals(event.timestamp!!.atZoneSameInstant(ZoneId.of(zone)).toOffsetDateTime(), row["event_timestamp"])
        }
    }

    /** As before blank zones existed, an event without a recorded zone counts its own offset day toward days with data. */
    @Test fun blankZoneEventsCountTheirOwnOffsetDay() {
        val studies = Mockito.mock(StudyManager::class.java)
        val stats = mutableListOf<ParticipantStats>()
        Mockito.doAnswer { stats.add(it.getArgument(0)); null }.`when`(studies)
            .insertOrUpdateParticipantStats(org.mockito.kotlin.any())
        val service = AppDataUploadService(storage, studies)
        val blank = wireUsageEvent("2026-11-30T01:30:00.123456Z", "")
        val measured = wireUsageEvent("2026-11-30T01:30:00.123456Z", "America/Santiago")
        service.uploadAndroidUsageEvents(study, participant, device, listOf(blank), OffsetDateTime.parse("2026-11-30T02:00Z"))
        service.uploadAndroidUsageEvents(study, participant, device, listOf(measured), OffsetDateTime.parse("2026-11-30T02:00Z"))
        assertEquals(listOf(setOf(LocalDate.parse("2026-11-30")), setOf(LocalDate.parse("2026-11-29"))),
            stats.map { it.androidUniqueDates })
    }

    @Test fun factoryDateCaptureRetainsTheRawTimeAndItsFirstReceiptInTheExport() {
        val captured = OffsetDateTime.parse("1970-01-02T11:00:00.684Z")
        val received = OffsetDateTime.parse("2026-11-29T14:25:04.131Z")
        val event = usageEvent("org.example.clock").copy(timestamp = captured, timezone = "")
        val service = AppDataUploadService(storage, Mockito.mock(StudyManager::class.java))
        for (arrival in listOf(received, received.plusDays(1))) {
            assertEquals(setOf(event.clientEventId), service.uploadAndroidUsageEvents(study, participant, device, listOf(event), arrival))
            service.drainEventStorage()
        }

        val exports = DataDownloadService(storage)
        fun near(at: OffsetDateTime) = exports.getParticipantsUsageEventsData(study, setOf(participant),
            at.minusSeconds(1), at.plusSeconds(1), typed = true).toList()
        val row = near(captured).single()
        assertEquals(event.clientEventId.toString(), row["client_event_id"])
        assertEquals(captured.toInstant(), (row["event_timestamp"] as OffsetDateTime).toInstant())
        assertEquals(received.toInstant(), (row["uploaded_at"] as OffsetDateTime).toInstant())
        assertEquals("", row["timezone"])
        assertEquals("unknown", row["timezone_provenance"])
        assertTrue(near(received).isEmpty())
    }

    private fun usageEvent(packageName: String) = ChronicleUsageEvent(studyId = study, participantId = participant,
        appPackageName = packageName, interactionType = "Move to Foreground",
        timestamp = OffsetDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.MICROS), timezone = "UTC", user = "",
        applicationLabel = packageName, clientEventId = UUID.randomUUID(),
            usageIdentityVersion = 2, uncertainReread = false)

    @Test fun modernOccurrencesKeepDeviceScopeAndLegacyCleanupCannotCollapseThem() {
        val service = AppDataUploadService(storage, Mockito.mock(StudyManager::class.java))
        val secondDevice = UUID.randomUUID()
        val receipt = OffsetDateTime.parse("2026-11-30T14:25:04.131Z")
        val a = usageEvent("org.example.identical").copy(timezone = "", usageIdentityVersion = ANDROID_USAGE_IDENTITY_VERSION,
            uncertainReread = false)
        val b = a.copy(clientEventId = UUID.randomUUID())
        val c = a.copy(clientEventId = UUID.randomUUID(), uncertainReread = true)
        service.uploadAndroidUsageEvents(study, participant, device, listOf(a, b), receipt)
        service.uploadAndroidUsageEvents(study, participant, secondDevice, listOf(a, c), receipt)
        service.uploadAndroidUsageEvents(study, participant, device, listOf(a), receipt.plusMinutes(1))
        service.drainEventStorage()
        assertEquals(setOf(
            StoredUsageIdentity(device, requireNotNull(a.clientEventId), receipt, 2, false),
            StoredUsageIdentity(device, requireNotNull(b.clientEventId), receipt, 2, false),
            StoredUsageIdentity(secondDevice, requireNotNull(a.clientEventId), receipt, 2, false),
            StoredUsageIdentity(secondDevice, requireNotNull(c.clientEventId), receipt, 2, true),
        ), storedUsageIdentity())

        val later = a.copy(clientEventId = UUID.randomUUID())
        seedPublishedBuffer(device, receipt, listOf(a))
        seedPublishedBuffer(secondDevice, receipt, listOf(a))
        seedPublishedBuffer(device, receipt.plusMinutes(1), listOf(later))
        service.drainEventStorage()
        val stored = storedUsageIdentity()
        assertEquals(6, stored.size)
        assertEquals(setOf(device, secondDevice), stored.filter { it.version == null }.map { it.device }.toSet())
        assertTrue(stored.all { it.receipt == receipt })
        assertEquals(mapOf("" to 4, "UTC" to 2), column("chronicle_usage_events", "timezone").groupingBy { it }.eachCount())
    }

    // The previous release wrote this packed column list before the app reported occurrence identities.
    private fun seedPublishedBuffer(sourceDevice: UUID, receipt: OffsetDateTime, events: List<ChronicleUsageEvent>) {
        val packed = events.map { event ->
            listOf(
                UsageEventColumn("app_package_name", PostgresDatatype.TEXT, 3, event.appPackageName),
                UsageEventColumn("activity_class", PostgresDatatype.TEXT, 4, event.activityClass),
                UsageEventColumn("interaction_type", PostgresDatatype.TEXT, 5, event.interactionType),
                UsageEventColumn("event_type", PostgresDatatype.INTEGER, 6, event.eventType),
                UsageEventColumn("event_timestamp", PostgresDatatype.TIMESTAMPTZ, 7, event.timestamp),
                UsageEventColumn("timezone", PostgresDatatype.TEXT, 8, event.timezone),
                UsageEventColumn("username", PostgresDatatype.TEXT, 9, event.user),
                UsageEventColumn("application_label", PostgresDatatype.TEXT, 10, event.applicationLabel),
                UsageEventColumn("client_event_id", PostgresDatatype.TEXT, 12, event.clientEventId.toString()),
            ).associateBy { it.name }
        }
        postgres.createConnection("").use { connection ->
            connection.prepareStatement("""
                INSERT INTO upload_buffer (study_id, participant_id, random_device_id, upload_type, uploaded_at, data)
                VALUES (?, ?, ?, 'Android', ?, ?::jsonb)
            """.trimIndent()).use {
                it.setObject(1, study)
                it.setString(2, participant)
                it.setObject(3, sourceDevice)
                it.setObject(4, receipt)
                it.setString(5, mapper.writeValueAsString(packed))
                it.executeUpdate()
            }
        }
    }

    private data class StoredUsageIdentity(
        val device: UUID, val eventId: UUID, val receipt: OffsetDateTime, val version: Int?, val uncertain: Boolean?,
    )

    private fun storedUsageIdentity(): Set<StoredUsageIdentity> = postgres.createConnection("").use { connection ->
        connection.prepareStatement("""
            SELECT random_device_id, client_event_id, uploaded_at, usage_identity_version, uncertain_reread
            FROM chronicle_usage_events WHERE study_id = ?
        """.trimIndent()).use {
            it.setString(1, study.toString())
            it.executeQuery().use { rows -> buildSet {
                while (rows.next()) add(StoredUsageIdentity(rows.getObject(1, UUID::class.java), UUID.fromString(rows.getString(2)),
                    rows.getObject(3, OffsetDateTime::class.java), rows.getObject(4)?.let { version -> (version as Number).toInt() },
                    rows.getBoolean(5).takeUnless { rows.wasNull() }))
            } }
        }
    }

    /** Runs [body] while every insert the trigger [create] watches terminates its own database session. */
    private fun killingInserts(create: String, drop: String, body: () -> Unit) {
        postgres.createConnection("").use { connection -> connection.createStatement().use { it.execute(KILL_FUNCTION); it.execute(create) } }
        try {
            body()
        } finally {
            postgres.createConnection("").use { connection -> connection.createStatement().use { it.execute(drop) } }
        }
    }

    private fun bufferedRows(): Int = postgres.createConnection("").use { connection ->
        connection.prepareStatement(
            "SELECT count(*) FROM upload_buffer, jsonb_array_elements(data) WHERE study_id = ? AND upload_type = 'Android'",
        ).use {
            it.setObject(1, study)
            it.executeQuery().use { rows -> rows.next(); rows.getInt(1) }
        }
    }

    /** Stored usage receipt instants by client event ID; a duplicate ID fails the read. */
    private fun storedReceipts(): Map<String, java.time.Instant> = postgres.createConnection("").use { connection ->
        connection.prepareStatement(
            "SELECT client_event_id, uploaded_at FROM chronicle_usage_events WHERE study_id::text = ?",
        ).use {
            it.setString(1, study.toString())
            it.executeQuery().use(::receiptsStoredOnce)
        }
    }

    private fun receiptsStoredOnce(rows: java.sql.ResultSet): Map<String, java.time.Instant> {
        val receipts = buildList { while (rows.next()) add(rows.getString(1) to rows.getObject(2, OffsetDateTime::class.java).toInstant()) }
        val duplicates = receipts.groupingBy { it.first }.eachCount().filterValues { it > 1 }
        assertEquals("each client event is stored once", emptyMap<String, Int>(), duplicates)
        return receipts.toMap()
    }

    /** Upload, the scheduled mover and the admin drain name the participant only by its keyed reference. */
    @Test
    fun uploadAndBothDrainsLogOnlyKeyedParticipantReferences() {
        val studies = Mockito.mock(StudyManager::class.java)
        val upload = AppDataUploadService(storage, studies)
        val scheduled = object : MoveToEventStorageTask() {
            override fun getDependency() = MoveToEventStorageTaskDependencies(storage, studies)
        }
        val start = OffsetDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.MICROS)
        fun event(n: Long) = ChronicleUsageEvent(studyId = study, participantId = participant, appPackageName = "com.example.logs",
            interactionType = "Move to Foreground", timestamp = start.plusSeconds(n), timezone = "UTC", user = "",
            applicationLabel = "Logs", clientEventId = UUID.randomUUID(),
            usageIdentityVersion = 2, uncertainReread = false)
        val logs = ScopedLogCapture("com.openlattice.chronicle").use { capture ->
            upload.uploadAndroidUsageEvents(study, participant, device, listOf(event(0)))
            scheduled.runTask()
            upload.uploadAndroidUsageEvents(study, participant, device, listOf(event(1)))
            upload.drainEventStorage()
            capture.messages.toList()
        }
        assertEquals(2, column("chronicle_usage_events", "client_event_id").size)
        assertTrue("the drains logged their participant reference",
            logs.any { it.contains(com.openlattice.chronicle.util.LogSanitizer.stableFingerprint(participant, "participant")) })
        assertEquals(emptyList<String>(), logs.filter { it.contains(participant) })
    }

    /** An event naming another study and participant is stored only under the authenticated URL subject. */
    @Test
    fun anEventNamingAnotherSubjectIsStoredUnderTheAuthenticatedSubject() {
        val upload = AppDataUploadService(storage, Mockito.mock(StudyManager::class.java))
        val foreignStudy = UUID.randomUUID()
        val event = ChronicleUsageEvent(studyId = foreignStudy, participantId = "someone-else", appPackageName = "com.example.subject",
            interactionType = "Move to Foreground", timestamp = OffsetDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.MICROS),
            timezone = "UTC", user = "", applicationLabel = "Subject", clientEventId = UUID.randomUUID(),
            usageIdentityVersion = 2, uncertainReread = false)
        upload.uploadAndroidUsageEvents(study, participant, device, listOf(event))
        upload.drainEventStorage()
        assertEquals(listOf(participant), column("chronicle_usage_events", "participant_id"))
        for (table in listOf("chronicle_usage_events", "upload_buffer")) {
            assertEquals(table, 0, count("SELECT count(*) FROM $table WHERE study_id::text = ? OR participant_id = ?",
                foreignStudy.toString(), "someone-else"))
        }
    }

    /** The scheduled mover and the admin drain queue behind one running batch, then both run; each event lands once. */
    @Test
    fun overlappingScheduledAndAdminDrainsStoreEachEventOnce() {
        val configuration = PostgresConfiguration(Properties().apply {
            setProperty("jdbcUrl", postgres.jdbcUrl)
            setProperty("username", postgres.username)
            setProperty("password", postgres.password)
            setProperty("maximumPoolSize", "4")
        }, usingCitus = false, flavor = PostgresFlavor.VANILLA, initializeIndices = false, initializeTables = false)
        val pooled = DataSourceManager(mapOf("default" to configuration, "chronicle" to configuration),
            HealthCheckRegistry(), MetricRegistry())
        val executor = java.util.concurrent.Executors.newFixedThreadPool(2)
        try {
            val wide = StorageResolver(pooled, ChronicleStorageConfiguration(defaultEventStorage = "default"))
            val studies = Mockito.mock(StudyManager::class.java)
            val upload = AppDataUploadService(wide, studies)
            val start = OffsetDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.MICROS).minusDays(1)
            // More than one 128-row batch, so both drains find work once the running batch ends.
            val events = (0 until 300).map { n ->
                ChronicleUsageEvent(studyId = study, participantId = participant, appPackageName = "com.example.overlap",
                    interactionType = "Move to Foreground", timestamp = start.plusSeconds(n.toLong()),
                    timezone = "UTC", user = "", applicationLabel = "Overlap", clientEventId = UUID.randomUUID(),
                    usageIdentityVersion = 2, uncertainReread = false)
            }
            upload.uploadAndroidUsageEvents(study, participant, device, events)
            val scheduled = object : MoveToEventStorageTask() {
                override fun getDependency() = MoveToEventStorageTaskDependencies(wide, studies)
            }
            postgres.createConnection("").use { running ->
                running.autoCommit = false
                com.openlattice.chronicle.storage.DeletionTableLockOrder.lockDrain(running, "chronicle_usage_events")
                val drains = listOf(executor.submit { scheduled.runTask() }, executor.submit { upload.drainEventStorage() })
                awaitLockWaiters(2)
                running.rollback()
                drains.forEach { it.get(2, java.util.concurrent.TimeUnit.MINUTES) }
            }
            assertEquals(events.map { it.clientEventId.toString() }.sorted(),
                column("chronicle_usage_events", "client_event_id").sortedBy { it })
            assertEquals(0, count("SELECT count(*) FROM upload_buffer WHERE study_id = ?", study))
        } finally {
            executor.shutdownNow()
            pooled.dataSources.values.forEach { it.close() }
        }
    }

    /** Waits, bounded, until [count] backends are queued on a heavyweight lock. */
    private fun awaitLockWaiters(waiters: Int) {
        val deadline = System.nanoTime() + java.time.Duration.ofSeconds(60).toNanos()
        while (count("SELECT count(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock' AND datname = current_database()") < waiters) {
            check(System.nanoTime() < deadline) { "$waiters drains never queued on the drain locks" }
            Thread.onSpinWait()
        }
    }

    private fun count(sql: String, vararg params: Any): Int = postgres.createConnection("").use { connection ->
        connection.prepareStatement(sql).use { statement ->
            params.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
            statement.executeQuery().use { rows -> rows.next(); rows.getInt(1) }
        }
    }

    private fun column(table: String, name: String): List<String?> = postgres.createConnection("").use { connection ->
        connection.prepareStatement("SELECT $name::text FROM $table WHERE study_id::text = ?").use {
            it.setString(1, study.toString())
            it.executeQuery().use { rows -> buildList<String?> { while (rows.next()) add(rows.getString(1)) } }
        }.also { assertTrue("$table has no rows", it.isNotEmpty()) }
    }
}
