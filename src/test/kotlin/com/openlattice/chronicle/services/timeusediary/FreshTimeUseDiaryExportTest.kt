package com.openlattice.chronicle.services.timeusediary

import com.openlattice.chronicle.testing.executeFixture
import com.openlattice.chronicle.testing.updateFixture
import com.geekbeast.configuration.postgres.PostgresFlavor
import com.openlattice.chronicle.constants.CustomMediaType
import com.openlattice.chronicle.converters.TimeUseDiaryDownloadCsvHttpMessageConverter
import com.openlattice.chronicle.converters.TimeUseDiaryPostgresDownloadWrapper
import com.openlattice.chronicle.ids.HazelcastIdGenerationService
import com.openlattice.chronicle.storage.StorageResolver
import com.openlattice.chronicle.timeusediary.TimeUseDiaryDownloadDataType
import com.openlattice.chronicle.timeusediary.TimeUseDiaryResponse
import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNotNull
import org.junit.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.springframework.mock.http.MockHttpOutputMessage
import java.time.OffsetDateTime
import java.time.ZoneId
import java.util.UUID

/**
 * run-fresh.sh. Upstream 9bcbbcd2 imported precomputed summaries and aa66da7b read them; submitting a diary now
 * writes its summary (TimeUseDiarySummary) in the same transaction, so the Summarized download has a row for it.
 */
class FreshTimeUseDiaryExportTest {
    @Test fun submittedDiaryHasRawAndSummarizedDownloads() {
        val port = System.getenv("STORAGE_FRESH_PORT")
        assumeNotNull(port)
        val study = UUID.randomUUID()
        val participant = "diary-fixture"
        val config = HikariConfig().apply {
            jdbcUrl = "jdbc:postgresql://127.0.0.1:${port.toInt()}/chronicle_fresh"
            username = "fresh_owner"
            password = System.getenv("POSTGRES_PASSWORD")
        }
        HikariDataSource(config).use { pool ->
            pool.connection.use { db ->
                db.createStatement().use { sql ->
                    sql.executeFixture("""
                        INSERT INTO studies (study_id, title) VALUES (?, 'Fresh diary');
                        WITH candidate AS (
                            INSERT INTO candidates (candidate_id) VALUES (gen_random_uuid()) RETURNING candidate_id
                        )
                        INSERT INTO study_participants (study_id, participant_id, candidate_id, participation_status)
                        SELECT ?, ?, candidate_id, 'ENROLLED' FROM candidate;
                    """, study, study, participant)
                }
            }
        }
        config.connectionInitSql =
            "SET ROLE chronicle_app; SET app.is_admin = 'false'; SET app.authorized_studies = '$study'"
        HikariDataSource(config).use { pool ->
            val storage = mock<StorageResolver>()
            whenever(storage.getPlatformStorage()).thenReturn(pool)
            whenever(storage.getPlatformReadStorage()).thenReturn(pool)
            whenever(storage.getPlatformReadStorage(PostgresFlavor.VANILLA)).thenReturn(pool)
            val ids = mock<HazelcastIdGenerationService>()
            whenever(ids.getNextId()).thenAnswer { UUID.randomUUID() }
            val diary = DiaryExportFixture(pool, TimeUseDiaryService(storage, ids, mock()), study, participant)
            val submitted = diary.submit(diary.answers)
            checkSubmissionIdsByDate(diary, submitted)
            checkComputedDownloads(diary, submitted)
            checkStoredSummaryDownloads(diary, submitted)
            checkIncompleteNights(diary, submitted)
        }
    }

    private fun checkSubmissionIdsByDate(diary: DiaryExportFixture, submitted: UUID) {
        val service = diary.service
        val study = diary.study
        val participant = diary.participant
        assertEquals(
            mapOf(diary.activity.toLocalDate().plusDays(1) to setOf(submitted)),
            service.getStudyTUDSubmissionIdsByDate(study, diary.from, diary.until, diary.zone),
        )
        assertEquals(
            mapOf(diary.from to setOf(submitted)),
            service.getParticipantTUDSubmissionsByDate(study, participant, diary.from, diary.until),
        )
        assertTrue(service.getStudyTUDSubmissionIdsByDate(study, diary.previous, diary.from, diary.zone).isEmpty())
        assertTrue(service.getParticipantTUDSubmissionsByDate(study, participant, diary.previous, diary.from).isEmpty())
        assertTrue(service.getParticipantTUDSubmissionsByDate(study, "other", diary.from, diary.until).isEmpty())
    }

