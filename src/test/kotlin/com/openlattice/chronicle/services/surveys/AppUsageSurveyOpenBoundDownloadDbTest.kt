package com.openlattice.chronicle.services.surveys

import com.fasterxml.jackson.databind.node.NullNode
import com.geekbeast.postgres.PostgresArrays
import com.openlattice.chronicle.services.delete.ServerSweepTestFixture
import com.openlattice.chronicle.services.download.DataDownloadService
import com.openlattice.chronicle.storage.StorageResolver
import java.sql.Connection
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

/** Open bounds and undated legacy answers against the migrated Postgres schema. */
class AppUsageSurveyOpenBoundDownloadDbTest : ServerSweepTestFixture() {
    private val userNames = listOf("Child", "Smith, A", "a\"b", "", "NULL")
    private val zone = ZoneId.of("America/Santiago")
    private fun day(date: Int) = LocalDate.of(2026, 4, date)
    private fun start(date: Int): OffsetDateTime = day(date).atStartOfDay(zone).toOffsetDateTime()

    private fun insertAnsweredDays(connection: Connection, study: UUID, participant: String) {
        connection.prepareStatement("""
            INSERT INTO app_usage_survey (study_id, participant_id, submission_date, application_label,
                app_package_name, event_timestamp, timezone, users, survey_date)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
        """.trimIndent()).use { statement ->
            // 3 April, the 4 April fall-back day (25 hours) and 5 April.
            for (date in 3..5) {
                statement.setObject(1, study)
                statement.setString(2, participant)
                statement.setObject(3, start(date + 2))
                statement.setString(4, "maps")
                statement.setString(5, "a.maps")
                statement.setObject(6, start(date).plusHours(10))
                statement.setString(7, zone.id)
                statement.setArray(8, PostgresArrays.createTextArray(connection, userNames))
                statement.setObject(9, day(date))
                statement.addBatch()
            }
            // The usage instant falls inside the tested day range but cannot identify the survey day.
            statement.setString(5, "legacy.maps")
            statement.setObject(6, start(4).plusHours(10))
            statement.setObject(9, null)
            statement.addBatch()
            statement.executeBatch()
        }
    }

    @Test fun openBoundsReturnEveryAnsweredDayWithoutASqlError() {
        val study = UUID.randomUUID()
        val participant = "survey-open-bounds"
        seed(study, participant)
        pool("survey-open-bounds").use { pool ->
            pool.connection.use { insertAnsweredDays(it, study, participant) }
            val storage = mock<StorageResolver>().also {
                whenever(it.getPlatformStorage()).thenReturn(pool)
                whenever(it.getPlatformReadStorage()).thenReturn(pool)
            }
            // SynchronousExportLimits.validate turns blank modal dates into MIN / MAX.
            val service = DataDownloadService(storage)
            fun answers(
                from: OffsetDateTime = OffsetDateTime.MIN,
                to: OffsetDateTime = OffsetDateTime.MAX,
                participants: Set<String> = setOf(participant),
                typed: Boolean = false,
            ) = service.getParticipantsAppUsageSurveyData(study, participants, from, to, zone, typed).toList()

            val allDays = listOf("2026-04-03", "2026-04-04", "2026-04-05")
            for (scope in listOf(setOf(participant), emptySet())) {
                val rows = answers(participants = scope)
                assertEquals(allDays + listOf(null), rows.map { it["survey_date"] })
                val legacy = rows.single { it["app_package_name"] == "legacy.maps" }
                assertNull(legacy["answer_lag_seconds"])
                assertEquals("""{Child,"Smith, A","a\"b","","NULL"}""", legacy["users"])
                val typed = answers(participants = scope, typed = true).single { it["app_package_name"] == "legacy.maps" }
                assertEquals(userNames, (typed["users"] as Array<*>).toList())
                assertEquals(NullNode.instance, typed["survey_date"])
                assertEquals(NullNode.instance, typed["answer_lag_seconds"])
                assertEquals(allDays.drop(1), answers(from = start(4), participants = scope).map { it["survey_date"] })
                assertEquals(allDays.dropLast(1), answers(to = start(5), participants = scope).map { it["survey_date"] })
                assertEquals(listOf("2026-04-04"), answers(start(4), start(5), scope).map { it["survey_date"] })
            }
            assertTrue(answers(participants = setOf("other")).isEmpty())
        }
    }
}
