package com.openlattice.chronicle.upgrades

import com.fasterxml.jackson.databind.JsonNode
import com.geekbeast.mappers.mappers.ObjectMappers
import com.openlattice.chronicle.android.AndroidSensorType
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.collection.AndroidSourceSetting
import com.openlattice.chronicle.collection.CollectionCadence
import com.openlattice.chronicle.collection.CollectionPlatform
import com.openlattice.chronicle.collection.CollectionSettings
import com.openlattice.chronicle.collection.CollectionSource
import com.openlattice.chronicle.collection.IosCollectionSource
import com.openlattice.chronicle.collection.IssuedCollectionDecisionState
import com.openlattice.chronicle.contract.ChronicleContractTestSchema
import com.openlattice.chronicle.storage.CollectionDecisionRepository
import com.openlattice.chronicle.storage.CollectionSettingsRepository
import com.openlattice.chronicle.study.StudySettingType
import com.openlattice.chronicle.study.StudySettings
import java.sql.Connection
import java.sql.SQLException
import java.time.OffsetDateTime
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.testcontainers.containers.PostgreSQLContainer

/**
 * An install at V10 (collection modules: one DataCollection setting of version 2, acknowledgments and enrollment
 * receipts naming module ids, iOS battery rows in battery_telemetry) upgrades through V11. The setting becomes the
 * per-platform version 3 setting the server writes, at the same settingsVersion; the ledger keeps its version 2 rows and
 * reads them as that setting; every acknowledgment names its platform, its build and that platform's source ids; the
 * iPhone's battery rows move to ios_battery and the Android rows stay.
 */
class PerPlatformCollectionSourcesMigrationTest {
    private val mapper = ObjectMappers.getJsonMapper()
    private val v10 = V10CollectionInstall()
    private val study = v10.study
    private val androidDevice = v10.androidDevice
    private val iphone = v10.iphone
    private val androidAck = v10.androidAck
    private val iphoneAck = v10.iphoneAck
    private val androidCode = v10.androidCode
    private val iphoneCode = v10.iphoneCode
    private val iosBatteryId = v10.iosBatteryId
    private val capturedAt = v10.capturedAt

    @Test
    fun aV10InstallUpgradesToPerPlatformSourcesKeepingEveryRecord() {
        ChronicleContractTestSchema.legacyPostgresContainer("per_platform_sources_upgrade").use { postgres ->
            postgres.start()
            ChronicleContractTestSchema.waitForQueryReady(postgres)
            installV10(postgres)
            val ledgerBefore = postgres.createConnection("").use(::ledger)
            assertEquals(listOf(1, 2), ledgerBefore.map { it.first })

            val upgrade = ChronicleContractTestSchema.flywayFor(postgres.jdbcUrl, postgres.username, postgres.password).migrate()
            assertTrue(upgrade.success)
            assertEquals(shippedMigrationsAfter(V10), upgrade.migrationsExecuted)

            postgres.createConnection("").use { connection ->
                val stored = assertSettingIsTheServersVersion3Setting(connection)
                assertLedgerKeptAndReadAsVersion3(connection, ledgerBefore, stored)
                assertAcknowledgmentsNamePlatformBuildAndSources(connection)
                assertEnrollmentReceiptsNameTheDevicePlatformsSources(connection)
                assertIosBatteryMovedAndAndroidBatteryStayed(connection)
                assertMappingNamesOnlySourcesOfItsPlatform(connection)
            }
        }
    }

    private fun installV10(postgres: PostgreSQLContainer<*>) = v10.install(postgres)