    private fun checkComputedDownloads(diary: DiaryExportFixture, submitted: UUID) {
        val summary = TimeUseDiaryDownloadDataType.Summarized
        // "Home" is no diary category, so every category is zero; the form asked no background questions and
        // named no bedtime instant, so those columns stay empty; the day's start and end answers are copied.
        val computed = summary.downloadColumnTitles.associateWith { "" } +
            summary.downloadColumnTitles
                .filter { Regex("primary_.*_(mins|blocks)").matches(it) }
                .associateWith { "0" } +
            mapOf("dayStartTime" to "08:00", "dayEndTime" to "22:00")
        for (people in diary.scopes) {
            assertTrue(diary.download(people, summary, diary.previous, diary.from).isEmpty())
            val cells = summary.downloadColumnTitles.zip(diary.download(people, summary).single().split(',')).toMap()
            assertEquals(
                listOf("$submitted", "${diary.study}", diary.participant, "2026-01-01T15:00:00Z"),
                cells.values.take(4),
            )
            assertEquals(
                computed.filterKeys { it !in cells.keys.take(4) },
                cells.filterKeys { it !in cells.keys.take(4) },
            )
            checkRawDownloads(diary, submitted, people)
        }
    }

    private fun checkRawDownloads(diary: DiaryExportFixture, submitted: UUID, people: Set<String>?) {
        for (type in listOf(TimeUseDiaryDownloadDataType.DayTime, TimeUseDiaryDownloadDataType.NightTime)) {
            assertTrue(diary.download(people, type, diary.previous, diary.from).isEmpty())
            val row = diary.download(people, type).single()
            assertTrue(row.startsWith("$submitted,${diary.study},${diary.participant},"))
            val expected = if (type == TimeUseDiaryDownloadDataType.DayTime) ",Home,14:00,15:00,60," else ",14,9,"
            assertTrue(type.name, expected in row)
        }
    }

    private fun checkStoredSummaryDownloads(diary: DiaryExportFixture, submitted: UUID) {
        val summary = TimeUseDiaryDownloadDataType.Summarized
        // Reverse the input order so a positional reader cannot pass as a variable-name lookup.
        assertEquals(52, summary.downloadColumnTitles.size)
        val values = summary.downloadColumnTitles.drop(4).mapIndexed { index, name -> name to "stored$index" }
        val payload = values.reversed().joinToString(",", "[", "]") { (name, value) ->
            """{"variable":"$name","value":"$value"}"""
        }
        diary.pool.connection.use { db ->
            db.createStatement().use { sql ->
                assertEquals(1, sql.updateFixture("""
                    UPDATE time_use_diary_summarized SET summary_data = ? WHERE submission_id = ?
                """, payload, submitted))
            }
        }
        val expected = listOf("$submitted", "${diary.study}", diary.participant, "2026-01-01T15:00:00Z") +
            values.map { it.second }
        for (people in diary.scopes) {
            assertTrue(diary.download(people, summary, diary.previous, diary.from).isEmpty())
            assertEquals(expected, diary.download(people, summary).single().split(','))
        }
        for (type in TimeUseDiaryDownloadDataType.entries) {
            assertTrue(diary.download(setOf("other"), type).isEmpty())
        }
    }

