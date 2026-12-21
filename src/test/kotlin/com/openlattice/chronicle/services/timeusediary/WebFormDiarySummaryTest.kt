package com.openlattice.chronicle.services.timeusediary

import com.fasterxml.jackson.module.kotlin.readValue
import com.geekbeast.mappers.mappers.ObjectMappers
import com.openlattice.chronicle.timeusediary.TimeUseDiaryResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * The fixture is the body chronicle-web's own buildSubmission (components/tud/tud-submit.ts) produces for a
 * three-activity day, generated from the web form and decoded here with the server's JSON mapper,
 * as the submit endpoint decodes it.
 *
 * 07:00-07:30 eating with a parent, screen media as a secondary activity, TV half the time, adult media some of the time.
 * 07:30-19:15 playing indoors with a sibling (705 min), background audio "Don't know".
 * 19:15-20:00 screen media with a grandparent (45 min), "Bluey". Bedtime (dayEndTime) is 20:00.
 */
class WebFormDiarySummaryTest {
    private val responses: List<TimeUseDiaryResponse> = ObjectMappers.getJsonMapper().readValue(
        checkNotNull(javaClass.getResource("/time-use-diary/web-form-submission.json")).readText()
    )
    private val summary = TimeUseDiarySummary.summarize(responses).associate { it.variable to it.value }

    @Test fun categories() {
        assertEquals(30L, summary["primary_eating_mins"]); assertEquals(1, summary["primary_eating_blocks"])
        assertEquals(705L, summary["primary_play_inside_mins"]); assertEquals(1, summary["primary_play_inside_blocks"]) // 07:30 to 19:15
        assertEquals(45L, summary["primary_media_mins"]); assertEquals(1, summary["primary_media_blocks"])
        assertEquals(45L, summary["primary_media_coviewers_mins"]); assertEquals(1, summary["primary_media_coviewers_blocks"]) // grandparent
        assertEquals(0L, summary["primary_reading_mins"]); assertEquals(0, summary["primary_reading_blocks"])
    }

    @Test fun backgroundAndAdultMedia() {
        assertEquals(30L, summary["bgTvDay_mins"]); assertEquals(1, summary["bgTvDay_blocks"])
        assertEquals(0L, summary["bgAudioDay_mins"]); assertEquals(0, summary["bgAudioDay_blocks"]) // "Don't know" is not yes
        assertEquals(30L, summary["bgMediaDay_mins"]); assertEquals(1, summary["bgMediaDay_blocks"])
        assertEquals(30L, summary["adultMedia_mins"]); assertEquals(1, summary["adultMedia_blocks"])
    }

    @Test fun screenWithinAnHourOfSleep() {
        // Media ends 20:00 = bedtime, 0 h before sleep: counts. Eating is screen (secondary media, TV) but ends 07:30,
        // 12.5 h before the 20:00 bedtime: does not count.
        assertEquals(1, summary["screen_1hfromsleeping_blocks"])
    }

    @Test fun copiedAnswers() {
        assertEquals(listOf("Bluey"), summary["primaryMediaName"])
        assertEquals(listOf("Monday"), summary["dayOfWeek"])
        assertEquals(listOf("Yes"), summary["typicalDay"])
        assertEquals(listOf("07:00"), summary["dayStartTime"])
        assertEquals(listOf("20:00"), summary["dayEndTime"])
    }

    @Test fun proportions() {
        // Eating 30 min with a side screen and TV: 30 / 30. Indoor play 705 min, no screen: 0 / 705.
        // No nap and the form stores night sleep only as clock answers, so sleeping has no minutes: empty.
        assertEquals(1.0, summary["screen_during_Eating_proportion"] as Double, 1e-12)
        assertEquals(0.0, summary["screen_during_Playing_proportion"] as Double, 1e-12)
        assertFalse(summary.containsKey("screen_during_sleeping_proportion"))
    }
}
