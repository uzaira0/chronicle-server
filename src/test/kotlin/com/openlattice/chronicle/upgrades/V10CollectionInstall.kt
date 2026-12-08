package com.openlattice.chronicle.upgrades

import com.geekbeast.mappers.mappers.ObjectMappers
import com.openlattice.chronicle.contract.ChronicleContractTestSchema
import com.openlattice.chronicle.contract.seedEnrolledParticipant
import java.sql.Connection
import java.sql.DriverManager
import java.time.OffsetDateTime
import java.util.UUID
import org.junit.Assert.assertEquals
import org.testcontainers.containers.PostgreSQLContainer

/**
 * A database as release 2026.12.4 left it: schema V10 (no acknowledgment platform or build), Flyway at V10, and the
 * collection records of one study. The study has one DataCollection setting of version 2 with two ledger revisions; an
 * Android participant and an iPhone-only participant each have a device, a mobile key, an acknowledgment and an
 * enrollment receipt naming module ids; battery_telemetry holds the iPhone's rows next to an Android row; the iPhone
 * participant also has a connectivity_state_events row and a health_metrics row, which have no iOS table.
 */
internal class V10CollectionInstall {
    private val mapper = ObjectMappers.getJsonMapper()
    val study: UUID = UUID.randomUUID()
    val androidDevice: UUID = UUID.fromString("a0000000-0000-4000-8000-000000000001")
    val iphone: UUID = UUID.fromString("10000000-0000-4000-8000-000000000002")
    val androidKey: UUID = UUID.randomUUID()
    val iphoneKey: UUID = UUID.randomUUID()
    val androidAck: UUID = UUID.randomUUID()
    val iphoneAck: UUID = UUID.randomUUID()
    val androidCode: UUID = UUID.randomUUID()
    val iphoneCode: UUID = UUID.randomUUID()
    val iosBatteryId: UUID = UUID.randomUUID()
    val capturedAt: OffsetDateTime = OffsetDateTime.parse("2026-11-20T08:30:00-03:00")

    /** One enrolled phone: its participant, its device and the mobile key that device records decisions with. */
    data class Phone(val participant: String, val device: UUID, val key: UUID)

    val androidPhone: Phone get() = Phone(ANDROID_PARTICIPANT, androidDevice, androidKey)
    val iphonePhone: Phone get() = Phone(IPHONE_PARTICIPANT, iphone, iphoneKey)

    fun install(postgres: PostgreSQLContainer<*>) = install(postgres.jdbcUrl, postgres.username, postgres.password)

    /** The same install over JDBC; tests/selfhost-py/V10CollectionDrill.java installs it for the update drill. */
    fun install(jdbcUrl: String, user: String, password: String) {
        DriverManager.getConnection(jdbcUrl, user, password).use { connection ->
            ChronicleContractTestSchema.applyFrameworkBootstrap(connection)
            connection.createStatement().use {
                it.execute("ALTER TABLE participant_collection_acknowledgment DROP COLUMN platform, DROP COLUMN build")
            }
        }
        FlywayMigrationService.baseConfiguration().target(V10.toString())
            .dataSource(jdbcUrl, user, password).load().migrate()
        DriverManager.getConnection(jdbcUrl, user, password).use { connection ->
            seedStudy(connection)
            seedDevice(connection, ANDROID_PARTICIPANT, androidDevice, androidKey, "Android")
            seedDevice(connection, IPHONE_PARTICIPANT, iphone, iphoneKey, "Ios")
            seedAcknowledgment(connection, androidAck, androidPhone,
                acknowledged = listOf("usage_events", "battery_telemetry", "interaction_events"),
                declined = listOf("sensor_accelerometer"), unavailable = emptyList())
            // The iPhone build of the time reported every module it could not collect unavailable.
            seedAcknowledgment(connection, iphoneAck, iphonePhone,
                acknowledged = listOf("usage_events"), declined = emptyList(),
                unavailable = listOf("battery_telemetry", "sensor_accelerometer", "interaction_events"))
            seedEnrollmentReceipt(connection, androidCode, androidPhone)
            seedEnrollmentReceipt(connection, iphoneCode, iphonePhone)
            seedBattery(connection)
            seedIphoneConnectivityAndHealth(connection)
        }
    }

    private fun seedStudy(connection: Connection) {
        connection.prepareStatement(
            "INSERT INTO studies (study_id, title, settings, modules) VALUES (?, 'v10 collection', ?::jsonb, ?::jsonb)",
        ).use {
            it.setObject(1, study)
            it.setString(2, """{"DataCollection": ${v2Setting(settingsVersion = 1, usageEpoch = 1)}}""")
            it.setString(3, """{"CHRONICLE_DATA_COLLECTION": {}}""")
            assertEquals(1, it.executeUpdate())
        }
        // A second revision, so the ledger holds two version 2 rows.
        publishV2Setting(connection, settingsVersion = 2, usageEpoch = 2)
        seedEnrolledParticipant(connection, study, ANDROID_PARTICIPANT)
        seedEnrolledParticipant(connection, study, IPHONE_PARTICIPANT)
    }

