package com.openlattice.chronicle.services.surveys

import com.openlattice.chronicle.settings.AppUsageFrequency
import com.openlattice.chronicle.storage.SurveyEnrollment
import com.openlattice.chronicle.survey.AppUsageDayState
import com.openlattice.chronicle.survey.ScreenTimeCoverage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

class ScreenTimeSurveyTest {
    private val zone = ZoneId.of("America/Chicago")
    private val date = LocalDate.parse("2026-11-01")
    private val hours = AppUsageDays.blocks(date, zone, AppUsageFrequency.HOURLY)
    private val rules = AppUsageDayRules(zone, 60, AppUsageFrequency.HOURLY)
    private val enrollment = SurveyEnrollment(hours.first().start, null, emptyList())

    private fun reading(hour: Int, bundle: String? = "music", seconds: Int = 30): ScreenTimeHour {
        val range = hours[hour]
        val end = range.endExclusive
        return ScreenTimeHour(range.start, end, end, end, bundle == null, bundle, null, seconds)
    }

    @Test fun bothRepeatedHoursHaveDistinctAnswersAndDailyThresholdsUseOnlyCompleteEligibleUsage() {
        val rows = hours.indices.map { reading(it, null) } + listOf(
            reading(2), reading(1), reading(3, "excluded", 1000), reading(1, "short", 59),
            reading(2, "short", 60).copy(updated = hours[2].start), reading(1, "zero", 0),
        )
        fun listed(dayRules: AppUsageDayRules) = screenTimeListing(date, dayRules, enrollment, rows, setOf("excluded"))
        val hourly = listed(rules)
        assertEquals(ScreenTimeCoverage(25, 24), hourly.coverage)
        assertEquals(listOf(ListedApp("music", "music", listOf(hours[1], hours[2]))), hourly.apps)
        val answer = StoredAnswer("music", hours[1].start, date, zone, listOf("Child"))
        assertEquals(AppUsageDayState.NEW_APPS, AppUsageDays.state(hourly.apps, listOf(answer)))
        assertEquals(listOf(AppUsageDays.bounds(date, zone)), listed(rules.copy(frequency = AppUsageFrequency.DAILY)).apps.single().blocks)
    }

    @Test fun theSameBundleOnTwoDeviceFamiliesAsksOncePerHour() {
        val rows = listOf(reading(1, null), reading(1), reading(1))
        val listing = screenTimeListing(date, rules, enrollment, rows, emptySet())
        assertEquals(listOf(hours[1]), listing.apps.single().blocks)
    }

    @Test fun missingStaleAndUnidentifiedEvidenceNeverCertifyAnEmptyDay() {
        val enrollment = enrollment.copy(from = hours[1].start.plusSeconds(1), until = hours[5].start.plusSeconds(1),
            closed = listOf(hours[3].start..<hours[3].start.plusSeconds(1)))
        fun listing(vararg rows: ScreenTimeHour) = screenTimeListing(date, rules.copy(thresholdSeconds = 0),
            enrollment, rows.toList(), emptySet())
        val valid = reading(2, null)
        val other = reading(4, null)
        assertEquals(ScreenTimeCoverage(2, 1), listing(valid).coverage)
        assertFalse(listing(valid, other.copy(updated = null)).canConfirmEmpty)
        assertFalse(listing(valid, other, reading(2, "")).canConfirmEmpty)
        assertFalse(listing(valid, other.copy(captured = other.start)).canConfirmEmpty)
        val result = listing(valid, other, reading(1), reading(2, seconds = 0), reading(3), reading(5))
        assertTrue(result.apps.isEmpty())
        assertTrue(result.canConfirmEmpty)
    }
}
