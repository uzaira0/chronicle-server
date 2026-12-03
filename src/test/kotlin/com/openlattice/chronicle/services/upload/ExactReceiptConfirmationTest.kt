package com.openlattice.chronicle.services.upload

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule
import com.openlattice.chronicle.android.AndroidSensorSample
import com.openlattice.chronicle.android.AndroidSensorType
import com.openlattice.chronicle.android.RejectedUploadRow
import com.openlattice.chronicle.android.UploadRowRejectionReason
import com.openlattice.chronicle.auditing.AuditingManager
import com.openlattice.chronicle.collection.BatteryChargingState
import com.openlattice.chronicle.collection.BatteryHealth
import com.openlattice.chronicle.collection.BatteryPlugType
import com.openlattice.chronicle.collection.BatterySample
import com.openlattice.chronicle.configuration.ErrorSanitizationConfig
import com.openlattice.chronicle.controllers.ChronicleServerExceptionHandler
import com.openlattice.chronicle.generated.UploadLimits
import com.openlattice.chronicle.services.delete.ServerSweepTestFixture
import com.openlattice.chronicle.storage.AndroidSensorDataWriter
import com.openlattice.chronicle.storage.rls.RLSFixtureContext
import com.zaxxer.hikari.HikariDataSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.mockito.Mockito
import org.springframework.mock.web.MockHttpServletRequest
import java.time.OffsetDateTime
import java.util.UUID

/**
 * An exact receipt acknowledges only samples stored exactly as sent. The comparison is numeric (PostgreSQL JSONB keeps
 * -0.0 as 0), and a sample the stored rows do not confirm is named in the 400 with its reason, so the phone sets aside
 * only that sample; the rest of the batch is rolled back with it and can be resent.
 */
class ExactReceiptConfirmationTest : ServerSweepTestFixture() {
    @get:Rule val fixtureContext = RLSFixtureContext()

    private val captured = OffsetDateTime.parse("2026-11-30T12:00:00Z")

    private fun sensor(values: List<Float>, id: UUID = UUID.randomUUID()) = AndroidSensorSample(
        id, AndroidSensorType.accelerometer, captured, "America/Santiago",
        x = values[0], y = values[1], z = values[2], accuracy = 3, values = values,
    )

    private fun battery(levelPercent: Int, id: String = UUID.randomUUID().toString()) = BatterySample(
        id, captured, "America/Santiago", levelPercent, BatteryChargingState.DISCHARGING, BatteryPlugType.UNPLUGGED,
        220, 4000, BatteryHealth.GOOD, producerVersion = "2026.12.02 (95)",
    )

    private fun storedSensorIds(pool: HikariDataSource, study: UUID): Set<UUID> = pool.connection.use { connection ->
        connection.prepareStatement("SELECT sample_id FROM android_sensor_data WHERE study_id = ?").use { statement ->
            statement.setObject(1, study)
            statement.executeQuery().use { rows -> buildSet { while (rows.next()) add(rows.getObject(1, UUID::class.java)) } }
        }
    }

    /** Red before the fix: the stored JSONB values read back as 0.0, and Float.equals(-0.0f, 0.0f) is false. */
    @Test fun aFirstUploadOfASampleWithNegativeZeroIsConfirmed() = withPlatformStorage("receipt-negative-zero") { study, participant, storage, pool ->
        val device = UUID.randomUUID()
        val flat = sensor(listOf(-0.0f, 9.81f, -0.0f))
        val service = AndroidSensorDataUploadService(storage)

        assertEquals(1, service.uploadWithExactReceipt(study, participant, device, listOf(flat)))
        assertEquals(setOf(flat.id), storedSensorIds(pool, study))
        // The retry of the same capture is the same reading, so it is confirmed too.
        assertEquals(1, service.uploadWithExactReceipt(study, participant, device, listOf(flat)))
    }