    /**
     * The stored setting is exactly what the server writes for it: reading it back and serializing it again gives the
     * same JSON, nothing in it is rejected, and its values are the module-era values under the new ids.
     */
    private fun assertSettingIsTheServersVersion3Setting(connection: Connection): JsonNode {
        val storedJson = connection.prepareStatement("SELECT settings::text FROM studies WHERE study_id = ?").use {
            it.setObject(1, study)
            it.executeQuery().use { rows -> assertTrue(rows.next()); rows.getString(1) }
        }
        val stored = mapper.readTree(storedJson)["DataCollection"]
        val setting = mapper.readValue(storedJson, StudySettings::class.java).collection()
        assertEquals(emptyList<String>(), setting.writeErrors())
        val rewritten = mapper.readTree(mapper.writeValueAsString(StudySettings(mapOf(StudySettingType.DataCollection to setting))))
        assertEquals(stored, rewritten["DataCollection"])
        assertEquals(CollectionSettings.CURRENT_VERSION, setting.version)
        assertEquals(2, setting.settingsVersion)

        // time_use_diary has no successor; communication_log is call and SMS logs; "location" had no enabled flag.
        assertEquals(setOf(AndroidCollectionSource.USAGE_EVENTS, AndroidCollectionSource.BATTERY,
            AndroidCollectionSource.HEALTH_CONNECT, AndroidCollectionSource.SENSOR_ACCELEROMETER,
            AndroidCollectionSource.SENSOR_LINEAR_ACCELERATION, AndroidCollectionSource.ACCESSIBILITY_INTERACTION,
            AndroidCollectionSource.CALL_LOG, AndroidCollectionSource.SMS_LOG, AndroidCollectionSource.UPLOAD_DIAGNOSTICS),
            setting.android.sources.keys)
        val usage = setting.android.sources.getValue(AndroidCollectionSource.USAGE_EVENTS)
        assertEquals(AndroidSourceSetting(enabled = true, required = true, consentEpoch = 2), usage)
        assertEquals(CollectionCadence(600, 30), setting.android.sources.getValue(AndroidCollectionSource.BATTERY).collectionCadence)
        val health = setting.android.sources.getValue(AndroidCollectionSource.HEALTH_CONNECT)
        assertEquals(setOf(com.openlattice.chronicle.collection.HealthConnectRecordType.STEPS), health.healthConnectRecordTypes)
        // Options the old entry did not carry take the server's own defaults.
        assertEquals(AndroidSourceSetting.defaultFor(AndroidCollectionSource.HEALTH_CONNECT).collectionCadence, health.collectionCadence)
        val accelerometer = checkNotNull(setting.android.sources.getValue(AndroidCollectionSource.SENSOR_ACCELEROMETER).sensorPolicy)
        assertEquals(setOf(AndroidSensorType.accelerometer), accelerometer.sensors)
        assertEquals(listOf(10, 20, 120), listOf(accelerometer.samplingRateHz, accelerometer.dutyCycleActiveSeconds,
            accelerometer.dutyCyclePeriodSeconds))
        assertEquals(AndroidSourceSetting.defaultFor(AndroidCollectionSource.SENSOR_LINEAR_ACCELERATION).sensorPolicy,
            setting.android.sources.getValue(AndroidCollectionSource.SENSOR_LINEAR_ACCELERATION).sensorPolicy)
        assertEquals(AndroidSourceSetting.defaultFor(AndroidCollectionSource.ACCESSIBILITY_INTERACTION).interactionPolicy,
            setting.android.sources.getValue(AndroidCollectionSource.ACCESSIBILITY_INTERACTION).interactionPolicy)
        assertEquals(setOf(false), setOf(AndroidCollectionSource.CALL_LOG, AndroidCollectionSource.SMS_LOG)
            .map { setting.android.sources.getValue(it).enabled }.toSet())

        // On an iPhone the old usage_events module was Screen Time; every other iOS source keeps its default (off,
        // except Chronicle Diagnostics, on by default like Android's).
        assertEquals(setOf(IosCollectionSource.SCREEN_TIME), setting.ios.sources.keys)
        val screenTime = setting.ios.sources.getValue(IosCollectionSource.SCREEN_TIME)
        assertEquals(listOf(true, true, 2), listOf(screenTime.enabled, screenTime.required, screenTime.consentEpoch))
        assertEquals(setOf(IosCollectionSource.SCREEN_TIME, IosCollectionSource.CHRONICLE_DIAGNOSTICS),
            setting.ios.effectiveEnabledSources())
        return stored
    }

