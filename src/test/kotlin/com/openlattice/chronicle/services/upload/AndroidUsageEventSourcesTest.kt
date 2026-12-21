package com.openlattice.chronicle.services.upload

import com.openlattice.chronicle.android.ChronicleUsageEvent
import com.openlattice.chronicle.android.usageInteractionType
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.OffsetDateTime
import java.util.UUID

class AndroidUsageEventSourcesTest {
    @Test
    fun originalChronicleDropsTheStandbyBucketButKeepsTheQueuedEvent() {
        // A phone enrolled before the manifest carried the switch may have queued a populated type 11 row.
        val event = ChronicleUsageEvent(
            appPackageName = "example.app",
            interactionType = usageInteractionType(11),
            eventType = 11,
            timestamp = OffsetDateTime.parse("2026-12-20T12:00:00Z"),
            timezone = "UTC",
            applicationLabel = "Example",
            standbyBucket = 10,
            clientEventId = UUID.randomUUID(),
        )
        assertEquals(event, AndroidUsageEventSources.storedFields(event, originalChronicle = false))
        assertEquals(event.copy(standbyBucket = null), AndroidUsageEventSources.storedFields(event, originalChronicle = true))
    }
}
