package com.openlattice.chronicle.controllers

import com.geekbeast.retrofit.RhizomeRetrofitCallException
import com.openlattice.chronicle.UsageEnrollmentFixtures.EnrollmentDevice
import com.openlattice.chronicle.ChronicleServerTests
import com.openlattice.chronicle.UsageEnrollmentFixtures
import com.openlattice.chronicle.android.AndroidSensorSample
import com.openlattice.chronicle.android.AndroidSensorType
import com.openlattice.chronicle.android.ChronicleUsageEvent
import com.openlattice.chronicle.android.ChronicleData
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.study.ParticipantDataType
import com.openlattice.chronicle.study.Study
import com.openlattice.chronicle.util.tests.TestDataFactory
import com.openlattice.chronicle.webhooks.WebhookEventType
import java.time.OffsetDateTime
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class UploadOutboxIntegrationTest : ChronicleServerTests() {
    @Test fun aFailedOutboxInsertRollsBackTheUploadAndAnIdenticalRetryCommitsBoth() {
        val study = clientUser1.studyApi.createStudy(Study(title = "atomic ingest outbox", contact = "test@example.org"))
        UsageEnrollmentFixtures.prepareUsageFixture(clientUser1, study)
        val subject = TestDataFactory.participant()
        val participant = subject.participantId
        clientUser1.studyApi.registerParticipant(study, subject)
        val device = EnrollmentDevice()
        val enrollment = UsageEnrollmentFixtures.enrollUsageFixture(study, participant, device)
        val event = TestDataFactory.chronicleUsageEvents(count = 1).single() as ChronicleUsageEvent
        val batch = ChronicleData(listOf(event.copy(activityClass = "example.Main", user = "Target Child")))
        installFault(study)
        try {
            val failed = assertThrows(RhizomeRetrofitCallException::class.java) {
                enrollment.mobileApi.uploadAndroidUsageEventDataV4(study, participant, device.randomDeviceId, batch)
            }
            assertEquals(500, failed.code)
            assertTrue(UsageEnrollmentFixtures.storedUsageTimestamps(study, participant).isEmpty())
            assertEquals(0, deliveryCount(study))
            hds.connection.use { connection ->
                connection.prepareStatement("UPDATE fixture_upload_outbox_fault SET fail_insert = false WHERE study_id = ?").use {
                    it.setObject(1, study); assertEquals(1, it.executeUpdate())
                }
            }
            assertEquals(1, enrollment.mobileApi.uploadAndroidUsageEventDataV4(study, participant, device.randomDeviceId, batch).acceptedIds.size)
            assertEquals(1, UsageEnrollmentFixtures.storedUsageTimestamps(study, participant).size)
            assertEquals(listOf(ParticipantDataType.AndroidUsageEvents.name to 1), deliveredSubmissions(study))
        } finally {
            hds.connection.use { connection -> connection.createStatement().use {
                it.execute("DROP TRIGGER fixture_upload_outbox_fault ON webhook_deliveries; " +
                    "DROP FUNCTION fixture_upload_outbox_fault(); DROP TABLE fixture_upload_outbox_fault")
            } }
        }
    }

    @Test fun sensorReceiptUploadsQueueOneEventWithTheStoredRowCount() {
        val study = clientUser1.studyApi.createStudy(Study(title = "sensor webhook order", contact = "test@example.org"))
        UsageEnrollmentFixtures.prepareUsageFixture(clientUser1, study, alsoEnabled = setOf(
            AndroidCollectionSource.SENSOR_GYROSCOPE, AndroidCollectionSource.SENSOR_ACCELEROMETER,
            AndroidCollectionSource.SENSOR_LIGHT))
        val subject = TestDataFactory.participant()
        val participant = subject.participantId
        clientUser1.studyApi.registerParticipant(study, subject)
        val device = EnrollmentDevice()
        val enrollment = UsageEnrollmentFixtures.enrollUsageFixture(study, participant, device)
        holdDeliveries(study)
        try {
            fun upload(vararg sensors: AndroidSensorType) {
                val samples = sensors.map { AndroidSensorSample(UUID.randomUUID(), it, OffsetDateTime.now(), "America/Santiago", x = 1f) }
                val receipt = enrollment.mobileApi.uploadAndroidSensorDataReceiptV4(study, participant, device.randomDeviceId, samples)
                assertEquals(samples.size, receipt.acceptedIds.size)
            }
            upload(AndroidSensorType.gyroscope, AndroidSensorType.accelerometer, AndroidSensorType.gyroscope, AndroidSensorType.light)
            upload(AndroidSensorType.light, AndroidSensorType.accelerometer)

            val held = heldDeliveries(study)
            assertEquals("no two deliveries share a claim position", held.size, held.map { it.claimKey }.toSet().size)
            assertEquals(listOf("AndroidSensor" to 4, "AndroidSensor" to 2), held.map { it.dataType to it.recordCount })
        } finally {
            hds.connection.use { connection -> connection.createStatement().use {
                it.execute("DROP TRIGGER fixture_hold_delivery ON webhook_deliveries; " +
                    "DROP FUNCTION fixture_hold_delivery(); DROP TABLE fixture_held_deliveries")
            } }
        }
    }

    private data class HeldDelivery(val dataType: String, val recordCount: Int, val claimKey: Pair<OffsetDateTime, OffsetDateTime>)

    /**
     * Registers a DATA_SUBMITTED receiver for [study] and keeps its deliveries from being sent: each one's claim keys as
     * queued are copied to fixture_held_deliveries, then its available_at moves to infinity. The held study is a row of
     * fixture_held_studies, so the trigger's SQL is one constant statement.
     */
    private fun holdDeliveries(study: UUID) {
        hds.connection.use { connection ->
            connection.createStatement().use {
                it.execute("""
                    CREATE TABLE fixture_held_studies (study_id uuid PRIMARY KEY);
                    CREATE TABLE fixture_held_deliveries (delivery_id uuid PRIMARY KEY, study_id uuid NOT NULL,
                        payload jsonb NOT NULL, available_at timestamptz NOT NULL, created_at timestamptz NOT NULL);
                    CREATE FUNCTION fixture_hold_delivery() RETURNS trigger LANGUAGE plpgsql SECURITY DEFINER
                        SET search_path = public AS ${'$'}${'$'}
                    BEGIN
                        IF EXISTS (SELECT 1 FROM fixture_held_studies WHERE study_id = NEW.study_id) THEN
                            INSERT INTO fixture_held_deliveries
                            VALUES (NEW.delivery_id, NEW.study_id, NEW.payload, NEW.available_at, NEW.created_at);
                            NEW.available_at := 'infinity'::timestamptz;
                        END IF;
                        RETURN NEW;
                    END
                    ${'$'}${'$'};
                    CREATE TRIGGER fixture_hold_delivery BEFORE INSERT ON webhook_deliveries
                    FOR EACH ROW EXECUTE FUNCTION fixture_hold_delivery();
                """.trimIndent())
            }
            connection.prepareStatement("INSERT INTO fixture_held_studies (study_id) VALUES (?)").use {
                it.setObject(1, study)
                assertEquals(1, it.executeUpdate())
            }
            connection.prepareStatement("""
                INSERT INTO webhook_registrations (study_id, url, secret_hash, event_types, created_by)
                VALUES (?, 'https://example.org/held-fixture', 'fixture-secret', ?, 'fixture-researcher')
            """.trimIndent()).use {
                it.setObject(1, study)
                it.setArray(2, connection.createArrayOf("text", arrayOf(WebhookEventType.DATA_SUBMITTED.name)))
                assertEquals(1, it.executeUpdate())
            }
        }
    }

    /** The held deliveries in the dispatcher's claim order. */
    private fun heldDeliveries(study: UUID): List<HeldDelivery> = hds.connection.use { connection ->
        connection.prepareStatement("""
            SELECT payload->'data'->>'dataType', (payload->'data'->>'recordCount')::int, available_at, created_at
            FROM fixture_held_deliveries WHERE study_id = ? ORDER BY available_at, created_at
        """.trimIndent()).use {
            it.setObject(1, study)
            it.executeQuery().use { rows ->
                buildList {
                    while (rows.next()) add(HeldDelivery(rows.getString(1), rows.getInt(2),
                        rows.getObject(3, OffsetDateTime::class.java) to rows.getObject(4, OffsetDateTime::class.java)))
                }
            }
        }
    }

    private fun installFault(study: UUID) {
        hds.connection.use { connection ->
            val sql = checkNotNull(javaClass.getResourceAsStream("/faults/upload-outbox.sql")).bufferedReader().use { it.readText() }
            connection.createStatement().use { it.execute(sql) }
            connection.prepareStatement("INSERT INTO fixture_upload_outbox_fault VALUES (?, true)").use {
                it.setObject(1, study); it.executeUpdate()
            }
            connection.prepareStatement("""
                INSERT INTO webhook_registrations (study_id, url, secret_hash, event_types, created_by)
                VALUES (?, 'https://example.org/held-fixture', 'fixture-secret', ?, 'fixture-researcher')
            """.trimIndent()).use {
                it.setObject(1, study)
                it.setArray(2, connection.createArrayOf("text", arrayOf(WebhookEventType.DATA_SUBMITTED.name)))
                it.executeUpdate()
            }
        }
    }

    private fun deliveredSubmissions(study: UUID): List<Pair<String, Int>> = hds.connection.use { connection ->
        connection.prepareStatement(
            "SELECT payload->'data'->>'dataType', (payload->'data'->>'recordCount')::int FROM webhook_deliveries WHERE study_id = ?",
        ).use {
            it.setObject(1, study)
            it.executeQuery().use { rows -> buildList { while (rows.next()) add(rows.getString(1) to rows.getInt(2)) } }
        }
    }

    private fun deliveryCount(study: UUID): Int = hds.connection.use { connection ->
        connection.prepareStatement("SELECT count(*) FROM webhook_deliveries WHERE study_id = ?").use {
            it.setObject(1, study)
            it.executeQuery().use { rows -> assertTrue(rows.next()); rows.getInt(1) }
        }
    }
}