    /** The ledger keeps its version 2 rows as issued; the server reads them as the migrated setting. */
    private fun assertLedgerKeptAndReadAsVersion3(connection: Connection, before: List<Pair<Int, JsonNode>>, stored: JsonNode) {
        assertEquals(before, ledger(connection))
        val ledger = CollectionSettingsRepository(connection)
        val revisions = ledger.through(study, 2)
        assertEquals(listOf(1, 2), revisions.map { it.settingsVersion })
        // The ledger reads the issued revision as devices do: every active source of each section at its effective setting.
        val migrated = mapper.treeToValue(stored, CollectionSettings::class.java)
        val issued = ledger.issued(study, 2)
        assertEquals(migrated.android.effectiveSources(), issued.android.sources)
        assertEquals(migrated.ios.effectiveSources(), issued.ios.sources)
        assertEquals(migrated.settingsVersion, issued.settingsVersion)
        assertEquals(1, revisions.first().android.sources.getValue(AndroidCollectionSource.USAGE_EVENTS).consentEpoch)
        assertEquals(1, revisions.first().ios.sources.getValue(IosCollectionSource.SCREEN_TIME).consentEpoch)

        // Saving the migrated setting again at its own version is the same evidence; a different one is refused.
        connection.prepareStatement("UPDATE studies SET settings = settings WHERE study_id = ?").use {
            it.setObject(1, study); assertEquals(1, it.executeUpdate())
        }
        val conflict = assertThrows(SQLException::class.java) {
            connection.prepareStatement(
                "UPDATE studies SET settings = jsonb_set(settings, " +
                    "'{DataCollection,android,sources,android_battery,enabled}', 'false') WHERE study_id = ?",
            ).use { it.setObject(1, study); it.executeUpdate() }
        }
        assertEquals("23505", conflict.sqlState)
    }

    private fun assertAcknowledgmentsNamePlatformBuildAndSources(connection: Connection) {
        val rows = connection.prepareStatement("""
            SELECT id, platform, build, acknowledged_modules::text, declined_modules::text, unavailable_modules::text
            FROM participant_collection_acknowledgment WHERE study_id = ?
        """.trimIndent()).use {
            it.setObject(1, study)
            it.executeQuery().use { result ->
                buildMap {
                    while (result.next()) put(result.getObject(1, UUID::class.java), (2..6).map { column -> result.getString(column) })
                }
            }
        }
        // interaction_events is the research flavour's accessibility source, so the Android decision was the research build.
        assertEquals(listOf("android", "research",
            """["android_accessibility_interaction", "android_battery", "android_usage_events"]""",
            """["android_sensor_accelerometer"]""", "[]"), rows.getValue(androidAck))
        // On the iPhone the old ids name its Screen Time and battery; sensor and accessibility ids name no iOS source.
        assertEquals(listOf("ios", "app_store", """["ios_screen_time"]""", "[]", """["ios_battery"]"""), rows.getValue(iphoneAck))

        // The server's decision reader reads each device's decisions under its platform.
        val decisions = CollectionDecisionRepository(connection)
        val iphoneHistory = decisions.history(study, IPHONE_PARTICIPANT, iphone)
        assertEquals(CollectionPlatform.ios, iphoneHistory.platform)
        assertEquals(mapOf<CollectionSource, IssuedCollectionDecisionState>(IosCollectionSource.SCREEN_TIME to
            IssuedCollectionDecisionState.ACCEPTED, IosCollectionSource.BATTERY to IssuedCollectionDecisionState.UNAVAILABLE),
            iphoneHistory.current().mapValues { it.value.state })
        val androidHistory = decisions.history(study, ANDROID_PARTICIPANT, androidDevice)
        assertEquals(CollectionPlatform.android, androidHistory.platform)
        assertEquals(IssuedCollectionDecisionState.DECLINED,
            androidHistory.current().getValue(AndroidCollectionSource.SENSOR_ACCELEROMETER).state)

        val missingPlatform = assertThrows(SQLException::class.java) {
            connection.prepareStatement("""
                INSERT INTO participant_collection_acknowledgment (id, study_id, participant_id, source_random_device_id,
                    acknowledged_modules, acknowledged_at, decision_seq)
                VALUES (gen_random_uuid(), ?, ?, 'device', '[]', now(), 9)
            """.trimIndent()).use {
                it.setObject(1, study)
                it.setString(2, ANDROID_PARTICIPANT)
                it.executeUpdate()
            }
        }
        assertEquals("23502", missingPlatform.sqlState)
    }

