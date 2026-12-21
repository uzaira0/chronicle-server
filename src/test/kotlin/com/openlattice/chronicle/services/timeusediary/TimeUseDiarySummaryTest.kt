package com.openlattice.chronicle.services.timeusediary

import com.openlattice.chronicle.timeusediary.TimeUseDiaryResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import java.time.OffsetDateTime

/** Each expected value is worked out by hand from the entries below; see TimeUseDiarySummary for the sources. */
class TimeUseDiarySummaryTest {
    private fun at(time: String) = OffsetDateTime.parse("2026-06-01T$time:00-04:00")

    private fun entry(start: String, end: String, activity: String, vararg answers: Pair<String, Set<String>>) =
        (listOf("primaryActivity" to setOf(activity)) + answers).map { (code, values) ->
            TimeUseDiaryResponse(code, code, values, at(start), at(end))
        }

    private val media = "Using screen media (videos, apps, chat, etc.)"
    private val diary = listOf(
        TimeUseDiaryResponse("activityDate", "activityDate", setOf("2026-06-01"), null, null),
        TimeUseDiaryResponse("dayStartTime", "start", setOf("07:00"), at("07:00"), null),
        TimeUseDiaryResponse("dayEndTime", "end", setOf("20:00"), null, at("20:00")),
        TimeUseDiaryResponse("typicalDay", "typical", setOf("Yes"), null, null),
    ) +
        // 07:00-07:30 grooming, 30 min, TV in the background.
        entry("07:00", "07:30", "Bathroom/grooming", "careGiver" to setOf("A parent or parental figure"),
            "bgTvDay" to setOf("Yes, some of the time"), "bgAudioDay" to setOf("No"), "adultMedia" to setOf("No")) +
        // 07:30-08:15 eating, 45 min, screen media as a secondary activity, parent on their phone.
        entry("07:30", "08:15", "Eating/Drinking", "careGiver" to setOf("A sibling"),
            "secondaryActivity" to setOf(media), "secondaryMediaName" to setOf("Cartoon"),
            "bgTvDay" to setOf("No"), "bgAudioDay" to setOf("Yes, the entire time"), "adultMedia" to setOf("Yes, half of the time")) +
        // 08:15-10:15 media with a grandparent, 120 min.
        entry("08:15", "10:15", media, "careGiver" to setOf("A grandparent"), "primaryMediaName" to setOf("Show A"),
            "bgTvDay" to setOf("Don't know"), "bgAudioDay" to setOf("No"), "adultMedia" to setOf("No")) +
        // 10:15-12:00 playing indoors, 105 min.
        entry("10:15", "12:00", "Playing indoors", "careGiver" to setOf("Another child"),
            "bgTvDay" to setOf("No"), "bgAudioDay" to setOf("No"), "adultMedia" to setOf("No")) +
        // 12:00-12:20 media alone, 20 min, ends 40 min before the 13:00 nap.
        entry("12:00", "12:20", media, "careGiver" to setOf("No one"), "primaryMediaName" to setOf("Show B"),
            "bgTvDay" to setOf("No"), "bgAudioDay" to setOf("No"), "adultMedia" to setOf("No")) +
        // 12:20-13:00 other at home, 40 min.
        entry("12:20", "13:00", "Doing other activities at home (cooking, chores, etc.)", "careGiver" to setOf("A parent or parental figure"),
            "bgTvDay" to setOf("No"), "bgAudioDay" to setOf("No"), "adultMedia" to setOf("No")) +
        // 13:00-14:30 nap, 90 min.
        entry("13:00", "14:30", "Napping/sleeping", "bgTvDay" to setOf("No"), "bgAudioDay" to setOf("No"), "adultMedia" to setOf("No")) +
        // 14:30-17:00 outdoors play, 150 min.
        entry("14:30", "17:00", "Playing outdoors", "careGiver" to setOf("A parent or parental figure"),
            "bgTvDay" to setOf("No"), "bgAudioDay" to setOf("No"), "adultMedia" to setOf("No")) +
        // 17:00-19:30 media with a parent, 150 min, ends 30 min before the 20:00 bedtime.
        entry("17:00", "19:30", media, "careGiver" to setOf("A parent or parental figure"), "primaryMediaName" to setOf("Show C"),
            "bgTvDay" to setOf("No"), "bgAudioDay" to setOf("No"), "adultMedia" to setOf("No")) +
        // 19:30-20:00 reading, 30 min.
        entry("19:30", "20:00", "Reading or listening to a story (paper book, eBook, audiobook, etc.)",
            "careGiver" to setOf("A parent or parental figure"), "primaryBookTitle" to setOf("Moon"),
            "bgTvDay" to setOf("No"), "bgAudioDay" to setOf("No"), "adultMedia" to setOf("No"))

