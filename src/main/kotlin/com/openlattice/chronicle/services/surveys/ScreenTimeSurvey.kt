package com.openlattice.chronicle.services.surveys

import com.openlattice.chronicle.settings.AppUsageFrequency
import com.openlattice.chronicle.storage.ScreenTimeUsageCaptures
import com.openlattice.chronicle.storage.StorageLayout
import com.openlattice.chronicle.storage.SurveyEnrollment
import com.openlattice.chronicle.survey.ScreenTimeCoverage
import java.sql.Connection
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

internal data class SurveyListing(val apps: List<ListedApp>, val coverage: ScreenTimeCoverage? = null) {
    val canConfirmEmpty: Boolean get() = coverage == null ||
        (coverage.expectedHours > 0 && coverage.completeHours == coverage.expectedHours)
}

/** One cumulative reading, already reduced to the latest revision of a device or bundle hour. */
internal data class ScreenTimeHour(
    val start: Instant,
    val end: Instant,
    val captured: Instant,
    val updated: Instant?,
    val deviceHour: Boolean,
    val bundle: String?,
    val label: String?,
    val seconds: Int,
) {
    val complete: Boolean get() = captured >= end && updated != null && updated >= end
}

/** Read on the admission transaction. Both layouts store Screen Time on platform storage. */
internal fun screenTimeHours(
    connection: Connection, study: UUID, participant: String, device: UUID, span: OpenEndRange<Instant>,
): List<ScreenTimeHour> {
    val modern = StorageLayout.isModern(connection)
    val start = span.start.atOffset(ZoneOffset.UTC)
    val end = span.endExclusive.atOffset(ZoneOffset.UTC)
    return connection.prepareStatement(ScreenTimeUsageCaptures.newestSurveyCapturesSql(modern)).use { statement ->
        statement.setObject(1, study)
        statement.setString(2, participant)
        statement.setObject(3, device)
        if (modern) ScreenTimeUsageCaptures.bindModernRange(statement, 4, start, end)
        else {
            statement.setObject(4, start)
            statement.setObject(5, end)
        }
        statement.executeQuery().use { rows ->
            fun time(column: String) = rows.getObject(column, OffsetDateTime::class.java)?.toInstant()
            buildList {
                while (rows.next()) add(ScreenTimeHour(
                    checkNotNull(time("observation_start")), checkNotNull(time("observation_end")),
                    checkNotNull(time("captured_at")), time("screen_time_updated_at"),
                    rows.getString("row_kind") == "deviceHour", rows.getString("bundle_identifier"),
                    rows.getString("app_name"), rows.getInt("duration_seconds"),
                ))
            }
        }
    }
}

/** Never clip or split a cumulative total across enrollment, pause, or study-zone block boundaries. */
internal fun screenTimeListing(
    date: LocalDate,
    rules: AppUsageDayRules,
    enrollment: SurveyEnrollment,
    readings: List<ScreenTimeHour>,
    excluded: Set<String>,
): SurveyListing {
    val window = checkNotNull(AppUsageDays.window(date, rules.zone, enrollment))
    val hours = AppUsageDays.blocks(date, rules.zone, AppUsageFrequency.HOURLY).filter { hour ->
        hour.start >= window.start && hour.endExclusive <= window.endExclusive &&
            enrollment.closed.none { it.start < hour.endExclusive && it.endExclusive > hour.start }
    }.associateBy { it.start }
    val eligible = readings.filter { hours[it.start]?.endExclusive == it.end }
    val complete = eligible.groupBy { it.start }.count { (_, rows) ->
        rows.any { it.deviceHour } && rows.all { it.complete && (it.deviceHour || it.seconds == 0 || !it.bundle.isNullOrBlank()) }
    }
    val apps = eligible.asSequence().filter { !it.deviceHour && it.complete && it.seconds > 0 }
        .filter { !it.bundle.isNullOrBlank() && it.bundle !in excluded }
        .groupBy { checkNotNull(it.bundle) }.mapNotNull { (bundle, samples) ->
            if (samples.sumOf { it.seconds.toLong() } < rules.thresholdSeconds) return@mapNotNull null
            val label = samples.filterNot { it.label.isNullOrBlank() }.maxByOrNull { it.captured }?.label ?: bundle
            val blocks = when (rules.frequency) {
                AppUsageFrequency.DAILY -> listOf(AppUsageDays.bounds(date, rules.zone))
                AppUsageFrequency.HOURLY -> samples.map { it.start }.distinct().sorted().map { hours.getValue(it) }
            }
            ListedApp(bundle, label, blocks)
        }.sortedWith(compareBy({ it.label.lowercase() }, { it.app }))
    return SurveyListing(apps, ScreenTimeCoverage(hours.size, complete))
}
