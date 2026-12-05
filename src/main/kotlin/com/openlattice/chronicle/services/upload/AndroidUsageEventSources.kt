package com.openlattice.chronicle.services.upload

import com.openlattice.chronicle.android.ChronicleUsageEvent
import com.openlattice.chronicle.android.ChronicleUsageEventType
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.collection.CollectionSource
import com.openlattice.chronicle.storage.PostgresEventColumns

/**
 * The one rule for which Android sources a `chronicle_usage_events` row belongs to. Four sources share the usage upload
 * and the table: a device-lifecycle row (package `android`, a power, battery, network or memory event type) is
 * android_device_lifecycle; every other row is android_usage_events, whose activity_class column is
 * android_usage_events_activity_class; a non-empty username column is android_user_identification. Upload consent and
 * the four exports both read this object.
 */
internal object AndroidUsageEventSources {
    private const val LIFECYCLE_PACKAGE = "android"

    /** Event types an Android lifecycle row carries ([ChronicleUsageEvent.eventType], the stored `event_type`). */
    val LIFECYCLE_EVENT_TYPES: Set<Int> = setOf(
        ChronicleUsageEventType.BATTERY_LOW,
        ChronicleUsageEventType.BATTERY_OKAY,
        ChronicleUsageEventType.BATTERY_CHARGING,
        ChronicleUsageEventType.BATTERY_DISCHARGING,
        ChronicleUsageEventType.POWER_SAVE_MODE_ON,
        ChronicleUsageEventType.POWER_SAVE_MODE_OFF,
        ChronicleUsageEventType.NETWORK_CONNECTED,
        ChronicleUsageEventType.NETWORK_DISCONNECTED,
        ChronicleUsageEventType.LOW_MEMORY,
    ).mapTo(linkedSetOf()) { it.value }

    /** SQL true exactly for a stored lifecycle row and false (never null) for every other row. */
    val LIFECYCLE_ROW_SQL: String = "COALESCE(${PostgresEventColumns.APP_PACKAGE_NAME.name} = '$LIFECYCLE_PACKAGE' AND " +
        "${PostgresEventColumns.EVENT_TYPE.name} IN (${LIFECYCLE_EVENT_TYPES.sorted().joinToString(", ")}), false)"

    /** The source of the row itself: device lifecycle or usage events. */
    fun rowSource(event: ChronicleUsageEvent): AndroidCollectionSource =
        if (event.appPackageName == LIFECYCLE_PACKAGE && event.eventType in LIFECYCLE_EVENT_TYPES) {
            AndroidCollectionSource.DEVICE_LIFECYCLE
        } else {
            AndroidCollectionSource.USAGE_EVENTS
        }

    /** Every source a usage batch touches, including the optional columns its events carry. */
    fun uploadSources(events: List<ChronicleUsageEvent>): Set<AndroidCollectionSource> =
        events.flatMapTo(linkedSetOf(), ::uploadSources)

    private fun uploadSources(event: ChronicleUsageEvent): Set<AndroidCollectionSource> = buildSet {
        add(rowSource(event))
        if (rowSource(event) == AndroidCollectionSource.USAGE_EVENTS && event.activityClass != null) {
            add(AndroidCollectionSource.USAGE_EVENTS_ACTIVITY_CLASS)
        }
        if (event.user.isNotEmpty()) add(AndroidCollectionSource.USER_IDENTIFICATION)
    }

    /** Drops the optional columns whose source the participant has not consented to. */
    fun consentedFields(event: ChronicleUsageEvent, consented: Set<CollectionSource>): ChronicleUsageEvent = event.copy(
        activityClass = event.activityClass.takeIf {
            rowSource(event) == AndroidCollectionSource.DEVICE_LIFECYCLE ||
                AndroidCollectionSource.USAGE_EVENTS_ACTIVITY_CLASS in consented
        },
        user = event.user.takeIf { AndroidCollectionSource.USER_IDENTIFICATION in consented }.orEmpty(),
    )
}
