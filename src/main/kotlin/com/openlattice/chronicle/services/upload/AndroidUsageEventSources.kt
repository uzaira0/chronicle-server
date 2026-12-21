package com.openlattice.chronicle.services.upload

import com.openlattice.chronicle.android.ChronicleUsageEvent
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.collection.CollectionSource
import com.openlattice.chronicle.collection.appUsageServiceClass
import com.openlattice.chronicle.collection.usageLogSource
import com.openlattice.chronicle.collection.usageSnapshotSource

/**
 * The App Usage upload (`android`, table chronicle_usage_events) holds App Usage rows alone. Every other data type has
 * its own upload and table, so a row another type owns (System Events, Settings History, Notifications, Chronicle's own
 * 0x10000 rows) or a usage-log type nobody owns yet (above 31) is not stored here; the receipt discards it.
 */
internal object AndroidUsageEventSources {
    /** App Usage when the study routes [event] to App Usage (with the Original Chronicle switch, every type 0-31). */
    fun owner(event: ChronicleUsageEvent, originalChronicle: Boolean): AndroidCollectionSource? =
        if (usageSnapshotSource(event.appPackageName, event.eventType) != null || event.eventType >= CHRONICLE_CODES) {
            null
        } else {
            usageLogSource(event.eventType, originalChronicle)
        }

    fun ownedByAppUsage(event: ChronicleUsageEvent, originalChronicle: Boolean): Boolean =
        owner(event, originalChronicle) == AndroidCollectionSource.USAGE_EVENTS

    fun admitsRow(event: ChronicleUsageEvent, consented: Set<CollectionSource>, originalChronicle: Boolean): Boolean =
        ownedByAppUsage(event, originalChronicle) && AndroidCollectionSource.USAGE_EVENTS in consented

    /** Original Chronicle retains neither the foreground service class nor the standby bucket, even on queued rows. */
    fun storedFields(event: ChronicleUsageEvent, originalChronicle: Boolean): ChronicleUsageEvent =
        event.copy(
            serviceClass = appUsageServiceClass(event.eventType, event.serviceClass, originalChronicle),
            standbyBucket = if (originalChronicle) null else event.standbyBucket,
        )

    /** Chronicle's own rows start at 0x10000; usage-log types are below it. */
    private const val CHRONICLE_CODES = 0x10000
}