    @Test fun readingsCompareNumerically() {
        assertEquals(true, AndroidSensorDataWriter.sameReading(0.0f, -0.0f))
        assertEquals(true, AndroidSensorDataWriter.sameReading(Float.NaN, Float.NaN))
        assertEquals(true, AndroidSensorDataWriter.sameReading(null, null))
        assertEquals(false, AndroidSensorDataWriter.sameReading(0.0f, null))
        assertEquals(false, AndroidSensorDataWriter.sameReading(Float.NaN, 0.0f))
        assertEquals(false, AndroidSensorDataWriter.sameReading(0.25f, 0.3f))
        assertEquals(true, AndroidSensorDataWriter.sameReading(Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY))
    }

    @Test fun aSensorIdHeldElsewhereOrWithOtherContentIsNamedAndTheBatchRollsBack() =
        withPlatformStorage("receipt-sensor-reasons") { study, participant, storage, pool ->
            val device = UUID.randomUUID()
            val service = AndroidSensorDataUploadService(storage)
            val first = sensor(listOf(0.5f, 9.81f, 0.25f))
            val second = sensor(listOf(1.5f, 9.5f, 0.75f))
            service.uploadWithExactReceipt(study, participant, device, listOf(first, second))

            val fresh = sensor(listOf(2.0f, 9.0f, 1.0f))
            val otherDevice = assertThrows(UploadRowRejectedException::class.java) {
                service.uploadWithExactReceipt(study, participant, UUID.randomUUID(), listOf(fresh, first))
            }
            assertEquals(listOf(RejectedUploadRow(first.id.toString(), UploadRowRejectionReason.ID_STORED_ELSEWHERE)),
                otherDevice.rejectedRows)

            val changed = assertThrows(UploadRowRejectedException::class.java) {
                service.uploadWithExactReceipt(study, participant, device, listOf(
                    fresh,
                    first.copy(values = listOf(0.5f, 9.81f, 0.3f)),
                    second.copy(x = 1.25f),
                ))
            }
            assertEquals(listOf(
                RejectedUploadRow(first.id.toString(), UploadRowRejectionReason.CONTENT_DIFFERS, "values"),
                RejectedUploadRow(second.id.toString(), UploadRowRejectionReason.CONTENT_DIFFERS, "x"),
            ), changed.rejectedRows)
            // Nothing of either refused batch was committed; the fresh sample is accepted once resent alone.
            assertEquals(setOf(first.id, second.id), storedSensorIds(pool, study))
            assertEquals(1, service.uploadWithExactReceipt(study, participant, device, listOf(fresh)))
        }

    @Test fun aBatteryIdHeldByAnotherDeviceOrWithOtherContentIsNamed() =
        withPlatformStorage("receipt-battery-reasons") { study, participant, storage, _ ->
            val device = UUID.randomUUID()
            val service = BatteryTelemetryUploadService(storage)
            val stored = battery(42)
            service.uploadWithExactReceipt(study, participant, device, listOf(stored))

            val elsewhere = assertThrows(UploadRowRejectedException::class.java) {
                service.uploadWithExactReceipt(study, participant, UUID.randomUUID(), listOf(battery(43), stored))
            }
            assertEquals(listOf(RejectedUploadRow(stored.id, UploadRowRejectionReason.ID_STORED_ELSEWHERE)), elsewhere.rejectedRows)
            val changed = assertThrows(UploadRowRejectedException::class.java) {
                service.uploadWithExactReceipt(study, participant, device, listOf(stored.copy(levelPercent = 41)))
            }
            assertEquals(listOf(RejectedUploadRow(stored.id, UploadRowRejectionReason.CONTENT_DIFFERS, "levelPercent")),
                changed.rejectedRows)
            assertEquals(1, service.uploadWithExactReceipt(study, participant, device, listOf(stored)))
        }

