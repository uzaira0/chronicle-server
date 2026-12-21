package com.openlattice.chronicle.services.upload

import com.openlattice.chronicle.collection.AndroidActivityRecognitionEvent
import com.openlattice.chronicle.collection.AndroidAppNetworkUsageEvent
import com.openlattice.chronicle.collection.AndroidAudioActivityEvent
import com.openlattice.chronicle.collection.AndroidAudioContentEvent
import com.openlattice.chronicle.collection.AndroidConnectivityStateEvent
import com.openlattice.chronicle.collection.AndroidDeviceSettingsEvent
import com.openlattice.chronicle.collection.AndroidHealthMetricEvent
import com.openlattice.chronicle.collection.AndroidInAppSection
import com.openlattice.chronicle.collection.AndroidNotificationEntry
import com.openlattice.chronicle.collection.AndroidSharedDeviceUseAnswer
import com.openlattice.chronicle.collection.AndroidSystemEvent
import com.openlattice.chronicle.collection.AndroidInteractionEvent
import com.openlattice.chronicle.collection.AndroidNotificationActivityEvent
import com.openlattice.chronicle.collection.AndroidSleepEvent
import com.openlattice.chronicle.collection.BatterySample
import com.openlattice.chronicle.collection.IosBatteryEvent
import com.openlattice.chronicle.collection.IosMotionActivitySample
import com.openlattice.chronicle.collection.IosNetworkPathEvent
import com.openlattice.chronicle.collection.IosPedometerBin
import com.openlattice.chronicle.collection.IosScreenStateEvent
import com.openlattice.chronicle.collection.IosSoundClassificationWindow
import com.openlattice.chronicle.collection.IosUserIdentificationPrompt
import com.openlattice.chronicle.postgres.postgresText
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

internal fun StorageIngest.batterySample(data: List<BatterySample>): Int =
    write(5, "android_battery", "android_battery_readings", data.map { e ->
        IngestRow(e.id, e.timestamp).apply {
            fields["zone_id"] = zone(e.timezone)
            fields["build_id"] = build("android", e.producerVersion)
            fields["battery_scale"] = 100
            fields["battery_level"] = e.levelPercent
            fields["charging_state"] = code("battery_telemetry.charging_state", e.chargingState.name)
            fields["plug_type"] = code("battery_telemetry.plug_type", e.plugType.name)
            fields["temperature_deci_c"] = e.temperatureDeciC
            fields["voltage_millivolts"] = e.voltageMillivolts
            fields["health"] = code("battery_telemetry.health", e.health.name)
            fields["trigger"] = code("battery_telemetry.trigger", e.trigger.name)
        }
    })

internal fun StorageIngest.androidInteractionEvent(data: List<AndroidInteractionEvent>): Int =
    write(6, "android_accessibility_interaction", "android_interaction_events", data.map { e ->
        IngestRow(e.id, e.timestamp).apply {
            fields["zone_id"] = zone(e.timezone)
            fields["build_id"] = build("android", null)
            fields["event_type"] = code("interaction_events.event_type", e.eventType.name)
            fields["grid_rows"] = e.gridRows
            fields["grid_cols"] = e.gridCols
            fields["grid_row"] = e.gridRow
            fields["grid_col"] = e.gridCol
            fields["element_role"] = e.elementRole
            fields["foreground_package"] = e.foregroundPackage
            fields["position_source"] = code("interaction_events.position_source", e.positionSource?.name)
            fields["node_bounds_left_pixels"] = e.nodeBoundsLeft
            fields["node_bounds_top_pixels"] = e.nodeBoundsTop
            fields["node_bounds_right_pixels"] = e.nodeBoundsRight
            fields["node_bounds_bottom_pixels"] = e.nodeBoundsBottom
            fields["display_id"] = e.displayId
            fields["raw_x_pixels"] = e.rawX
            fields["raw_y_pixels"] = e.rawY
            fields["screen_width_pixels"] = e.screenWidth
            fields["screen_height_pixels"] = e.screenHeight
            fields["normalized_x"] = e.normalizedX
            fields["normalized_y"] = e.normalizedY
            fields["scroll_delta_x_pixels"] = e.scrollDeltaX
            fields["scroll_delta_y_pixels"] = e.scrollDeltaY
            fields["event_uptime_millis"] = e.eventTimeMillis
            fields["episode_id"] = e.episodeId
            fields["dwell_since_previous_millis"] = e.dwellMillisSincePrev
            fields["orientation"] = e.orientation
            fields["screen_density_dpi"] = e.screenDensityDpi
            fields["scroll_velocity_x_pixels_per_second"] = e.scrollVelocityX
            fields["scroll_velocity_y_pixels_per_second"] = e.scrollVelocityY
            fields["is_scroll_reversed"] = e.scrollReversed
        }
    })

