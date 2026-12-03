package com.openlattice.chronicle.services.upload

import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonInclude
import jakarta.validation.Valid
import jakarta.validation.constraints.AssertTrue
import jakarta.validation.constraints.Min
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Size
import java.time.DateTimeException
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.zone.ZoneRulesException
import java.util.UUID

// Wire contract of POST v4 .../ios/screen-time (chronicle.yaml ScreenTimeUsageEnvelope). The iOS app's
// generated DTOs mirror these names and enum values; change them only together with the API document.

/** What one DeviceActivity record measures: an app or web domain, or (record schema 2) the phone's or a category's hour. */
public enum class ScreenTimeUsageRowKind(private val wireName: String? = null) {
    application,
    webDomain,
    DEVICE_HOUR("deviceHour"),
    CATEGORY_HOUR("categoryHour"),
    ;

    /** The name in JSON and in `ios_screen_time_usage.row_kind`; schema 1 kinds are named as declared. */
    @get:com.fasterxml.jackson.annotation.JsonValue
    public val wire: String
        get() = wireName ?: name
}

public data class ScreenTimeUsageEnvelope(
    @field:Min(value = 1, message = "Schema version must be positive")
    val schemaVersion: Int = 1,

    @field:NotBlank(message = "Random device ID is required")
    @field:Size(max = 255, message = "Random device ID exceeds maximum length")
    val randomDeviceId: String,

    @field:NotBlank(message = "Study ID is required")
    @field:Size(max = 64, message = "Study ID exceeds maximum length")
    val studyId: String,

    @field:NotBlank(message = "Participant ID is required")
    @field:Size(max = 255, message = "Participant ID exceeds maximum length")
    val participantId: String,

    @field:NotNull(message = "Generated-at timestamp is required")
    val generatedAt: OffsetDateTime,

    @field:Valid
    @field:Size(max = 10_000, message = "Screen Time upload exceeds maximum record count")
    val records: List<ScreenTimeUsageRecord>,
) {
    public companion object {
        public const val CAPTURE_SEQUENCE_HEADER: String = "X-Chronicle-Screen-Time-Capture-Sequence"

        /** The highest record schema this server stores; every accepted upload reply names it in [SCHEMA_HEADER]. */
        public const val MAX_SCHEMA_VERSION: Int = 2

        /** Upload reply header naming [MAX_SCHEMA_VERSION]; a server without it stores record schema 1 only. */
        public const val SCHEMA_HEADER: String = "X-Chronicle-Screen-Time-Schema"
    }
}

