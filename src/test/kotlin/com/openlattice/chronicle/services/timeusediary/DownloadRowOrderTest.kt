package com.openlattice.chronicle.services.timeusediary

import com.geekbeast.mappers.mappers.ObjectMappers
import com.openlattice.chronicle.data.FileType
import com.openlattice.chronicle.services.delete.ServerSweepTestFixture
import com.openlattice.chronicle.services.download.DataDownloadService
import com.openlattice.chronicle.timeusediary.TimeUseDiaryColumnTitles
import com.openlattice.chronicle.timeusediary.TimeUseDiaryDownloadDataType
import com.openlattice.chronicle.timeusediary.TimeUseDiaryQuestionCodes
import com.openlattice.chronicle.timeusediary.TimeUseDiaryResponse
import com.zaxxer.hikari.HikariDataSource
import org.junit.Assert.assertEquals
import org.junit.Test
import org.mockito.kotlin.mock
import java.time.OffsetDateTime
import java.util.UUID

/**
 * Downloads with no unique sort key list rows in whatever order the table scan returns them, which a restore or any
 * row rewrite changes. Rows here are inserted against the download order (later submission ids first, the earliest
 * date last), so a download that follows insertion order fails; each download must list submissions by
 * (submission date, submission id), and questionnaire answers by (completed at, submission id, question title).
 */
class DownloadRowOrderTest : ServerSweepTestFixture() {
    private val date = OffsetDateTime.parse("2027-04-03T20:00:00-03:00")
    private val earlier = date.minusDays(1)
    private val ids = (1..3).map { UUID.fromString("00000000-0000-4000-8000-00000000000$it") }
    private val first = UUID.fromString("00000000-0000-4000-8000-000000000009")

    @Test
    fun diaryDownloadsListSubmissionsByDateThenSubmissionId() = withPlatformStorage("diary-download-order") { study, participant, storage, pool ->
        val responses = ObjectMappers.getJsonMapper().writeValueAsString(listOf(
            TimeUseDiaryResponse(TimeUseDiaryQuestionCodes.ACTIVITY_DATE, "day", setOf("2027-04-03"), null, null),
            TimeUseDiaryResponse(TimeUseDiaryQuestionCodes.DAY_START_TIME, "start", setOf("08:00"), null, null),
            TimeUseDiaryResponse(TimeUseDiaryQuestionCodes.DAY_END_TIME, "end", setOf("22:00"), null, null),
            TimeUseDiaryResponse(TimeUseDiaryQuestionCodes.WAKE_UP_TIME_AFTER_ACTIVITY_DAY, "wake", setOf("07:00"), null, null),
            TimeUseDiaryResponse(TimeUseDiaryQuestionCodes.PRIMARY_ACTIVITY, "activity", setOf("Home"), date.minusHours(3), date.minusHours(2)),
        ))
        for ((id, at) in ids.reversed().map { it to date } + (first to earlier)) {
            insert(pool, "INSERT INTO time_use_diary_submissions (submission_id, study_id, participant_id, submission_date, submission) " +
                "VALUES (?, ?, ?, ?, ?::jsonb)", id, study, participant, at, responses)
            insert(pool, "INSERT INTO time_use_diary_summarized (submission_id, study_id, participant_id, submission_date, summary_data) " +
                "VALUES (?, ?, ?, ?, '[]'::jsonb)", id, study, participant, at)
        }
        val service = TimeUseDiaryService(storage, mock(), mock())
        val expected = listOf(first) + ids
        for (type in TimeUseDiaryDownloadDataType.entries) {
            for (participants in listOf(null, setOf(participant))) {
                val rows = service.getStudyTUDSubmissions(study, participants, type, earlier.minusHours(1), date.plusHours(1))
                    .flatten().map { it[TimeUseDiaryColumnTitles.SUBMISSION_ID] }
                assertEquals("$type, participants $participants", expected, rows)
            }
        }
    }

    @Test
    fun questionnaireResponsesListByCompletionThenSubmissionThenQuestion() = withPlatformStorage(
        "questionnaire-download-order",
    ) { study, participant, storage, pool ->
        val questionnaire = UUID.randomUUID()
        for ((id, at) in ids.reversed().map { it to date } + (first to earlier)) {
            for (title in listOf("b", "a")) {
                insert(pool, "INSERT INTO questionnaire_submissions (submission_id, study_id, participant_id, questionnaire_id, completed_at, " +
                    "question_title, response) VALUES (?, ?, ?, ?, ?, ?, ARRAY[?])", id, study, participant, questionnaire, at, title, "$id")
            }
        }
        val service = DataDownloadService(storage)
        val rows = service.getQuestionnaireResponses(study, questionnaire)
            .map { it["response"] to it["question_title"] }
        assertEquals((listOf(first) + ids).flatMap { id -> listOf("{$id}" to "a", "{$id}" to "b") }, rows)
        val grouped = service.getQuestionnaireResponses(study, questionnaire, FileType.csv)
            .map { it["submission_id"] to it["question_title"] }
        assertEquals((listOf(first) + ids).flatMap { id -> listOf("$id" to "a", "$id" to "b") }, grouped)
    }

    private fun insert(pool: HikariDataSource, sql: String, vararg values: Any) = pool.connection.use { connection ->
        connection.prepareStatement(sql).use { statement ->
            values.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
            assertEquals(1, statement.executeUpdate())
        }
    }
}