    private val summary = TimeUseDiarySummary.summarize(diary).associate { it.variable to it.value }

    @Test fun categoryMinutesAndBlocks() {
        assertEquals(30L, summary["primary_bathroom_mins"]); assertEquals(1, summary["primary_bathroom_blocks"])
        assertEquals(45L, summary["primary_eating_mins"]); assertEquals(1, summary["primary_eating_blocks"])
        assertEquals(120L + 20 + 150, summary["primary_media_mins"]); assertEquals(3, summary["primary_media_blocks"])
        assertEquals(105L, summary["primary_play_inside_mins"]); assertEquals(1, summary["primary_play_inside_blocks"])
        assertEquals(150L, summary["primary_play_outside_mins"]); assertEquals(1, summary["primary_play_outside_blocks"])
        assertEquals(40L, summary["primary_other_at_home_mins"]); assertEquals(1, summary["primary_other_at_home_blocks"])
        assertEquals(30L, summary["primary_reading_mins"]); assertEquals(1, summary["primary_reading_blocks"])
        assertEquals(0L, summary["primary_childcare_mins"]); assertEquals(0, summary["primary_childcare_blocks"])
    }

    @Test fun coviewingIsPrimaryMediaWithAnAdult() {
        // Grandparent 120 + parent 150; the 20 minutes alone do not count.
        assertEquals(270L, summary["primary_media_coviewers_mins"]); assertEquals(2, summary["primary_media_coviewers_blocks"])
    }

    @Test fun backgroundAndAdultMediaCountEntriesAnsweredYes() {
        assertEquals(30L, summary["bgTvDay_mins"]); assertEquals(1, summary["bgTvDay_blocks"]) // grooming only; "Don't know" is not yes
        assertEquals(45L, summary["bgAudioDay_mins"]); assertEquals(1, summary["bgAudioDay_blocks"])
        assertEquals(30L + 45, summary["bgMediaDay_mins"]); assertEquals(2, summary["bgMediaDay_blocks"])
        assertEquals(45L, summary["adultMedia_mins"]); assertEquals(1, summary["adultMedia_blocks"])
    }

    @Test fun screenEndingWithinAnHourOfSleep() {
        // 12:20 end -> 13:00 nap is 40 min; 19:30 end -> 20:00 bedtime is 30 min. Eating (secondary media) ends
        // 08:15, 4 h 45 before the nap; grooming (background TV) ends 07:30; the 10:15 media end is 2 h 45 before.
        assertEquals(2, summary["screen_1hfromsleeping_blocks"])
    }

    @Test fun answersAreCopiedInTimeOrder() {
        assertEquals(listOf("Show A", "Show B", "Show C"), summary["primaryMediaName"])
        assertEquals(listOf("Cartoon"), summary["secondaryMediaName"])
        assertEquals(listOf("Yes"), summary["typicalDay"])
        assertEquals(listOf("20:00"), summary["dayEndTime"])
    }

    @Test fun proportionsOnTheMainDiary() {
        // Eating: the one 45-minute entry has screen media as a secondary activity: 45 / 45.
        assertEquals(1.0, summary["screen_during_Eating_proportion"] as Double, 1e-12)
        // Playing: indoor 105 + outdoor 150, neither with a screen: 0 / 255 is 0, not empty.
        assertEquals(0.0, summary["screen_during_Playing_proportion"] as Double, 1e-12)
        // Sleeping: the 90-minute nap had no screen: 0 / 90.
        assertEquals(0.0, summary["screen_during_sleeping_proportion"] as Double, 1e-12)
    }