    /** A single incomplete night must not truncate the other submissions in the same CSV. */
    private fun checkIncompleteNights(diary: DiaryExportFixture, submitted: UUID) {
        val answers = diary.answers
        val withoutWake = answers.filterNot { it.code == "wakeUpTimeAfterActivityDay" }
        val bed = TimeUseDiaryResponse("bedTimeBeforeActivityDay", "bed", setOf("23:00"), null, null)
        val legacyWake = TimeUseDiaryResponse("todayWakeUpTime", "legacy", setOf("06:00"), null, null)
        val cases = listOf(
            answers.filterNot { it.code == "dayStartTime" } to ("" to "9"),
            answers.filterNot { it.code == "dayEndTime" } to ("" to ""),
            withoutWake to ("14" to ""),
            answers + bed to ("14" to ""),
            answers + bed.copy(response = setOf("not-a-time")) to ("14" to ""),
            answers.map { if (it.code == "dayStartTime") it.copy(response = setOf("08:00:30")) else it } to
                ("" to "9"),
            withoutWake + bed to ("14" to "9"),
            withoutWake + legacyWake to ("14" to "8"),
        ) + listOf(emptySet(), setOf("25:90"), setOf("24:00"), setOf("03:00", "06:00")).map {
            withoutWake + TimeUseDiaryResponse("wakeUpTimeAfterActivityDay", "wake", it, null, null) to ("14" to "")
        }
        val expectedHours = cases.associate { (rows, hours) -> diary.submit(rows).toString() to hours } +
            (submitted.toString() to ("14" to "9"))
        val night = TimeUseDiaryDownloadDataType.NightTime
        for (people in diary.scopes) {
            val lines = diary.download(people, night)
            assertEquals(expectedHours.size, lines.size)
            assertEquals(expectedHours, lines.associate { line ->
                val cells = night.downloadColumnTitles.zip(line.split(',')).toMap()
                line.substringBefore(',') to (cells.getValue("Daytime_Hours") to cells.getValue("Sleep_Hours"))
            })
            assertEquals(expectedHours.keys, diary.download(people, TimeUseDiaryDownloadDataType.DayTime)
                .map { it.substringBefore(',') }.toSet())
        }
    }

    private class DiaryExportFixture(
        val pool: HikariDataSource,
        val service: TimeUseDiaryService,
        val study: UUID,
        val participant: String,
    ) {
        val activity: OffsetDateTime = OffsetDateTime.parse("2026-01-01T14:00Z")
        val answers = listOf(
            TimeUseDiaryResponse("activityDate", "day", setOf("2026-01-01"), null, null),
            TimeUseDiaryResponse("dayStartTime", "start", setOf("08:00"), null, null),
            TimeUseDiaryResponse("dayEndTime", "end", setOf("22:00"), null, null),
            TimeUseDiaryResponse("wakeUpTimeAfterActivityDay", "wake", setOf("07:00"), null, null),
            TimeUseDiaryResponse("primaryActivity", "activity", setOf("Home"), activity, activity.plusHours(1)),
        )

        // Jan 1 activity submitted at the start of Jan 2 in Tokyo, still Jan 1 UTC.
        val zone: ZoneId = ZoneId.of("Asia/Tokyo")
        val from: OffsetDateTime = OffsetDateTime.parse("2026-01-01T15:00Z")
        val until: OffsetDateTime = from.plusDays(1)
        val previous: OffsetDateTime = from.minusDays(1)
        val scopes = listOf(null, setOf(participant))

        fun submit(rows: List<TimeUseDiaryResponse>): UUID = pool.connection.use { db ->
            db.autoCommit = false
            val id = service.submitTimeUseDiary(db, study, participant, rows)
            db.createStatement().use { sql ->
                assertEquals(1, sql.updateFixture("""
                    UPDATE time_use_diary_submissions SET submitted_at = ? WHERE submission_id = ?
                """, from, id))
                assertEquals(1, sql.updateFixture("""
                    UPDATE time_use_diary_summarized SET submission_date = ? WHERE submission_id = ?
                """, from, id))
            }
            db.commit()
            id
        }

        fun download(
            people: Set<String>?,
            type: TimeUseDiaryDownloadDataType,
            start: OffsetDateTime = from,
            end: OffsetDateTime = until,
        ): List<String> {
            val rows = service.getStudyTUDSubmissions(study, people, type, start, end)
                as TimeUseDiaryPostgresDownloadWrapper
            val output = MockHttpOutputMessage()
            TimeUseDiaryDownloadCsvHttpMessageConverter()
                .write(rows, rows.javaClass, CustomMediaType.TEXT_CSV, output)
            val lines = output.bodyAsBytes.decodeToString().trimEnd().lines()
            assertEquals(type.downloadColumnTitles.joinToString(","), lines.first())
            return lines.drop(1)
        }
    }
}
