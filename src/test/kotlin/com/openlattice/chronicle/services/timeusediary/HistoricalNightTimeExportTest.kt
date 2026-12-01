package com.openlattice.chronicle.services.timeusediary

import com.geekbeast.mappers.mappers.ObjectMappers
import com.openlattice.chronicle.ids.HazelcastIdGenerationService
import com.openlattice.chronicle.participants.ParticipantStats
import com.openlattice.chronicle.services.delete.ServerSweepTestFixture
import com.openlattice.chronicle.services.studies.StudyService
import com.openlattice.chronicle.storage.StorageResolver
import com.openlattice.chronicle.study.StudySettings
import com.openlattice.chronicle.study.StudySettingType
import com.openlattice.chronicle.timeusediary.TimeUseDiaryColumnTitles
import com.openlattice.chronicle.timeusediary.TimeUseDiaryDownloadDataType
import com.openlattice.chronicle.timeusediary.TimeUseDiaryQuestionCodes
import com.openlattice.chronicle.timeusediary.TimeUseDiaryResponse
import com.openlattice.chronicle.timeusediary.TimeUseDiarySettings
import com.zaxxer.hikari.HikariDataSource
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Test
import org.mockito.Mockito
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

class HistoricalNightTimeExportTest : ServerSweepTestFixture() {
    @Test
    fun historicalSleepIsAnchoredToDiaryDayAcrossLaterDownloadsAndDstDates() {
        val studyId = UUID.randomUUID()
        seed(studyId, "p")
        pool("historical-night-time-export").use { pool ->
            val storage = mock<StorageResolver>()
            whenever(storage.getPlatformStorage()).thenReturn(pool)
            whenever(storage.getPlatformReadStorage()).thenReturn(pool)
            val service = TimeUseDiaryService(storage, mock(), mock())
            for (day in listOf("2020-10-01", "2020-03-08", "2020-11-01")) {
                val start = OffsetDateTime.parse("${day}T08:00:00-05:00")
                val responses = listOf(
                    TimeUseDiaryResponse(TimeUseDiaryQuestionCodes.PRIMARY_ACTIVITY, "activity", setOf("Home"), start, start.plusHours(1)),
                    TimeUseDiaryResponse(TimeUseDiaryQuestionCodes.ACTIVITY_DATE, "date", setOf(day), null, null),
                    TimeUseDiaryResponse(TimeUseDiaryQuestionCodes.DAY_START_TIME, "start", setOf("08:00"), null, null),
                    TimeUseDiaryResponse(TimeUseDiaryQuestionCodes.DAY_END_TIME, "end", setOf("22:00"), null, null),
                    TimeUseDiaryResponse(TimeUseDiaryQuestionCodes.TODAY_WAKEUP_TIME, "wake", setOf("07:00"), null, null),
                )
                for (downloadedAt in listOf(start.plusDays(2), start.plusDays(7))) {
                    val submissionId = UUID.randomUUID()
                    insertSubmission(pool, studyId, submissionId, downloadedAt, responses)
                    val exported = service.getStudyTUDSubmissions(
                        studyId, null, TimeUseDiaryDownloadDataType.NightTime,
                        downloadedAt.minusMinutes(1), downloadedAt.plusMinutes(1),
                    ).toList().single().single()
                    assertEquals(9L, exported[TimeUseDiaryColumnTitles.SLEEP_HOURS])
                    assertEquals(studyId, exported[TimeUseDiaryColumnTitles.STUDY_ID])
                    assertEquals(submissionId, exported[TimeUseDiaryColumnTitles.SUBMISSION_ID])
                    assertEquals("p", exported[TimeUseDiaryColumnTitles.PARTICIPANT_ID])
                    assertEquals(downloadedAt.toInstant(),
                        (exported[TimeUseDiaryColumnTitles.TIMESTAMP] as OffsetDateTime).toInstant())
                }
            }
        }
    }