    private fun assertEnrollmentReceiptsNameTheDevicePlatformsSources(connection: Connection) {
        val receipts = connection.prepareStatement("""
            SELECT access_code_id, enrollment_enabled_modules::text, enrollment_required_modules::text
            FROM participant_form_access_codes WHERE study_id = ?
        """.trimIndent()).use {
            it.setObject(1, study)
            it.executeQuery().use { result ->
                buildMap { while (result.next()) put(result.getObject(1, UUID::class.java), result.getString(2) to result.getString(3)) }
            }
        }
        assertEquals("""["android_battery", "android_sensor_accelerometer", "android_usage_events"]""" to
            """["android_usage_events"]""", receipts.getValue(androidCode))
        assertEquals("""["ios_battery", "ios_screen_time"]""" to """["ios_screen_time"]""", receipts.getValue(iphoneCode))
    }

    private fun assertIosBatteryMovedAndAndroidBatteryStayed(connection: Connection) {
        val kept = connection.prepareStatement("SELECT sample_id FROM battery_telemetry WHERE study_id = ?").use {
            it.setObject(1, study)
            it.executeQuery().use { rows -> buildSet { while (rows.next()) add(rows.getString(1)) } }
        }
        assertEquals(setOf(ANDROID_SAMPLE), kept)
        val moved = connection.prepareStatement("""
            SELECT record_id, random_device_id, recorded_at, timezone, level, state, low_power_mode, observed_by,
                   producer_version
            FROM ios_battery WHERE study_id = ? AND participant_id = ? ORDER BY level
        """.trimIndent()).use {
            it.setObject(1, study); it.setString(2, IPHONE_PARTICIPANT)
            it.executeQuery().use { rows ->
                buildList {
                    while (rows.next()) add(listOf(rows.getObject(1, UUID::class.java), rows.getObject(2, UUID::class.java),
                        rows.getObject(3, OffsetDateTime::class.java).toInstant(), rows.getString(4), rows.getDouble(5),
                        rows.getString(6), rows.getObject(7), rows.getString(8), rows.getString(9)))
                }
            }
        }
        val legacyId = connection.prepareStatement("SELECT md5('ios_battery:' || ?)::uuid").use {
            it.setString(1, LEGACY_IOS_SAMPLE)
            it.executeQuery().use { rows -> assertTrue(rows.next()); rows.getObject(1, UUID::class.java) }
        }
        assertEquals(listOf(
            listOf(iosBatteryId, iphone, capturedAt.toInstant(), "America/Santiago", 0.42, "charging", true, null, "2026.11.01 (41)"),
            listOf(legacyId, iphone, capturedAt.toInstant(), "America/Santiago", 0.8, "unplugged", null, null, null),
        ), moved)
        assertNull(moved.first()[7])
    }

    /** Every mapped id is a source of the platform the mapping files it under. */
    private fun assertMappingNamesOnlySourcesOfItsPlatform(connection: Connection) {
        val mapping = connection.createStatement().use { statement ->
            statement.executeQuery("SELECT platform, new_id FROM chronicle_collection_source_id_map_v3()").use { rows ->
                buildList { while (rows.next()) add(rows.getString(1) to rows.getString(2)) }
            }
        }
        assertTrue(mapping.isNotEmpty())
        // The hardware-sensor list stopped being a setting on 19 Dec 2026; readers ignore its id, which stays mapped.
        val retired = setOf("android_sensor_availability")
        assertTrue(retired.none { CollectionSource.fromIdOrNull(it) != null })
        mapping.filter { it.second !in retired }.forEach { (platform, id) ->
            assertEquals(id, CollectionPlatform.valueOf(platform), CollectionSource.fromIdOrNull(id)?.platform)
        }
        assertEquals(mapping.size, mapping.map { it.second }.toSet().size)
    }

    private fun ledger(connection: Connection): List<Pair<Int, JsonNode>> = connection.prepareStatement(
        "SELECT settings_version, setting::text FROM data_collection_settings_revisions WHERE study_id = ? ORDER BY settings_version",
    ).use {
        it.setObject(1, study)
        it.executeQuery().use { rows -> buildList { while (rows.next()) add(rows.getInt(1) to mapper.readTree(rows.getString(2))) } }
    }

    private companion object {
        const val V10 = V10CollectionInstall.V10
        const val ANDROID_PARTICIPANT = V10CollectionInstall.ANDROID_PARTICIPANT
        const val IPHONE_PARTICIPANT = V10CollectionInstall.IPHONE_PARTICIPANT
        const val ANDROID_SAMPLE = V10CollectionInstall.ANDROID_SAMPLE
        const val LEGACY_IOS_SAMPLE = V10CollectionInstall.LEGACY_IOS_SAMPLE
    }
}
