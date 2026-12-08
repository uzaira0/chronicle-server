package com.openlattice.chronicle.services.timeusediary

import com.geekbeast.mappers.mappers.ObjectMappers
import com.openlattice.chronicle.generated.ResearchFieldType
import com.openlattice.chronicle.generated.TimeUseDiaryExportContracts
import com.openlattice.chronicle.services.delete.ServerSweepTestFixture
import com.openlattice.chronicle.timeusediary.TimeUseDiaryDownloadDataType
import com.openlattice.chronicle.timeusediary.TimeUseDiaryQuestionCodes
import com.openlattice.chronicle.timeusediary.TimeUseDiaryResponse
import com.openlattice.chronicle.timeusediary.TimeUseDiarySummarizedEntity
import com.zaxxer.hikari.HikariDataSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.mock
import java.time.OffsetDateTime
import java.util.UUID

/**
 * The contract's typedColumns (ontology TimeUseDiaryDownloadDataType) are what a reader of a diary download types as
 * numbers, and every other column stays text. So each typed column must be a column of its download, a stored diary
 * must download a number there (or a blank where the contract allows one), and no other column may hold a number.
 */
class TimeUseDiaryExportTypesTest : ServerSweepTestFixture() {
    private val date = OffsetDateTime.parse("2027-04-03T20:00:00-03:00")

    @Test
    fun everyTypedColumnIsAColumnOfItsDownload() {
        for (type in TimeUseDiaryDownloadDataType.entries) {
            val missing = TimeUseDiaryExportContracts.typedColumns(type).map { it.title } - type.downloadColumnTitles
            assertEquals("$type typed columns that the download does not have", emptyList<String>(), missing)
        }
    }

    @Test
    fun diaryDownloadsHoldNumbersExactlyInTheTypedColumns() = withPlatformStorage("diary-export-types") { study, participant, storage, pool ->
        val responses = listOf(
            TimeUseDiaryResponse(TimeUseDiaryQuestionCodes.ACTIVITY_DATE, "day", setOf("2027-04-03"), null, null),
            TimeUseDiaryResponse(TimeUseDiaryQuestionCodes.DAY_START_TIME, "start", setOf("08:00"), null, null),
            TimeUseDiaryResponse(TimeUseDiaryQuestionCodes.DAY_END_TIME, "end", setOf("22:00"), null, null),
            TimeUseDiaryResponse(TimeUseDiaryQuestionCodes.WAKE_UP_TIME_AFTER_ACTIVITY_DAY, "wake", setOf("07:00"), null, null),
            TimeUseDiaryResponse(TimeUseDiaryQuestionCodes.WAKE_UP_COUNT, "count", setOf("1 time"), null, null),
            TimeUseDiaryResponse(TimeUseDiaryQuestionCodes.PRIMARY_ACTIVITY, "activity", setOf("Home"), date.minusHours(3), date.minusHours(2)),
            TimeUseDiaryResponse(TimeUseDiaryQuestionCodes.PRIMARY_ACTIVITY, "activity", setOf("Home"), date.minusHours(1), null),
        )
        val summary = listOf(
            TimeUseDiarySummarizedEntity("primary_media_mins", 45),
            TimeUseDiarySummarizedEntity("primary_media_blocks", 3),
            TimeUseDiarySummarizedEntity("screen_during_Eating_proportion", 0.25),
            TimeUseDiarySummarizedEntity("familyId", "007"),
        )
        val mapper = ObjectMappers.getJsonMapper()
        val id = UUID.randomUUID()
        insert(pool, "INSERT INTO time_use_diary_submissions (submission_id, study_id, participant_id, submission_date, submission) " +
            "VALUES (?, ?, ?, ?, ?::jsonb)", id, study, participant, date, mapper.writeValueAsString(responses))
        insert(pool, "INSERT INTO time_use_diary_summarized (submission_id, study_id, participant_id, submission_date, summary_data) " +
            "VALUES (?, ?, ?, ?, ?::jsonb)", id, study, participant, date, mapper.writeValueAsString(summary))
        val service = TimeUseDiaryService(storage, mock(), mock())
        for (type in TimeUseDiaryDownloadDataType.entries) {
            val typed = TimeUseDiaryExportContracts.typedColumns(type).associateBy { it.title }
            val rows = service.getStudyTUDSubmissions(study, null, type, date.minusDays(1), date.plusDays(1)).flatten()
            assertTrue("$type downloads no rows", rows.isNotEmpty())
            for (row in rows) {
                for ((title, value) in row) {
                    val column = typed[title]
                    when {
                        column == null -> assertTrue("$type $title is not a typed column but holds $value", value !is Number)
                        value == "" -> assertTrue("$type $title is blank but not nullable", column.nullable)
                        column.type == ResearchFieldType.INTEGER ->
                            assertTrue("$type $title must be an integer, got $value", value is Long || value is Int)
                        else -> assertTrue("$type $title must be a number, got $value", value is Number)
                    }
                }
            }
        }
    }

    private fun insert(pool: HikariDataSource, sql: String, vararg values: Any) = pool.connection.use { connection ->
        connection.prepareStatement(sql).use { statement ->
            values.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
            assertEquals(1, statement.executeUpdate())
        }
    }
}
