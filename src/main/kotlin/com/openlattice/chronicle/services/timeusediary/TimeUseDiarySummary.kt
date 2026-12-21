package com.openlattice.chronicle.services.timeusediary

import com.openlattice.chronicle.timeusediary.TimeUseDiaryQuestionCodes
import com.openlattice.chronicle.timeusediary.TimeUseDiaryResponse
import com.openlattice.chronicle.timeusediary.TimeUseDiarySummarizedDataVariables as V
import com.openlattice.chronicle.timeusediary.TimeUseDiarySummarizedEntity
import java.time.Duration
import java.time.OffsetDateTime

/**
 * The per-diary summary behind the Summarized download, computed from one submission.
 *
 * Upstream created `time_use_diary_summarized` and its download (chronicle-server 9bcbbcd2, aa66da7b, 2022) but only
 * filled it by importing summaries an earlier OpenLattice system had computed; it never computed one for a new
 * submission. The formulas below follow the OpenLattice CAFE analysis code for the same diary
 * (github.com/openlattice/CAFE-data-analysis, `tud_summarise_data.R` and `tud_transform_data.R`, master 578bdad8) and
 * the CAFE paper (Barr et al. 2020, Front. Psychol. 11:1283):
 *
 * - An activity ("block") is one diary entry: the rows that share a start time. Its minutes are end minus start
 *   (`duration = endtime - starttime` in minutes, tud_transform_data.R:340).
 * - `<x>_mins` is the sum of the minutes of the entries in that category, `<x>_blocks` their number
 *   (`bathroom_hours = sum(duration[Grooming])/60`, `primary_media_blocks = sum(Media use)`, tud_summarise_data.R:36-37,
 *   68-71; minutes here, so no division by 60).
 * - Co-viewing is primary media with an adult present (`screen_adult_coviewing_hours = duration[screen & adults_present]`,
 *   tud_summarise_data.R:58; `adults_present` = parent figure, grandparent or childcare adult, tud_transform_data.R:82).
 * - Background TV, background audio and adult media count an entry when the parent answered that it was present
 *   (`background_media_tv_blocks = sum(background_media_tv)`, `background_tv_full_hours`, tud_summarise_data.R:18-30;
 *   "background media" is TV or audio, the R `background_media` over every background type).
 * - `screen_1hfromsleeping_blocks` counts screen entries that end less than one hour before the next sleep starts
 *   (`sum(screen & time_to_sleep < 1)`, tud_summarise_data.R:55; `time_to_sleep` from an entry's end to the closest
 *   later sleep start, tud_transform_data.R:420-438). A screen entry is any entry with screen media as the primary or a
 *   secondary activity or with TV in the background (the R `screen` flag reads every media row of the entry,
 *   tud_transform_data.R:218). Sleep starts are napping entries and the night's bedtime (`dayEndTime`).
 *
 * - `screen_during_Eating_proportion`, `screen_during_Playing_proportion` and `screen_during_sleeping_proportion`:
 *   of the minutes spent eating, playing (indoors and outdoors together) or napping, the fraction in entries with a
 *   screen on, i.e. (minutes of that category's entries with a screen) / (minutes of all that category's entries).
 *   A screen is on for an entry when screen media is its primary or a secondary activity or its background TV answer is
 *   "Yes, ..." (the `screen` flag above; background audio is not a screen). Whole entries count: an entry with a screen
 *   counts all its minutes. A category with no minutes leaves its proportion empty, not 0. Sleeping covers nap entries
 *   only: the form stores night sleep as clock answers (`bedTimeBeforeActivityDay`, `dayEndTime`,
 *   `wakeUpTimeAfterActivityDay`) and untimed night questions, not as entries with a start and an end.
 *   The original scripts and Barr et al. 2020 name these columns without a formula.
 *
 * Every other Summarized column copies the diary's own answer under that code, all values in time order, as the
 * daytime and nighttime downloads write them.
 */
internal object TimeUseDiarySummary {
    // The English option values the diary stores (chronicle-web i18n/en/translation.json, primary_activities).
    private val categories = linkedMapOf(
        "bathroom" to "Bathroom/grooming",
        "childcare" to "Attending school/childcare",
        "eating" to "Eating/Drinking",
        "media" to "Using screen media (videos, apps, chat, etc.)",
        "other_at_home" to "Doing other activities at home (cooking, chores, etc.)",
        "play_inside" to "Playing indoors",
        "play_outside" to "Playing outdoors",
        "reading" to "Reading or listening to a story (paper book, eBook, audiobook, etc.)",
    )
    private const val NAPPING = "Napping/sleeping"
    private val MEDIA = categories.getValue("media")

    // caregiver_options and collaborator_options answers that name an adult.
    private val adultCompany = setOf(
        "A parent or parental figure", "A grandparent", "Another adult",
        "A parent or another caregiver/adult", "Both adult(s) and child(ren)",
    )

    // bg_media_options: every "Yes, ..." answer means present; "No" and "Don't know" do not.
    private fun present(answer: Set<String>?): Boolean = answer.orEmpty().any { it.startsWith("Yes") }

    private val copiedAnswers = listOf(
        V.FAMILY_ID, V.WAVE_ID, V.SLEEP_ARRANGEMENT, V.BG_AUDIO_NIGHT, V.DAY_TIME_END, V.DAY_OF_WEEK,
        V.TYPICAL_SLEEP_PATTERN, V.WAKE_UP_COUNT, V.TYPICAL_DAY, V.SECONDARY_BOOK_TITLE, V.TODAY_WAKE_UP_TIME,
        V.PRIMARY_MEDIA_NAME, V.DAY_START_TIME, V.NON_TYPICAL_DAY_REASON, V.BG_TV_NIGHT, V.PRIMARY_BOOK_TITLE,
        V.SECONDARY_MEDIA_NAME, V.NON_TYPICAL_SLEEP_REASON,
    )