public data class ScreenTimeUsageRecord(
    @field:NotNull(message = "Record ID is required")
    val id: UUID,

    @field:NotNull(message = "Row kind is required")
    val rowKind: ScreenTimeUsageRowKind,

    @field:NotNull(message = "Captured-at timestamp is required")
    val capturedAt: OffsetDateTime,

    @field:NotNull(message = "Observation start is required")
    val observationStart: OffsetDateTime,

    @field:NotNull(message = "Observation end is required")
    val observationEnd: OffsetDateTime,

    @field:NotBlank(message = "Timezone is required")
    @field:Size(max = 100, message = "Timezone exceeds maximum length")
    val timezoneIdentifier: String,

    @field:Size(max = 500, message = "App name exceeds maximum length")
    val appName: String? = null,

    @field:Size(max = 500, message = "Bundle identifier exceeds maximum length")
    val bundleIdentifier: String? = null,

    @field:Size(max = 500, message = "Web domain exceeds maximum length")
    val webDomain: String? = null,

    @field:Size(max = 500, message = "Category name exceeds maximum length")
    val categoryName: String? = null,

    @field:Min(value = 0, message = "Duration cannot be negative")
    val durationSeconds: Int,

    @field:Min(value = 0, message = "Notification count cannot be negative")
    val notificationCount: Int? = null,

    @field:Min(value = 0, message = "Pickup count cannot be negative")
    val pickupCount: Int? = null,

    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    val captureSequenceGeneration: UUID? = null,

    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    val captureSequence: Long? = null,

    /** deviceHour only: ActivitySegment.firstPickup. */
    val firstPickupAt: OffsetDateTime? = null,

    /** deviceHour only: ActivitySegment.longestActivity, both ends or neither. */
    val longestActivityStart: OffsetDateTime? = null,

    val longestActivityEnd: OffsetDateTime? = null,

    /** deviceHour only: ActivitySegment.totalPickupsWithoutApplicationActivity. */
    @field:Min(value = 0, message = "Pickups without app activity cannot be negative")
    val pickupsWithoutAppCount: Int? = null,

    /** Any row (schema 2): DeviceActivityData.lastUpdatedDate of the capture that produced it. */
    val screenTimeUpdatedAt: OffsetDateTime? = null,

    /** Any row (schema 2): DeviceActivityData.Device.Model ("iPhone", "iPad", or another model name). */
    @field:Size(max = 100, message = "Device model exceeds maximum length")
    val deviceModel: String? = null,
) {
    @get:JsonIgnore
    @get:AssertTrue(message = "Observation end must be after observation start")
    val isObservationRangeValid: Boolean
        get() = observationEnd.isAfter(observationStart)

    internal fun requireValidCaptureSequence(): Unit = requireUploadRow(
        if (captureSequenceGeneration == null) captureSequence == null else (captureSequence ?: 0) > 0,
    ) { "Screen Time record $id must send a positive capture sequence and its generation together" }

    /**
     * Refuses the row unless its labels are those of its [rowKind]: an app names no domain, a domain names no app, a
     * device hour names nothing, and a category hour names only its category.
     */
    internal fun requireLabelsMatchRowKind(): Unit = requireUploadRow(
        when (rowKind) {
            ScreenTimeUsageRowKind.application ->
                webDomain == null && (!bundleIdentifier.isNullOrBlank() || !appName.isNullOrBlank())
            ScreenTimeUsageRowKind.webDomain ->
                webDomain != null && appName == null && bundleIdentifier == null
            ScreenTimeUsageRowKind.DEVICE_HOUR ->
                webDomain == null && appName == null && bundleIdentifier == null && categoryName == null
            ScreenTimeUsageRowKind.CATEGORY_HOUR ->
                webDomain == null && appName == null && bundleIdentifier == null && !categoryName.isNullOrBlank()
        },
    ) { "Screen Time record $id has labels that contradict its row kind $rowKind" }

    /** Keep newer region identifiers even when the installed tzdb cannot resolve a local date for them. */
    internal fun knownZone(): ZoneId? = try {
        ZoneId.of(timezoneIdentifier)
    } catch (_: ZoneRulesException) {
        null
    } catch (_: DateTimeException) {
        throw UploadRowRejectedException("Screen Time record $id has a malformed time zone")
    }

    /**
     * Refuses the row unless the values only a device hour has (first pickup, longest activity, pickups without app
     * activity) sit on a device hour, and its longest activity has both ends with the end after the start.
     */
    internal fun requireDeviceHourValues(): Unit = requireUploadRow(
        (rowKind == ScreenTimeUsageRowKind.DEVICE_HOUR ||
            listOf(firstPickupAt, longestActivityStart, longestActivityEnd, pickupsWithoutAppCount).all { it == null }) &&
            (longestActivityStart == null) == (longestActivityEnd == null) &&
            (longestActivityStart == null || longestActivityEnd?.isAfter(longestActivityStart) == true),
    ) { "Screen Time record $id has device-hour values that do not fit its row kind $rowKind" }

    /** Uses a record schema 2 shape: an hour total, or a field record schema 1 does not have. */
    internal fun needsSchemaTwo(): Boolean =
        rowKind == ScreenTimeUsageRowKind.DEVICE_HOUR || rowKind == ScreenTimeUsageRowKind.CATEGORY_HOUR ||
            listOf(firstPickupAt, longestActivityStart, longestActivityEnd, pickupsWithoutAppCount, screenTimeUpdatedAt, deviceModel)
                .any { it != null }

    /** Refuses a record schema 2 shape in an envelope that declares an earlier [schemaVersion]. */
    internal fun requireFitsSchema(schemaVersion: Int): Unit = requireUploadRow(schemaVersion >= 2 || !needsSchemaTwo()) {
        "Screen Time record $id needs record schema 2 but its envelope declares schema $schemaVersion"
    }
}