    /** Several entries per category, each way a screen can be on, and the answers that do not count. */
    @Test fun proportionsWeightWholeEntriesByMinutes() {
        val mixed = listOf(TimeUseDiaryResponse("dayEndTime", "end", setOf("20:00"), null, at("20:00"))) +
            // Eating 30 min, TV in the background: screen.
            entry("07:00", "07:30", "Eating/Drinking", "bgTvDay" to setOf("Yes, some of the time")) +
            // Indoor play 60 min with screen media as a side activity: screen.
            entry("08:00", "09:00", "Playing indoors", "secondaryActivity" to setOf(media), "bgTvDay" to setOf("No")) +
            // Outdoor play 120 min, no screen.
            entry("09:00", "11:00", "Playing outdoors", "bgTvDay" to setOf("No")) +
            // Eating 45 min, no screen.
            entry("12:00", "12:45", "Eating/Drinking", "bgTvDay" to setOf("No")) +
            // Nap 60 min with TV on the entire time: screen.
            entry("13:00", "14:00", "Napping/sleeping", "bgTvDay" to setOf("Yes, the entire time")) +
            // Indoor play 30 min: TV "Don't know" is not yes, and background audio is not a screen.
            entry("14:00", "14:30", "Playing indoors", "bgTvDay" to setOf("Don't know"), "bgAudioDay" to setOf("Yes, the entire time")) +
            // Nap 30 min, no screen.
            entry("15:00", "15:30", "Napping/sleeping", "bgTvDay" to setOf("No")) +
            // Screen media as the main activity, 60 min: in no denominator.
            entry("16:00", "17:00", media, "bgTvDay" to setOf("No")) +
            // Eating 15 min with screen media as a side activity: screen.
            entry("18:00", "18:15", "Eating/Drinking", "secondaryActivity" to setOf(media), "bgTvDay" to setOf("No"))
        val values = TimeUseDiarySummary.summarize(mixed).associate { it.variable to it.value }
        assertEquals((30.0 + 15) / (30 + 45 + 15), values["screen_during_Eating_proportion"] as Double, 1e-12) // 45 / 90 = 0.5
        assertEquals(60.0 / (60 + 120 + 30), values["screen_during_Playing_proportion"] as Double, 1e-12) // 60 / 210
        assertEquals(60.0 / (60 + 30), values["screen_during_sleeping_proportion"] as Double, 1e-12) // 60 / 90
    }

    @Test fun aCategoryWithNoMinutesLeavesItsProportionEmpty() {
        // No eating and no nap entries: denominators 0, so those two stay empty; play 0 / 60 is 0.
        val noEatingNoNap = entry("09:00", "10:00", "Playing outdoors", "bgTvDay" to setOf("No")) +
            entry("10:00", "11:00", media, "bgTvDay" to setOf("No"))
        val values = TimeUseDiarySummary.summarize(noEatingNoNap).associate { it.variable to it.value }
        assertFalse(values.containsKey("screen_during_Eating_proportion"))
        assertFalse(values.containsKey("screen_during_sleeping_proportion"))
        assertEquals(0.0, values["screen_during_Playing_proportion"] as Double, 1e-12)
        // A zero-length entry adds no minutes: still empty.
        val zeroLengthNap = entry("13:00", "13:00", "Napping/sleeping", "bgTvDay" to setOf("Yes, some of the time"))
        assertFalse(TimeUseDiarySummary.summarize(zeroLengthNap).any { it.variable == "screen_during_sleeping_proportion" })
    }

    @Test fun questionsTheFormDidNotAskStayEmpty() {
        val osu = diary.filterNot { it.code in setOf("bgTvDay", "bgAudioDay", "adultMedia") }
        val values = TimeUseDiarySummary.summarize(osu).associate { it.variable to it.value }
        for (name in listOf("bgTvDay_mins", "bgAudioDay_blocks", "bgMediaDay_mins", "adultMedia_blocks")) {
            assertFalse(name, values.containsKey(name))
        }
        assertEquals(3, values["primary_media_blocks"])
    }
}