    @Test
    fun overnightDiaryMeasuresElapsedHoursAcrossSantiagoClockChanges() {
        val study = UUID.randomUUID()
        seed(study, "p")
        pool("santiago-night-export").use { pool ->
            val storage = mock<StorageResolver>()
            whenever(storage.getPlatformStorage()).thenReturn(pool)
            whenever(storage.getPlatformReadStorage()).thenReturn(pool)
            val studies = mock<StudyService>()
            whenever(studies.getStudySettings(study)).thenReturn(
                mapOf(StudySettingType.TimeUseDiary to TimeUseDiarySettings(timeZone = "America/Santiago")),
            )
            val service = TimeUseDiaryService(storage, mock(), studies)
            for ((start, hours) in listOf("2027-04-03T08:00-03:00" to 10L, "2027-09-04T08:00-04:00" to 8L)) {
                val morning = OffsetDateTime.parse(start)
                val responses = listOf(
                    TimeUseDiaryResponse(TimeUseDiaryQuestionCodes.PRIMARY_ACTIVITY, "activity", setOf("Home"), morning, morning.plusHours(1)),
                    TimeUseDiaryResponse(TimeUseDiaryQuestionCodes.ACTIVITY_DATE, "day", setOf(morning.toLocalDate().toString()), null, null),
                    TimeUseDiaryResponse(TimeUseDiaryQuestionCodes.DAY_START_TIME, "start", setOf("08:00"), null, null),
                    TimeUseDiaryResponse(TimeUseDiaryQuestionCodes.DAY_END_TIME, "end", setOf("22:00"), null, null),
                    TimeUseDiaryResponse(TimeUseDiaryQuestionCodes.WAKE_UP_TIME_AFTER_ACTIVITY_DAY, "wake", setOf("07:00"), null, null),
                )
                insertSubmission(pool, study, UUID.randomUUID(), morning.plusDays(1), responses)
                val row = service.getStudyTUDSubmissions(study, null, TimeUseDiaryDownloadDataType.NightTime,
                    morning, morning.plusDays(2)).single().single()
                assertEquals(start, hours, row[TimeUseDiaryColumnTitles.SLEEP_HOURS])
            }
        }
    }

    @Test
    fun repeatedBedtimesUseTheParticipantsChosenOccurrenceWithoutAddingDaytimeActivities() {
        val study = UUID.randomUUID()
        seed(study, "p")
        pool("diary-offset-answers").use { pool ->
            val storage = mock<StorageResolver>()
            whenever(storage.getPlatformReadStorage()).thenReturn(pool)
            whenever(storage.getPlatformStorage()).thenReturn(pool)
            val studies = mock<StudyService>()
            whenever(studies.getStudySettings(study)).thenReturn(
                mapOf(StudySettingType.TimeUseDiary to TimeUseDiarySettings(timeZone = "America/Santiago")),
            )
            val service = TimeUseDiaryService(storage, mock(), studies)
            val morning = OffsetDateTime.parse("2027-04-03T08:00-03:00")
            val wake = OffsetDateTime.parse("2027-04-04T07:00-04:00")
            for ((index, offset) in listOf("-03:00", "-04:00").withIndex()) {
                val bedtime = OffsetDateTime.parse("2027-04-03T23:30$offset")
                val responses = listOf(
                    TimeUseDiaryResponse(TimeUseDiaryQuestionCodes.ACTIVITY_DATE, "day", setOf("2027-04-03"), null, null),
                    TimeUseDiaryResponse(TimeUseDiaryQuestionCodes.DAY_START_TIME, "start", setOf("08:00"), morning, null),
                    TimeUseDiaryResponse(TimeUseDiaryQuestionCodes.DAY_END_TIME, "end", setOf("23:30"), null, bedtime),
                    TimeUseDiaryResponse(TimeUseDiaryQuestionCodes.WAKE_UP_TIME_AFTER_ACTIVITY_DAY, "wake", setOf("07:00"), wake, null),
                    TimeUseDiaryResponse(TimeUseDiaryQuestionCodes.PRIMARY_ACTIVITY, "activity", setOf("Home"), morning, bedtime),
                )
                val submitted = wake.plusHours(index.toLong())
                insertSubmission(pool, study, UUID.randomUUID(), submitted, responses)
                fun export(type: TimeUseDiaryDownloadDataType) = service.getStudyTUDSubmissions(
                    study, null, type, submitted.minusSeconds(1), submitted.plusSeconds(1),
                ).single()
                assertEquals(8L - index, export(TimeUseDiaryDownloadDataType.NightTime).single()[TimeUseDiaryColumnTitles.SLEEP_HOURS])
                val activity = export(TimeUseDiaryDownloadDataType.DayTime).single()
                assertEquals(930L + 60 * index, activity[TimeUseDiaryColumnTitles.ACTIVITY_DURATION])
            }
        }
    }

