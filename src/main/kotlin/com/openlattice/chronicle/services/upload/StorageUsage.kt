package com.openlattice.chronicle.services.upload

import com.openlattice.chronicle.android.ANDROID_USAGE_IDENTITY_VERSION
import com.openlattice.chronicle.android.ChronicleUsageEvent
import com.openlattice.chronicle.generated.MAX_CAPTURED_ZONE_LENGTH
import com.openlattice.chronicle.postgres.postgresText
import java.util.UUID

internal fun StorageIngest.usageEvents(events: List<ChronicleUsageEvent>, sent: Int): Set<UUID> {
    write(23, "android_usage_events", "android_usage_events", events.map { event ->
        requireUploadRow(event.clientEventId != null && event.usageIdentityVersion == ANDROID_USAGE_IDENTITY_VERSION &&
            event.uncertainReread != null) { "Unsupported or incomplete Android usage identity" }
        val provenance = event.timezoneProvenance
        requireUploadRow(event.timezone.length <= MAX_CAPTURED_ZONE_LENGTH && '\u0000' !in event.timezone) {
            "Invalid Android usage time zone"
        }
        if (provenance != null) {
            requireUploadRow(event.timezone.isNotBlank() &&
                (provenance == "observed_change_log" || provenance == "reported_at_read")) {
                "Invalid Android usage time zone provenance"
            }
        }
        IngestRow(event.clientEventId.toString(), event.timestamp).apply {
            fields["recorded_offset_seconds"] = event.timestamp.offset.totalSeconds
            clock("occurred", event.timestamp, offset = false)
            fields["event_type"] = event.eventType
            fields["build_id"] = build("android", null)
            // Older clients reported the zone at poll time, or an empty string if unavailable.
            fields["zone_provenance"] = code("UsageZoneProvenance",
                provenance ?: if (event.timezone.isEmpty()) "unknown" else "reported_at_read")
            fields["usage_identity_version"] = event.usageIdentityVersion
            fields["is_uncertain_reread"] = event.uncertainReread
            fields["app_package_name"] = event.appPackageName.postgresText()
            fields["activity_class"] = event.activityClass?.postgresText()
            fields["application_label"] = event.applicationLabel.postgresText()
            fields["username"] = event.user.postgresText()
            fields["timezone"] = event.timezone
            fields["interaction_type"] = event.interactionType.postgresText()
        }
    }, sent)
    return events.mapTo(linkedSetOf()) { checkNotNull(it.clientEventId) }
}