internal fun StorageIngest.androidAudioActivityEvent(data: List<AndroidAudioActivityEvent>): Int =
    write(7, "android_audio_activity", "android_audio_events", data.map { e ->
        IngestRow(e.id, e.timestamp).apply {
            fields["zone_id"] = zone(e.timezone)
            fields["build_id"] = build("android", null)
            fields["event_type"] = code("app_audio_activity.event_type", e.eventType.name)
            fields["is_audio_active"] = e.audioActive
            fields["audio_package"] = e.audioPackage
            fields["content_type"] = code("app_audio_activity.content_type", e.contentType?.name)
            fields["playback_state"] = code("app_audio_activity.playback_state", e.playbackState?.name)
            fields["output_route"] = e.outputRoute?.name
            fields["is_route_connected"] = e.routeConnected
            fields["media_volume"] = e.mediaVolume
            fields["media_volume_max"] = e.maxMediaVolume
            fields["ringer_mode"] = code("app_audio_activity.ringer_mode", e.ringerMode?.name)
            fields["is_dnd_active"] = e.dndActive
            fields["is_call_active"] = e.callActive
        }
    })

internal fun StorageIngest.androidAudioContentEvent(data: List<AndroidAudioContentEvent>): Int =
    write(8, "android_audio_content", "android_audio_content_events", data.map { e ->
        IngestRow(e.id, e.timestamp).apply {
            fields["zone_id"] = zone(e.timezone)
            fields["build_id"] = build("android", null)
            fields["audio_package"] = e.audioPackage.postgresText()
            fields["title"] = e.title?.postgresText()
            fields["artist"] = e.artist?.postgresText()
            fields["album"] = e.album?.postgresText()
            fields["duration_millis"] = e.durationMillis
            fields["position_millis"] = e.positionMillis
        }
    })

internal fun StorageIngest.androidNotificationActivityEvent(data: List<AndroidNotificationActivityEvent>): Int =
    write(9, "android_notification_activity", "android_notification_events", data.map { e ->
        IngestRow(e.id, e.timestamp).apply {
            fields["zone_id"] = zone(e.timezone)
            fields["build_id"] = build("android", null)
            fields["event_type"] = code("notification_activity.event_type", e.eventType.name)
            fields["package_name"] = e.packageName.postgresText()
            fields["category"] = e.category?.postgresText()
            fields["is_ongoing"] = e.ongoing
            fields["importance"] = e.importance
        }
    })

internal fun StorageIngest.androidSleepEvent(data: List<AndroidSleepEvent>): Int =
    write(10, "android_sleep_segments", "android_sleep_events", data.map { e ->
        IngestRow(e.id, e.timestamp, e.segmentStartMillis?.let(::millis) ?: e.timestamp).apply {
            fields["zone_id"] = zone(e.timezone)
            fields["build_id"] = build("android", null)
            fields["event_type"] = code("sleep_events.event_type", e.eventType.name)
            clock("segment_start", e.segmentStartMillis?.let(::millis))
            clock("segment_end", e.segmentEndMillis?.let(::millis))
            fields["segment_status"] = code("sleep_events.segment_status", e.segmentStatus?.name)
            fields["confidence_percent"] = e.confidence
            fields["light_level"] = e.light
            fields["motion_level"] = e.motion
        }
    })

internal fun StorageIngest.androidActivityRecognitionEvent(data: List<AndroidActivityRecognitionEvent>): Int =
    write(11, "android_activity_recognition", "android_activity_recognition_events", data.map { e ->
        IngestRow(e.id, e.timestamp).apply {
            fields["zone_id"] = zone(e.timezone)
            fields["build_id"] = build("android", null)
            fields["activity_type"] = code("activity_recognition_events.activity_type", e.activityType.name)
            fields["confidence_percent"] = e.confidence
            fields["transition_type"] = code("activity_recognition_events.transition_type", e.transitionType?.name)
        }
    })

internal fun StorageIngest.androidHealthMetricEvent(data: List<AndroidHealthMetricEvent>): Int =
    write(12, "android_health_connect", "android_health_metrics", data.map { e ->
        IngestRow(e.id, e.timestamp, millis(e.startMillis), millis(e.startMillis)).apply {
            fields["zone_id"] = zone(e.timezone)
            fields["build_id"] = build("android", null)
            fields["metric_type"] = code("health_metrics.metric_type", e.metricType.name)
            fields["metric_value"] = e.value
            fields["unit"] = e.unit
            clock("period_start", millis(e.startMillis))
            clock("period_end", millis(e.endMillis))
            fields["source_package"] = e.sourcePackage
        }
    })