    @Test
    fun undatedLegacyDiariesKeepTheRecordedActivityDayRegardlessOfResponseOrder() {
        val study = UUID.randomUUID()
        seed(study, "p")
        pool("legacy-diary-day").use { pool ->
            val storage = mock<StorageResolver>()
            whenever(storage.getPlatformReadStorage()).thenReturn(pool)
            whenever(storage.getPlatformStorage()).thenReturn(pool)
            val studies = mock<StudyService>()
            whenever(studies.getStudySettings(study)).thenReturn(
                mapOf(StudySettingType.TimeUseDiary to TimeUseDiarySettings(timeZone = "America/Santiago")),
            )
            val service = TimeUseDiaryService(storage, mock(), studies)
            val morning = OffsetDateTime.parse("2027-04-03T08:00-03:00")
            val submitted = morning.plusMonths(2)
            val responses = listOf(
                TimeUseDiaryResponse(TimeUseDiaryQuestionCodes.DAY_START_TIME, "start", setOf("08:00"), null, null),
                TimeUseDiaryResponse(TimeUseDiaryQuestionCodes.DAY_END_TIME, "end", setOf("22:00"), null, null),
                TimeUseDiaryResponse(TimeUseDiaryQuestionCodes.TODAY_WAKEUP_TIME, "wake", setOf("07:00"), null, null),
                TimeUseDiaryResponse(TimeUseDiaryQuestionCodes.PRIMARY_ACTIVITY, "activity", setOf("Home"), morning, morning.plusHours(1)),
            )
            insertSubmission(pool, study, UUID.randomUUID(), submitted, responses)
            val row = service.getStudyTUDSubmissions(study, null, TimeUseDiaryDownloadDataType.NightTime,
                submitted.minusSeconds(1), submitted.plusSeconds(1)).single().single()
            assertEquals(10L, row[TimeUseDiaryColumnTitles.SLEEP_HOURS])
            assertEquals(morning.toLocalDate(), tudDiaryDay(responses, submitted))
        }
    }

    @Test
    fun anUndatedFormWithNoActivityUsesTheStudyDayOnTheExistingWriteConnection() {
        val study = UUID.randomUUID()
        seed(study, "p")
        val received = OffsetDateTime.parse("2027-04-04T03:30Z") // Second 23:30 on April 3 in Santiago.
        pool("legacy-empty-form").use { pool ->
            val storage = mock<StorageResolver>()
            whenever(storage.getPlatformStorage()).thenReturn(pool)
            val studies = mock<StudyService>()
            val ids = mock<HazelcastIdGenerationService>()
            whenever(ids.getNextId()).thenReturn(UUID.randomUUID())
            val service = TimeUseDiaryService(storage, ids, studies)
            pool.connection.use { connection ->
                connection.autoCommit = false
                connection.prepareStatement("UPDATE studies SET settings = settings || ?::jsonb WHERE study_id = ?").use {
                    it.setString(1, ObjectMappers.getJsonMapper().writeValueAsString(StudySettings(
                        mapOf(StudySettingType.TimeUseDiary to TimeUseDiarySettings(timeZone = "America/Santiago")))))
                    it.setObject(2, study)
                    assertEquals(1, it.executeUpdate())
                }
                Mockito.mockStatic(OffsetDateTime::class.java, Mockito.CALLS_REAL_METHODS).use { clock ->
                    clock.`when`<OffsetDateTime> { OffsetDateTime.now() }.thenReturn(received)
                    service.submitTimeUseDiary(connection, study, "p", emptyList())
                }
                val stats = argumentCaptor<ParticipantStats>()
                verify(studies).insertOrUpdateParticipantStats(stats.capture())
                assertEquals(setOf(LocalDate.parse("2027-04-03")), stats.firstValue.tudUniqueDates)
                connection.rollback()
            }
        }
    }

    private fun insertSubmission(
        pool: HikariDataSource,
        studyId: UUID,
        submissionId: UUID,
        submittedAt: OffsetDateTime,
        responses: List<TimeUseDiaryResponse>,
    ) {
        pool.connection.use { connection ->
            connection.prepareStatement("""
                INSERT INTO time_use_diary_submissions
                    (submission_id, study_id, participant_id, submission_date, submission)
                VALUES (?, ?, 'p', ?, ?::jsonb)
            """.trimIndent()).use { statement ->
                statement.setObject(1, submissionId)
                statement.setObject(2, studyId)
                statement.setObject(3, submittedAt)
                statement.setString(4, ObjectMappers.getJsonMapper().writeValueAsString(responses))
                assertEquals(1, statement.executeUpdate())
            }
        }
    }
}
