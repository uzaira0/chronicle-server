package com.openlattice.chronicle

import com.fasterxml.jackson.dataformat.csv.CsvMapper
import com.fasterxml.jackson.dataformat.csv.CsvSchema
import com.openlattice.chronicle.study.ParticipantDataType

/** Independent CSV reader: quoted newlines stay inside a record. */
fun parseExportCsv(body: String): List<Map<String, String>> = CsvMapper().readerFor(Map::class.java)
    .with(CsvSchema.emptySchema().withHeader()).readValues<Map<String, String>>(body).readAll()

/** Documented pilot columns, independent of the production export projection. */
val pilotExportColumns = mapOf(
    // App Usage alone: the activity class is In-App Sections and the user label Shared Device Use.
    ParticipantDataType.AndroidAppUsage to setOf("app_package_name", "application_label", "interaction_type", "event_type",
        "event_timestamp", "timezone", "service_class", "standby_bucket", "uploaded_at", "client_event_id",
        "random_device_id", "uncertain_reread"),
    ParticipantDataType.AndroidBattery to setOf("sample_id", "sample_timestamp", "timezone", "trigger", "level_percent",
        "charging_state", "plug_type", "health", "temperature_deci_c", "voltage_millivolts", "uploaded_at", "low_power_mode",
        "random_device_id", "device_type", "producer_version"),
    // Screen size and rotation moved to Settings History.
    ParticipantDataType.AndroidSensorAvailability to setOf("random_device_id", "available_sensors", "reported_at",
        "interaction_pointer_capture_capability"),
    ParticipantDataType.AndroidChronicleDiagnostics to setOf("random_device_id", "event_id", "diagnostic_day", "module_family",
        "issue_code", "occurrence_count", "first_occurred_at", "last_occurred_at", "http_status", "error_type", "uploaded_at",
        "capture_hold_reason", "exit_reason", "app_version_before", "app_version_after", "read_window_start",
        "read_window_end", "rows_returned", "standby_bucket", "background_restricted", "prompt_id", "prompt_outcome"),
).mapValues { it.value + setOf("study_id", "participant_id") }