    /**
     * A sample captured before the participant's erasure cutoff is named as such on both receipt routes (the sensor
     * route checks the cutoff in the controller, then again in the writer), and nothing of the batch is stored.
     */
    @Test fun aSampleBeforeTheErasureCutoffIsNamed() = withPlatformStorage("receipt-cutoff") { study, participant, storage, pool ->
        val device = UUID.randomUUID()
        postgres.createConnection("").use { connection ->
            connection.prepareStatement(
                "INSERT INTO participant_purge_cutoffs VALUES (?, chronicle_participant_block_token(?, ?), ?)",
            ).use { statement ->
                statement.setObject(1, study)
                statement.setObject(2, study)
                statement.setString(3, participant)
                statement.setObject(4, captured)
                statement.executeUpdate()
            }
        }
        val before = captured.minusMinutes(1)
        val erased = sensor(listOf(0.5f, 9.81f, 0.25f)).copy(timestamp = before)
        val fresh = sensor(listOf(0.5f, 9.81f, 0.25f))
        val writer = assertThrows(UploadRowRejectedException::class.java) {
            AndroidSensorDataUploadService(storage).uploadWithExactReceipt(study, participant, device, listOf(fresh, erased))
        }
        assertEquals(listOf(RejectedUploadRow(erased.id.toString(), UploadRowRejectionReason.BEFORE_ERASURE_CUTOFF)), writer.rejectedRows)
        assertEquals(emptySet<UUID>(), storedSensorIds(pool, study))

        val oldBattery = battery(50).copy(timestamp = before)
        val refusal = assertThrows(UploadRowRejectedException::class.java) {
            BatteryTelemetryUploadService(storage).uploadWithExactReceipt(study, participant, device, listOf(battery(51), oldBattery))
        }
        assertEquals(listOf(RejectedUploadRow(oldBattery.id, UploadRowRejectionReason.BEFORE_ERASURE_CUTOFF)), refusal.rejectedRows)
    }

    /** The 400 keeps the row-level code and lists the rows by the IDs the phone sent, with reason and field. */
    @Test fun theRefusalBodyListsTheRejectedRows() {
        val handler = ChronicleServerExceptionHandler(Mockito.mock(AuditingManager::class.java), ErrorSanitizationConfig())
        val rows = listOf(
            RejectedUploadRow("0d6c1f0e-5d2b-4c8e-9a51-1d7f3a2b4c6d", UploadRowRejectionReason.ID_STORED_ELSEWHERE),
            RejectedUploadRow("51e2a7b4-8c3d-4f1e-b2a6-9e0d1c2b3a4f", UploadRowRejectionReason.CONTENT_DIFFERS, "values"),
        )
        val request = MockHttpServletRequest("POST", "/chronicle/v4/study/s/participant/p/android/sensors/receipt")
        val response = handler.handleIllegalArgumentException(request,
            UploadRowRejectedException("2 of 3 sensor samples do not match the stored rows", rejectedRows = rows))
        val body = ObjectMapper().registerModule(JavaTimeModule()).valueToTree<com.fasterxml.jackson.databind.JsonNode>(response.body)

        assertEquals(400, response.statusCode.value())
        assertEquals(UploadLimits.UPLOAD_ROW_REJECTED_CODE, body.path("code").asText())
        assertEquals(listOf(
            mapOf("id" to rows[0].id, "reason" to "ID_STORED_ELSEWHERE"),
            mapOf("id" to rows[1].id, "reason" to "CONTENT_DIFFERS", "field" to "values"),
        ), body.path("rejectedRows").map { row -> row.fields().asSequence().associate { it.key to it.value.asText() } })
        // A row refusal that names no row has no list: the phone splits the batch instead.
        val unnamed = handler.handleIllegalArgumentException(request, UploadRowRejectedException("Duplicate sensor sample IDs"))
        assertEquals(false, ObjectMapper().registerModule(JavaTimeModule())
            .valueToTree<com.fasterxml.jackson.databind.JsonNode>(unnamed.body).has("rejectedRows"))
    }
}
