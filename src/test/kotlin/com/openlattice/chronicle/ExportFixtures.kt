package com.openlattice.chronicle

import com.fasterxml.jackson.dataformat.csv.CsvMapper
import com.fasterxml.jackson.dataformat.csv.CsvSchema
import com.openlattice.chronicle.study.ParticipantDataType

/** Independent CSV reader: quoted newlines stay inside a record. */
fun parseExportCsv(body: String): List<Map<String, String>> = CsvMapper().readerFor(Map::class.java)
    .with(CsvSchema.emptySchema().withHeader()).readValues<Map<String, String>>(body).readAll()

/** Documented pilot columns, independent of the production export projection. */
val pilotExportColumns = mapOf(
    // Four sources share the usage upload and table; each export carries its own rows and its own columns.
    ParticipantDataType.AndroidUsageEvents to setOf("app_package_name", "application_label",
        "interaction_type", "event_type", "event_timestamp", "timezone", "uploaded_at", "client_event_id"),
    ParticipantDataType.AndroidUsageEventsActivityClass to setOf("client_event_id", "app_package_name", "interaction_type",
        "event_type", "event_timestamp", "timezone", "activity_class"),
    ParticipantDataType.AndroidDeviceLifecycle to setOf("app_package_name", "application_label", "activity_class",
        "interaction_type", "event_type", "event_timestamp", "timezone", "uploaded_at", "client_event_id"),
    ParticipantDataType.AndroidUserIdentification to setOf("client_event_id", "app_package_name", "event_type",
        "event_timestamp", "timezone", "username"),
    ParticipantDataType.AndroidBattery to setOf("sample_id", "sample_timestamp", "timezone", "level_percent",
        "charging_state", "plug_type", "health", "temperature_deci_c", "voltage_millivolts", "uploaded_at", "low_power_mode",
        "random_device_id", "device_type", "producer_version"),
    ParticipantDataType.AndroidSensorAvailability to setOf("random_device_id", "available_sensors", "reported_at",
        "screen_width_pixels", "screen_height_pixels", "screen_density_dpi", "display_rotation",
        "screen_xdpi", "screen_ydpi", "interaction_pointer_capture_capability"),
    ParticipantDataType.AndroidUploadDiagnostics to setOf("random_device_id", "event_id", "diagnostic_day", "module_family",
        "issue_code", "occurrence_count", "first_occurred_at", "last_occurred_at", "http_status", "error_type", "uploaded_at",
        "capture_hold_reason"),
).mapValues { it.value + setOf("study_id", "participant_id") }