    /** A researcher saving the study's DataCollection setting as the module-era server did. */
    fun publishV2Setting(connection: Connection, settingsVersion: Int, usageEpoch: Int) {
        connection.prepareStatement("UPDATE studies SET settings = ?::jsonb WHERE study_id = ?").use {
            it.setString(1, """{"DataCollection": ${v2Setting(settingsVersion, usageEpoch)}}""")
            it.setObject(2, study)
            assertEquals(1, it.executeUpdate())
        }
    }

    /** A version 2 setting as the module-era server stored it. */
    fun v2Setting(settingsVersion: Int, usageEpoch: Int): String = """
        {"@class": "com.openlattice.chronicle.collection.AndroidDataCollectionSetting", "version": 2,
         "settingsVersion": $settingsVersion,
         "modules": {
           "usage_events": {"enabled": true, "required": true, "consentEpoch": $usageEpoch,
                            "collectionCadence": {"intervalSeconds": 900, "jitterSeconds": 0}},
           "battery_telemetry": {"enabled": true, "required": false, "consentEpoch": 1,
                                 "collectionCadence": {"intervalSeconds": 600, "jitterSeconds": 30}},
           "health_connect": {"enabled": true, "healthConnectRecordTypes": ["steps"]},
           "sensor_accelerometer": {"enabled": true, "consentEpoch": 1,
                                    "sensorPolicy": {"@class": "com.openlattice.chronicle.android.AndroidSensorSetting",
                                                     "sensors": ["accelerometer", "gyroscope"], "samplingRateHz": 10,
                                                     "dutyCycleActiveSeconds": 20, "dutyCyclePeriodSeconds": 120}},
           "sensor_linear_acceleration": {"enabled": false, "sensorPolicy": {}},
           "interaction_events": {"enabled": true, "interactionPolicy": {}},
           "communication_log": {"enabled": false},
           "time_use_diary": {"enabled": true},
           "upload_telemetry": {"enabled": true, "collectionCadence": {"intervalSeconds": 900, "jitterSeconds": 0}},
           "location": {"required": true}
         }}
    """.trimIndent()

    private fun seedDevice(connection: Connection, participant: String, device: UUID, key: UUID, type: String) {
        connection.prepareStatement(
            "INSERT INTO devices (study_id, random_device_id, participant_id, device_type, source_device) VALUES (?, ?, ?, ?, '{}'::jsonb)",
        ).use {
            it.setObject(1, study); it.setObject(2, device); it.setString(3, participant); it.setString(4, type)
            assertEquals(1, it.executeUpdate())
        }
        connection.prepareStatement("""
            INSERT INTO api_keys (key_id, study_id, key_hash, key_prefix, scope, created_by, expires_at, participant_id,
                random_device_id)
            VALUES (?, ?, ?, 'v10', 'WRITE', 'v10-migration', now() + interval '1 day', ?, ?)
        """.trimIndent()).use {
            it.setObject(1, key); it.setObject(2, study); it.setString(3, key.toString()); it.setString(4, participant)
            it.setObject(5, device)
            assertEquals(1, it.executeUpdate())
        }
    }

    /** A V10 acknowledgment row: module ids, no platform or build. */
    fun seedAcknowledgment(
        connection: Connection,
        id: UUID,
        phone: Phone,
        acknowledged: List<String>,
        declined: List<String>,
        unavailable: List<String>,
        decisionSeq: Int = 1,
    ) {
        connection.prepareStatement("""
            INSERT INTO participant_collection_acknowledgment (id, study_id, participant_id, source_random_device_id,
                acknowledged_modules, declined_modules, unavailable_modules, acknowledged_at, settings_version,
                disclosure_version, manifest_digest, evidence_access_code_id, evidence_api_key_id, collection_trigger,
                decision_seq)
            VALUES (?, ?, ?, ?, ?::jsonb, ?::jsonb, ?::jsonb, now(), 2, 'v1', ?, ?, ?, 'ENROLLMENT', ?)
        """.trimIndent()).use {
            it.setObject(1, id); it.setObject(2, study); it.setString(3, phone.participant)
            it.setString(4, phone.device.toString())
            it.setString(5, mapper.writeValueAsString(acknowledged))
            it.setString(6, mapper.writeValueAsString(declined))
            it.setString(7, mapper.writeValueAsString(unavailable))
            it.setString(8, "a".repeat(64)); it.setObject(9, UUID.randomUUID()); it.setObject(10, phone.key)
            it.setInt(11, decisionSeq)
            assertEquals(1, it.executeUpdate())
        }
    }

