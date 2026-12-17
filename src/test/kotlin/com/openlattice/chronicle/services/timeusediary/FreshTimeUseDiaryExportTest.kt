package com.openlattice.chronicle.services.timeusediary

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
 * run-fresh.sh. Upstream 9bcbbcd2 imported precomputed summaries and aa66da7b read them.
 * Neither defines a formula for deriving the study metrics from submitted answers.
 */
class FreshTimeUseDiaryExportTest {
    @Test fun submittedDiaryHasRawDownloadsAndOnlyTheSummaryHeader() {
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
                    sql.execute("""
                        INSERT INTO studies (study_id, title) VALUES ('$study', 'Fresh diary');
                        WITH candidate AS (INSERT INTO candidates (candidate_id) VALUES (gen_random_uuid()) RETURNING candidate_id)
                        INSERT INTO study_participants (study_id, participant_id, candidate_id, participation_status)
                        SELECT '$study', '$participant', candidate_id, 'ENROLLED' FROM candidate;
                    """)
                }
            }
        }
        config.connectionInitSql = "SET ROLE chronicle_app; SET app.is_admin = 'false'; SET app.authorized_studies = '$study'"
        HikariDataSource(config).use { pool ->
            val storage = mock<StorageResolver>()
            whenever(storage.getPlatformStorage()).thenReturn(pool)
            whenever(storage.getPlatformReadStorage()).thenReturn(pool)
            whenever(storage.getPlatformReadStorage(PostgresFlavor.VANILLA)).thenReturn(pool)
            val ids = mock<HazelcastIdGenerationService>()
            whenever(ids.getNextId()).thenAnswer { UUID.randomUUID() }
            val service = TimeUseDiaryService(storage, ids, mock())
            val activity = OffsetDateTime.parse("2026-01-01T14:00Z")
            val answers = listOf(
                TimeUseDiaryResponse("activityDate", "day", setOf("2026-01-01"), null, null),
                TimeUseDiaryResponse("dayStartTime", "start", setOf("08:00"), null, null),
                TimeUseDiaryResponse("dayEndTime", "end", setOf("22:00"), null, null),
                TimeUseDiaryResponse("wakeUpTimeAfterActivityDay", "wake", setOf("07:00"), null, null),
                TimeUseDiaryResponse("primaryActivity", "activity", setOf("Home"), activity, activity.plusHours(1)),
            )
            // Jan 1 activity submitted at the start of Jan 2 in Tokyo, still Jan 1 UTC.
            val zone = ZoneId.of("Asia/Tokyo")
            val from = OffsetDateTime.parse("2026-01-01T15:00Z")
            val until = from.plusDays(1)
            val previous = from.minusDays(1)
            fun submit(rows: List<TimeUseDiaryResponse>) = pool.connection.use { db ->
                db.autoCommit = false
                val id = service.submitTimeUseDiary(db, study, participant, rows)
                db.createStatement().use { sql ->
                    assertEquals(1, sql.executeUpdate("""
                        UPDATE time_use_diary_submissions SET submitted_at = '$from' WHERE submission_id = '$id'
                    """))
                }
                db.commit()
                id
            }
            val submitted = submit(answers)
            assertEquals(
                mapOf(activity.toLocalDate().plusDays(1) to setOf(submitted)),
                service.getStudyTUDSubmissionIdsByDate(study, from, until, zone),
            )
            assertEquals(
                mapOf(from to setOf(submitted)),
                service.getParticipantTUDSubmissionsByDate(study, participant, from, until),
            )
            assertTrue(service.getStudyTUDSubmissionIdsByDate(study, previous, from, zone).isEmpty())
            assertTrue(service.getParticipantTUDSubmissionsByDate(study, participant, previous, from).isEmpty())
            assertTrue(service.getParticipantTUDSubmissionsByDate(study, "other", from, until).isEmpty())

            fun download(
                people: Set<String>?,
                type: TimeUseDiaryDownloadDataType,
                start: OffsetDateTime = from,
                end: OffsetDateTime = until,
            ): List<String> {
                val rows = service.getStudyTUDSubmissions(study, people, type, start, end) as TimeUseDiaryPostgresDownloadWrapper
                val output = MockHttpOutputMessage()
                TimeUseDiaryDownloadCsvHttpMessageConverter().write(rows, rows.javaClass, CustomMediaType.TEXT_CSV, output)
                val lines = output.bodyAsBytes.decodeToString().trimEnd().lines()
                assertEquals(type.downloadColumnTitles.joinToString(","), lines.first())
                return lines.drop(1)
            }

            val scopes = listOf(null, setOf(participant))
            val summary = TimeUseDiaryDownloadDataType.Summarized
            for (people in scopes) {
                assertTrue(download(people, summary).isEmpty())
                for (type in listOf(TimeUseDiaryDownloadDataType.DayTime, TimeUseDiaryDownloadDataType.NightTime)) {
                    assertTrue(download(people, type, previous, from).isEmpty())
                    val row = download(people, type).single()
                    assertTrue(row.startsWith("$submitted,$study,$participant,"))
                    val expected = if (type == TimeUseDiaryDownloadDataType.DayTime) ",Home,14:00,15:00,60," else ",14,9,"
                    assertTrue(type.name, expected in row)
                }
            }

            // Reverse the input order so a positional reader cannot pass as a variable-name lookup.
            assertEquals(52, summary.downloadColumnTitles.size)
            val values = summary.downloadColumnTitles.drop(4).mapIndexed { index, name -> name to "stored$index" }
            val payload = values.reversed().joinToString(",", "[", "]") { (name, value) ->
                """{"variable":"$name","value":"$value"}"""
            }
            pool.connection.use { db ->
                db.createStatement().use { sql ->
                    assertEquals(1, sql.executeUpdate("""
                        INSERT INTO time_use_diary_summarized (study_id, participant_id, submission_id, submission_date, summary_data)
                        VALUES ('$study', '$participant', '$submitted', '$from', '$payload')
                    """))
                }
            }
            val expected = listOf("$submitted", "$study", participant, "2026-01-01T15:00:00Z") + values.map { it.second }
            for (people in scopes) {
                assertTrue(download(people, summary, previous, from).isEmpty())
                assertEquals(expected, download(people, summary).single().split(','))
            }
            for (type in TimeUseDiaryDownloadDataType.entries) {
                assertTrue(download(setOf("other"), type).isEmpty())
            }

            // A single incomplete night must not truncate the other submissions in the same CSV.
            val withoutWake = answers.filterNot { it.code == "wakeUpTimeAfterActivityDay" }
            val bed = TimeUseDiaryResponse("bedTimeBeforeActivityDay", "bed", setOf("23:00"), null, null)
            val cases = listOf(
                answers.filterNot { it.code == "dayStartTime" } to ("" to "9"),
                answers.filterNot { it.code == "dayEndTime" } to ("" to ""),
                withoutWake to ("14" to ""),
                answers + bed to ("14" to ""),
                answers + bed.copy(response = setOf("not-a-time")) to ("14" to ""),
                answers.map { if (it.code == "dayStartTime") it.copy(response = setOf("08:00:30")) else it } to ("" to "9"),
                withoutWake + bed to ("14" to "9"),
                withoutWake + TimeUseDiaryResponse("todayWakeUpTime", "legacy", setOf("06:00"), null, null) to ("14" to "8"),
            ) + listOf(emptySet(), setOf("25:90"), setOf("24:00"), setOf("03:00", "06:00")).map {
                withoutWake + TimeUseDiaryResponse("wakeUpTimeAfterActivityDay", "wake", it, null, null) to ("14" to "")
            }
            val expectedHours = cases.associate { (rows, hours) -> submit(rows).toString() to hours } +
                (submitted.toString() to ("14" to "9"))
            val night = TimeUseDiaryDownloadDataType.NightTime
            for (people in scopes) {
                val lines = download(people, night)
                assertEquals(expectedHours.size, lines.size)
                assertEquals(expectedHours, lines.associate { line ->
                    val cells = night.downloadColumnTitles.zip(line.split(',')).toMap()
                    line.substringBefore(',') to (cells.getValue("Daytime_Hours") to cells.getValue("Sleep_Hours"))
                })
                assertEquals(expectedHours.keys, download(people, TimeUseDiaryDownloadDataType.DayTime)
                    .map { it.substringBefore(',') }.toSet())
            }
        }
    }
}