internal fun StorageIngest.androidConnectivityStateEvent(data: List<AndroidConnectivityStateEvent>): Int =
    write(13, "android_connectivity", "android_connectivity_events", data.map { e ->
        IngestRow(e.id, e.timestamp).apply {
            fields["zone_id"] = zone(e.timezone)
            fields["build_id"] = build("android", null)
            fields["event_type"] = code("connectivity_state_events.event_type", e.eventType.name)
            fields["transport"] = code("connectivity_state_events.transport", e.transport.name)
            fields["is_connected"] = e.connected
            fields["is_metered"] = e.metered
            fields["is_validated"] = e.validated
            fields["is_airplane_mode"] = e.airplaneMode
        }
    })

internal fun StorageIngest.androidAppNetworkUsageEvent(data: List<AndroidAppNetworkUsageEvent>): Int =
    write(14, "android_app_network_usage", "android_network_usage_buckets", data.map { e ->
        IngestRow(e.id, e.timestamp, millis(e.bucketStartMillis), millis(e.bucketStartMillis)).apply {
            fields["zone_id"] = zone(e.timezone)
            fields["build_id"] = build("android", null)
            fields["package_name"] = e.packageName
            fields["network_type"] = code("app_network_usage.network_type", e.networkType.name)
            fields["rx_bytes"] = e.rxBytes
            fields["tx_bytes"] = e.txBytes
            clock("bucket_start", millis(e.bucketStartMillis))
            clock("bucket_end", millis(e.bucketEndMillis))
        }
    })

internal fun StorageIngest.androidDeviceSettingsEvent(data: List<AndroidDeviceSettingsEvent>): Int =
    write(4, "android_device_settings", "android_settings_snapshots", data.map { e ->
        IngestRow(e.id, e.timestamp).apply {
            fields["zone_id"] = zone(e.timezone)
            fields["build_id"] = build("android", null)
            fields["is_dark_mode"] = e.darkMode
            fields["font_scale"] = e.fontScale?.toDouble()
            fields["is_accessibility_enabled"] = e.accessibilityEnabled
            fields["is_dnd_active"] = e.dndActive
            fields["is_battery_saver"] = e.batterySaver
            fields["thermal_status"] = code("device_settings.thermal_status", e.thermalStatus?.name)
            fields["is_auto_rotate"] = e.autoRotate
            fields["is_location_enabled"] = e.locationServicesEnabled
            fields["storage_free_bytes"] = e.storageFreeBytes
            fields["storage_total_bytes"] = e.storageTotalBytes
            fields["screen_brightness"] = e.screenBrightness
            fields["is_screen_brightness_auto"] = e.screenBrightnessAuto
            fields["media_volume"] = e.mediaVolume
            fields["media_volume_max"] = e.mediaVolumeMax
            fields["ring_volume"] = e.ringVolume
            fields["ring_volume_max"] = e.ringVolumeMax
            fields["notification_volume"] = e.notificationVolume
            fields["notification_volume_max"] = e.notificationVolumeMax
            fields["alarm_volume"] = e.alarmVolume
            fields["alarm_volume_max"] = e.alarmVolumeMax
            fields["ringer_mode"] = code("device_settings.ringer_mode", e.ringerMode?.name)
            fields["trigger"] = code("device_settings.trigger", e.trigger.name)
            fields["configuration_changes"] = e.configurationChanges?.map { it.postgresText() }
            fields["screen_timeout_millis"] = e.screenTimeoutMillis
            fields["screen_width_pixels"] = e.screenWidthPixels
            fields["screen_height_pixels"] = e.screenHeightPixels
            fields["screen_density_dpi"] = e.screenDensityDpi
            fields["screen_xdpi"] = e.screenXdpi
            fields["screen_ydpi"] = e.screenYdpi
            fields["display_rotation"] = e.displayRotation
            fields["is_stay_awake_while_charging"] = e.stayAwakeWhileCharging
            fields["is_auto_time"] = e.autoTime
            fields["is_auto_time_zone"] = e.autoTimeZone
            fields["is_screen_lock_set"] = e.screenLockSet
            fields["is_chronicle_battery_optimized"] = e.chronicleBatteryOptimized
            fields["is_data_saver_enabled"] = e.dataSaverEnabled
            fields["home_screen_app"] = e.homeScreenApp?.postgresText()
        }
    })