    /** An exchanged enrollment invitation bound to [phone]'s device, naming the ids the participant was shown. */
    fun seedEnrollmentReceipt(
        connection: Connection,
        code: UUID,
        phone: Phone,
        enabled: String = """["usage_events", "battery_telemetry", "sensor_accelerometer"]""",
        required: String = """["usage_events"]""",
    ) {
        connection.prepareStatement("""
            INSERT INTO participant_form_access_codes (
                access_code_id, token_hash, study_id, participant_id, form_kind, issuer_type, issued_by,
                expires_at, exchanged_at, enrollment_attempt_id, enrollment_source_device_hash,
                enrollment_random_device_id, enrollment_manifest_digest, enrollment_request_hash,
                enrollment_proposed_key_hash, enrollment_replay_expires_at, enrollment_settings_version,
                enrollment_disclosure_version, enrollment_enabled_modules, enrollment_required_modules
            ) VALUES (?, decode(md5(?::text), 'hex'), ?, ?, 'ENROLLMENT', 'RESEARCHER', 'v10-migration',
                      now() + interval '1 day', now(), ?, repeat('1', 64), ?, repeat('2', 64), repeat('3', 64),
                      repeat('4', 64), now() + interval '1 hour', 2, 'v1', ?::jsonb, ?::jsonb)
        """.trimIndent()).use {
            it.setObject(1, code); it.setString(2, code.toString()); it.setObject(3, study); it.setString(4, phone.participant)
            it.setObject(5, UUID.randomUUID()); it.setObject(6, phone.device); it.setString(7, enabled); it.setString(8, required)
            assertEquals(1, it.executeUpdate())
        }
    }

    /** The iOS upload's row, a device-less row of the iPhone-only participant with a legacy id, and an Android row. */
    private fun seedBattery(connection: Connection) {
        connection.prepareStatement("""
            INSERT INTO battery_telemetry (study_id, participant_id, sample_id, sample_timestamp, timezone, level_percent,
                charging_state, low_power_mode, random_device_id, device_type, producer_version)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
        """.trimIndent()).use { statement ->
            fun row(participant: String, id: String, level: Int, state: String, lowPower: Boolean?, device: UUID?,
                    type: String?, producer: String?) {
                statement.setObject(1, study); statement.setString(2, participant); statement.setString(3, id)
                statement.setObject(4, capturedAt); statement.setString(5, "America/Santiago"); statement.setInt(6, level)
                statement.setString(7, state); statement.setObject(8, lowPower); statement.setObject(9, device)
                statement.setString(10, type); statement.setString(11, producer)
                assertEquals(1, statement.executeUpdate())
            }
            row(IPHONE_PARTICIPANT, iosBatteryId.toString(), 42, "CHARGING", true, iphone, "Ios", "2026.11.01 (41)")
            row(IPHONE_PARTICIPANT, LEGACY_IOS_SAMPLE, 80, "DISCHARGING", null, null, null, null)
            row(ANDROID_PARTICIPANT, ANDROID_SAMPLE, 55, "DISCHARGING", null, androidDevice, "Android", "2026.11.01 (80)")
        }
    }

    /** Rows of tables with no device column and no iOS table: V11 leaves them in place and counts them. */
    private fun seedIphoneConnectivityAndHealth(connection: Connection) {
        connection.prepareStatement("""
            INSERT INTO connectivity_state_events (study_id, participant_id, event_id, sample_timestamp, timezone,
                event_type, transport, connected, metered, validated)
            VALUES (?, ?, 'iphone-network-1', ?, 'America/Santiago', 'CHANGED', 'WIFI', true, false, true)
        """.trimIndent()).use {
            it.setObject(1, study); it.setString(2, IPHONE_PARTICIPANT); it.setObject(3, capturedAt)
            assertEquals(1, it.executeUpdate())
        }
        connection.prepareStatement("""
            INSERT INTO health_metrics (study_id, participant_id, event_id, sample_timestamp, timezone, metric_type,
                metric_value, unit, start_millis, end_millis, source_package)
            VALUES (?, ?, 'iphone-steps-1', ?, 'America/Santiago', 'steps', 120, 'count', 0, 60000, NULL)
        """.trimIndent()).use {
            it.setObject(1, study); it.setString(2, IPHONE_PARTICIPANT); it.setObject(3, capturedAt)
            assertEquals(1, it.executeUpdate())
        }
    }

    companion object {
        const val V10 = 10
        const val ANDROID_PARTICIPANT = "android-participant"
        const val IPHONE_PARTICIPANT = "iphone-participant"
        const val ANDROID_SAMPLE = "android-battery-1"
        const val LEGACY_IOS_SAMPLE = "ios-battery-legacy-1"
    }
}
