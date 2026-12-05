package com.openlattice.chronicle.services.upload

import com.openlattice.chronicle.UsageEnrollmentFixtures.UPLOAD_ROW_CAP
import com.openlattice.chronicle.collection.BatterySample
import com.openlattice.chronicle.storage.StorageResolver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.mockito.Mockito
import java.util.UUID

/**
 * Pins the input guards on the battery_telemetry ingestion path (the newest
 * collection module). Two guards matter and are asserted with mocked storage:
 *  - an empty batch short-circuits to 0 WITHOUT opening a DB connection, and
 *  - an oversized batch (> UPLOAD_ROW_CAP) is rejected before any storage is touched.
 * The per-row insert + ON CONFLICT idempotency need a real DB and are covered by
 * the Testcontainers e2e suite. Before this test the service had no coverage.
 */
class BatteryTelemetryUploadServiceTest {

    private val storageResolver = Mockito.mock(StorageResolver::class.java)
    private lateinit var service: BatteryTelemetryUploadService
    private val deviceId = UUID.randomUUID()

    @Before
    fun setUp() {
        service = BatteryTelemetryUploadService(storageResolver)
    }

    @Test
    fun emptyBatchReturnsZeroWithoutTouchingStorage() {
        val result = service.upload(UUID.randomUUID(), "p1", deviceId, emptyList())
        assertEquals("An empty battery batch must be a no-op returning 0", 0, result)
        // No DB connection should be opened for an empty batch.
        Mockito.verifyNoInteractions(storageResolver)
    }

    @Test
    fun uploadRejectsBatchLargerThanTheRowCap() {
        val sample = Mockito.mock(BatterySample::class.java)
        val tooLarge = List(UPLOAD_ROW_CAP + 1) { sample }
        try {
            service.upload(UUID.randomUUID(), "p1", deviceId, tooLarge)
            fail("Expected upload of ${tooLarge.size} samples to be rejected (max $UPLOAD_ROW_CAP)")
        } catch (e: IllegalArgumentException) {
            assertTrue(
                "Rejection should mention the batch is too large, was: ${e.message}",
                e.message?.contains("too large") == true,
            )
        }
        Mockito.verifyNoInteractions(storageResolver)
    }

    @Test
    fun uploadAcceptsABatchAtTheRowCap() {
        val sample = Mockito.mock(BatterySample::class.java)
        val atLimit = List(UPLOAD_ROW_CAP) { sample }
        // The size guard passes, so the batch reaches storage; only that storage failure may come back.
        val unavailable = IllegalStateException("synthetic storage failure")
        Mockito.`when`(storageResolver.getPlatformStorage()).thenThrow(unavailable)
        val failure = assertThrows(IllegalStateException::class.java) { service.upload(UUID.randomUUID(), "p1", deviceId, atLimit) }
        assertSame(unavailable, failure)
        Mockito.verify(storageResolver).getPlatformStorage()
    }
}