internal fun StorageIngest.iosScreenStateEvent(data: List<IosScreenStateEvent>): Int =
    write(16, "ios_screen_state", "ios_screen_state_events", data.map { e ->
        IngestRow(e.recordId.toString(), e.recordedAt).apply {
            fields["zone_id"] = zone(e.zone)
            fields["build_id"] = build("ios", e.producerVersion)
            fields["kind"] = code("ios_screen_state_events.kind", e.kind.name)
            fields["state"] = code("ios_screen_state_events.state", e.state.name)
            fields["observed_by"] = e.observedBy?.name
        }
    })

internal fun StorageIngest.iosMotionActivitySample(data: List<IosMotionActivitySample>): Int =
    write(17, "ios_motion_activity", "ios_motion_activities", data.map { e ->
        IngestRow(e.recordId.toString(), e.recordedAt, e.startDate).apply {
            fields["zone_id"] = zone(e.zone)
            fields["build_id"] = build("ios", e.producerVersion)
            clock("activity_start", e.startDate)
            fields["confidence"] = code("ios_motion_activity.confidence", e.confidence.name)
            fields["is_stationary"] = e.stationary
            fields["is_walking"] = e.walking
            fields["is_running"] = e.running
            fields["is_automotive"] = e.automotive
            fields["is_cycling"] = e.cycling
            fields["is_unknown"] = e.unknown
        }
    })

internal fun StorageIngest.iosPedometerBin(data: List<IosPedometerBin>): Int =
    write(18, "ios_pedometer", "ios_pedometer_bins", data.map { e ->
        IngestRow(e.recordId.toString(), e.recordedAt, e.binStart).apply {
            fields["zone_id"] = zone(e.zone)
            fields["build_id"] = build("ios", e.producerVersion)
            clock("bin_start", e.binStart)
            clock("bin_end", e.binEnd)
            fields["steps"] = e.steps
            fields["distance_meters"] = e.distanceMeters
            fields["floors_ascended"] = e.floorsAscended
            fields["floors_descended"] = e.floorsDescended
            fields["average_active_pace_seconds_per_meter"] = e.averageActivePace
        }
    })

internal fun StorageIngest.iosBatteryEvent(
    data: List<IosBatteryEvent>, distribution: String = "", buildNumber: String = "",
    operations: Map<UUID, UUID> = emptyMap(),
): Int {
    erasedBatteryIds = checkBatteryCutoff(data, operations)
    val live = data.filterNot { it.recordId in erasedBatteryIds }
    return write(19, "ios_battery", "ios_battery_readings", live.map { e ->
        IngestRow(e.recordId.toString(), e.recordedAt, replayOnly = cutoff != null && e.recordId !in operations).apply {
            fields["zone_id"] = zone(e.zone)
            fields["build_id"] = build("ios", e.producerVersion, distribution, buildNumber)
            fields["level"] = e.level
            fields["state"] = code("ios_battery.state", e.state.name)
            fields["is_low_power_mode"] = e.lowPowerMode
            fields["observed_by"] = e.observedBy.name
        }
    }, sent = data.size)
}

internal fun StorageIngest.iosNetworkPathEvent(data: List<IosNetworkPathEvent>): Int =
    write(20, "ios_network_path", "ios_network_path_events", data.map { e ->
        IngestRow(e.recordId.toString(), e.recordedAt).apply {
            fields["zone_id"] = zone(e.zone)
            fields["build_id"] = build("ios", e.producerVersion)
            fields["status"] = code("ios_network_path_events.status", e.status.name)
            fields["interfaces"] = e.interfaces.map { code("ios_network_path_events.interfaces", it.name) }.sortedBy { it }
            fields["is_expensive"] = e.isExpensive
            fields["is_constrained"] = e.isConstrained
        }
    })

internal fun StorageIngest.iosSoundClassificationWindow(data: List<IosSoundClassificationWindow>): Int =
    write(21, "ios_sound_classification", "ios_sound_classifications", data.map { e ->
        IngestRow(e.recordId.toString(), e.recordedAt, e.windowStart).apply {
            fields["zone_id"] = zone(e.zone)
            fields["build_id"] = build("ios", e.producerVersion)
            clock("window_start", e.windowStart)
            fields["window_seconds"] = e.windowSeconds
            fields["labels"] = e.labels
        }
    })