    private val diaryTimes = setOf(
        TimeUseDiaryQuestionCodes.DAY_START_TIME, TimeUseDiaryQuestionCodes.DAY_END_TIME,
        TimeUseDiaryQuestionCodes.BED_TIME_BEFORE_ACTIVITY_DAY, TimeUseDiaryQuestionCodes.WAKE_UP_TIME_AFTER_ACTIVITY_DAY,
        TimeUseDiaryQuestionCodes.TODAY_WAKEUP_TIME,
    )

    private class Entry(val start: OffsetDateTime, val answers: Map<String, Set<String>>, end: OffsetDateTime?) {
        val activity: String? = answers[TimeUseDiaryQuestionCodes.PRIMARY_ACTIVITY]?.firstOrNull()
        val end: OffsetDateTime? = end
        val minutes: Long = end?.let { Duration.between(start, it).toMinutes() }?.coerceAtLeast(0) ?: 0
        val secondaries: Set<String> = answers["secondaryActivity"].orEmpty()
        val screen: Boolean = activity == MEDIA || MEDIA in secondaries || present(answers["bgTvDay"])
    }

    fun summarize(responses: List<TimeUseDiaryResponse>): List<TimeUseDiarySummarizedEntity> {
        val entries = responses.filter { it.startDateTime != null && it.code !in diaryTimes }
            .groupBy { it.startDateTime!! }
            .toSortedMap()
            .map { (start, rows) -> Entry(start, rows.associate { it.code to it.response }, rows.firstNotNullOfOrNull { it.endDateTime }) }
            .filter { it.activity != null }
        val out = mutableListOf<TimeUseDiarySummarizedEntity>()
        fun put(variable: String, value: Any) { out += TimeUseDiarySummarizedEntity(variable, value) }

        categories.forEach { (name, label) ->
            val matching = entries.filter { it.activity == label }
            put("primary_${name}_mins", matching.sumOf { it.minutes })
            put("primary_${name}_blocks", matching.size)
        }
        val coviewed = entries.filter { it.activity == MEDIA && it.company().any(adultCompany::contains) }
        put(V.PRIMARY_MEDIA_CO_VIEWERS_DURATION, coviewed.sumOf { it.minutes })
        put(V.PRIMARY_MEDIA_CO_VIEWERS_BLOCKS, coviewed.size)

        // A question the study's form never asked stays empty, not zero.
        fun presence(code: String, mins: String, blocks: String, isPresent: (Entry) -> Boolean) {
            if (entries.none { it.answers.containsKey(code) }) return
            val matching = entries.filter(isPresent)
            put(mins, matching.sumOf { it.minutes })
            put(blocks, matching.size)
        }
        presence("bgTvDay", V.BG_TV_DAY_DURATION, V.BG_TV_DAY_BLOCKS) { present(it.answers["bgTvDay"]) }
        presence("bgAudioDay", V.BG_AUDIO_DAY_DURATION, V.BG_AUDIO_DAY_BLOCKS) { present(it.answers["bgAudioDay"]) }
        presence("adultMedia", V.ADULT_MEDIA_DURATION, V.ADULT_MEDIA_BLOCKS) { present(it.answers["adultMedia"]) }
        presence("bgTvDay", V.BG_MEDIA_DAY_DURATION, V.BD_MEDIA_DAY_BLOCKS) {
            present(it.answers["bgTvDay"]) || present(it.answers["bgAudioDay"])
        }

        val bedtime = responses.firstOrNull { it.code == TimeUseDiaryQuestionCodes.DAY_END_TIME }?.endDateTime
        val sleeps = (entries.filter { it.activity == NAPPING }.map { it.start } + listOfNotNull(bedtime)).sorted()
        if (sleeps.isNotEmpty()) {
            put(V.SCREEN_ONE_HOUR_FROM_SLEEPING_BLOCKS, entries.count { it.screenBeforeSleep(sleeps) })
        }

        // The original scripts and Barr et al. 2020 name these
        // columns without a formula. Minutes of the category's entries with a screen over all its minutes; no minutes,
        // no value. Night sleep is not an entry in the submission, so sleeping is naps only.
        fun proportion(variable: String, labels: Set<String>) {
            val matching = entries.filter { it.activity in labels }
            val total = matching.sumOf { it.minutes }
            if (total > 0) put(variable, matching.filter { it.screen }.sumOf { it.minutes }.toDouble() / total)
        }
        proportion(V.SCREEN_DURING_EATING_PROPORTION, setOf(categories.getValue("eating")))
        proportion(V.SCREEN_DURATION_PLAYING_PROPORTION, setOf(categories.getValue("play_inside"), categories.getValue("play_outside")))
        proportion(V.SCREEN_DURING_SLEEPING_DURATION, setOf(NAPPING))

        copiedAnswers.forEach { code ->
            val values = responses.filter { it.code == code }
                .sortedBy { it.startDateTime ?: it.endDateTime }
                .flatMap { it.response }
            if (values.isNotEmpty()) put(code, values)
        }
        return out
    }

    private fun Entry.screenBeforeSleep(sleeps: List<OffsetDateTime>): Boolean {
        if (!screen || end == null) return false
        val next = sleeps.firstOrNull { !it.isBefore(end) } ?: return false
        return Duration.between(end, next) < Duration.ofHours(1)
    }

    private fun Entry.company(): Set<String> = answers["careGiver"].orEmpty() + answers["collaborator"].orEmpty()
}