internal fun StorageIngest.iosUserIdentificationPrompt(data: List<IosUserIdentificationPrompt>): Int =
    write(22, "ios_user_identification", "ios_user_identifications", data.map { e ->
        IngestRow(e.recordId.toString(), e.recordedAt, minOf(e.promptedAt, e.answeredAt ?: e.promptedAt)).apply {
            fields["zone_id"] = zone(e.zone)
            fields["build_id"] = build("ios", e.producerVersion)
            clock("prompted", e.promptedAt)
            clock("answered", e.answeredAt)
            fields["answer"] = e.answer?.wireValue
            fields["prompt_trigger"] = code("ios_user_identification.prompt_trigger", e.trigger.name)
            fields["threshold_minutes"] = e.thresholdMinutes
        }
    })

private fun millis(value: Long) = Instant.ofEpochMilli(value).atOffset(ZoneOffset.UTC)

/** System Events rows: usage-log types 15-18 and 26-29 with their usage identity, and Chronicle's own system rows. */
internal fun StorageIngest.androidSystemEvent(data: List<AndroidSystemEvent>): Int =
    write(28, "android_device_lifecycle", "android_system_events", data.map { e ->
        IngestRow(e.id.toString(), e.timestamp).apply {
            fields["zone_id"] = zone(e.timezone)
            fields["build_id"] = build("android", null)
            fields["event_type"] = e.eventType
            fields["clock_shift_millis"] = e.clockShiftMillis
            fields["android_sdk"] = e.androidSdk
            fields["memory_trim_level"] = e.memoryTrimLevel
            fields["zone_provenance"] = e.timezoneProvenance?.let { usageZoneProvenance(it) }
            fields["usage_identity_version"] = e.usageIdentityVersion
            fields["is_uncertain_reread"] = e.uncertainReread
            fields["app_package_name"] = e.appPackageName.postgresText()
            fields["interaction_type"] = e.interactionType.postgresText()
            fields["android_version"] = e.androidVersion?.postgresText()
            fields["android_build"] = e.androidBuild?.postgresText()
            fields["security_patch"] = e.securityPatch?.postgresText()
            fields["previous_android_version"] = e.previousAndroidVersion?.postgresText()
        }
    })

/** In-App Sections rows, keyed by the App Usage row's clientEventId. */
internal fun StorageIngest.androidInAppSection(data: List<AndroidInAppSection>): Int =
    write(29, "android_usage_events_activity_class", "android_in_app_sections", data.map { e ->
        IngestRow(e.clientEventId.toString(), e.timestamp).apply {
            fields["zone_id"] = zone(e.timezone)
            fields["build_id"] = build("android", null)
            fields["event_type"] = e.eventType
            fields["app_package_name"] = e.appPackageName.postgresText()
            fields["activity_class"] = e.activityClass.postgresText()
        }
    })

/** Shared Device Use answers with the span each labels; the identity time is the prompt. */
internal fun StorageIngest.androidSharedDeviceUse(data: List<AndroidSharedDeviceUseAnswer>): Int =
    write(30, "android_user_identification", "android_shared_device_use", data.map { e ->
        IngestRow(e.id.toString(), e.answeredAt, first = e.promptedAt, identity = e.promptedAt).apply {
            fields["zone_id"] = zone(e.timezone)
            fields["build_id"] = build("android", null)
            clock("prompted", e.promptedAt)
            clock("applies_from", e.appliesFrom)
            clock("applies_until", e.appliesUntil)
            fields["answer"] = e.answer.wireValue
        }
    })

/** Notifications rows: usage-log types 10 and 12. */
internal fun StorageIngest.androidNotificationEntry(data: List<AndroidNotificationEntry>): Int =
    write(31, "android_notifications", "android_notifications", data.map { e ->
        IngestRow(e.clientEventId.toString(), e.timestamp).apply {
            fields["zone_id"] = zone(e.timezone)
            fields["build_id"] = build("android", null)
            fields["event_type"] = e.eventType
            fields["zone_provenance"] = e.timezoneProvenance?.let { usageZoneProvenance(it) }
            fields["usage_identity_version"] = e.usageIdentityVersion
            fields["is_uncertain_reread"] = e.uncertainReread
            fields["app_package_name"] = e.appPackageName.postgresText()
            fields["application_label"] = e.applicationLabel.postgresText()
            fields["interaction_type"] = e.interactionType.postgresText()
        }
    })

/** The two provenance values a phone may claim for a captured zone; anything else refuses the row. */
private fun StorageIngest.usageZoneProvenance(value: String): Int? {
    requireUploadRow(value == "observed_change_log" || value == "reported_at_read") { "Invalid time zone provenance" }
    return code("UsageZoneProvenance", value)
}
