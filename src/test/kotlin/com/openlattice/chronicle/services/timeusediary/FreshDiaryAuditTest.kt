package com.openlattice.chronicle.services.timeusediary

import com.openlattice.chronicle.testing.executeFixture
import com.geekbeast.configuration.postgres.PostgresFlavor
import com.geekbeast.controllers.exceptions.ForbiddenException
import com.geekbeast.mappers.mappers.ObjectMappers
import com.openlattice.chronicle.audit.AuditService
import com.openlattice.chronicle.auditing.PostgresAuditingManager
import com.openlattice.chronicle.controllers.TestSecurityUtils
import com.openlattice.chronicle.controllers.TimeUseDiaryController
import com.openlattice.chronicle.filters.ParticipantFormAccessFilter
import com.openlattice.chronicle.ids.HazelcastIdGenerationService
import com.openlattice.chronicle.participantaccess.ParticipantFormKind
import com.openlattice.chronicle.services.enrollment.EnrollmentManager
import com.openlattice.chronicle.services.participantaccess.ParticipantFormAccessScope
import com.openlattice.chronicle.services.participantaccess.ParticipantFormSubmissionReceiptService
import com.openlattice.chronicle.services.studies.StudyService
import com.openlattice.chronicle.storage.ResolvedStorage
import com.openlattice.chronicle.storage.StorageResolver
import com.openlattice.chronicle.timeusediary.TimeUseDiaryResponse
import com.zaxxer.hikari.HikariDataSource
import java.sql.DriverManager
import java.sql.SQLException
import java.sql.Statement
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNotNull
import org.junit.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.springframework.mock.web.MockHttpServletRequest

class FreshDiaryAuditTest {
    @Test fun participantDiaryAndReceiptRequireTheirAudit() {
        val port = System.getenv("STORAGE_FRESH_PORT")
        assumeNotNull(port)
        val url = "jdbc:postgresql://127.0.0.1:${port.toInt()}/chronicle_fresh"
        val pass = System.getenv("POSTGRES_PASSWORD")
        val study = UUID.randomUUID()
        val code = UUID.randomUUID()
        TestSecurityUtils.initPrincipalsIfNeeded()
        DriverManager.getConnection(url, "fresh_owner", pass).use { owner ->
            owner.createStatement().use { sql ->
                sql.executeFixture("""
                    INSERT INTO studies (study_id, title) VALUES (?, 'Diary audit');
                    WITH c AS (INSERT INTO candidates(candidate_id) VALUES (gen_random_uuid()) RETURNING candidate_id)
                    INSERT INTO study_participants(study_id, participant_id, candidate_id, participation_status)
                    SELECT ?, 'fixture', candidate_id, 'ENROLLED' FROM c;
                    INSERT INTO participant_form_access_codes (access_code_id, token_hash, study_id, participant_id,
                        form_kind, issuer_type, issued_by, exchanged_at, expires_at)
                    VALUES (?, sha256(uuid_send(?::uuid)), ?, 'fixture', 'TIME_USE_DIARY',
                        'RESEARCHER', 'fixture', now(), now() + interval '1 day');
                """, study, study, code, code, study)
                HikariDataSource().use { pool ->
                    pool.jdbcUrl = url
                    pool.username = "fresh_owner"
                    pool.password = pass
                    pool.connectionInitSql =
                        "SET ROLE chronicle_app; SET app.is_admin = false; SET app.authorized_studies = '$study'"
                    checkDiarySubmissions(sql, DiarySubmitter(diaryController(pool, study), study, code))
                }
            }
        }
    }

    private fun checkCounts(sql: Statement, study: UUID, expected: Int) {
        sql.executeQuery("""
            SELECT (SELECT count(*) FROM time_use_diary_submissions WHERE study_id = '$study'),
                   (SELECT count(*) FROM participant_form_submission_receipts WHERE study_id = '$study'),
                   (SELECT count(*) FROM audit WHERE study_id = '$study' AND action = 'SUBMIT_TIME_USE_DIARY')
        """).use { rows ->
            assertTrue(rows.next())
            for (i in 1..3) assertEquals(expected, rows.getInt(i))
        }
    }

    private fun diaryController(pool: HikariDataSource, study: UUID): TimeUseDiaryController {
        val storage = mock<StorageResolver>()
        whenever(storage.getPlatformStorage()).thenReturn(pool)
        whenever(storage.getAuditStorage()).thenReturn(ResolvedStorage(PostgresFlavor.VANILLA, pool))
        val audit = PostgresAuditingManager(storage)
        val studies = mock<StudyService>()
        whenever(studies.getStudyId(study)).thenReturn(study)
        val enrollment = mock<EnrollmentManager>()
        whenever(enrollment.isKnownParticipant(study, "fixture")).thenReturn(true)
        val ids = mock<HazelcastIdGenerationService>()
        whenever(ids.getNextId()).thenAnswer { UUID.randomUUID() }
        return TimeUseDiaryController(mock(), audit, storage, ids,
            TimeUseDiaryService(storage, ids, studies), studies, AuditService(audit), enrollment,
            ParticipantFormSubmissionReceiptService(storage, ObjectMappers.newJsonMapper()))
    }

    private fun checkDiarySubmissions(sql: Statement, diary: DiarySubmitter) {
        val study = diary.study
        val day = diary.day
        assertThrows(ForbiddenException::class.java) { diary.submit(date = day.minusDays(1)) }
        checkCounts(sql, study, 0)
        // Edited answers for the same slot cannot be reduced to one CSV value.
        assertThrows(IllegalArgumentException::class.java) {
            diary.submit(diary.activity.copy(response = setOf("School"), endDateTime = diary.start.plusMinutes(30)))
        }
        checkCounts(sql, study, 0)
        sql.execute("""
            ALTER TABLE audit ADD CONSTRAINT reject_diary_audit
                CHECK (study_id <> '$study' OR action <> 'SUBMIT_TIME_USE_DIARY')
        """)
        val failure = assertThrows(SQLException::class.java) { diary.submit() }
        assertTrue(failure.message.orEmpty().contains("reject_diary_audit"))
        checkCounts(sql, study, 0)
        sql.execute("ALTER TABLE audit DROP CONSTRAINT reject_diary_audit")
        val id = diary.submit()
        checkCounts(sql, study, 1)
        assertEquals(id, diary.submit())
        checkCounts(sql, study, 1)
        // An undated code cannot file the same diary under a second receipt day.
        diary.request.setAttribute(ParticipantFormAccessFilter.SUBMISSION_DATE_ATTRIBUTE, day.plusDays(1))
        diary.request.setAttribute(ParticipantFormAccessFilter.IDEMPOTENCY_ATTRIBUTE, UUID.randomUUID())
        assertThrows(ForbiddenException::class.java) { diary.submit() }
        assertThrows(ForbiddenException::class.java) { diary.submit(date = day.plusDays(1)) }
        checkCounts(sql, study, 1)
    }

    private class DiarySubmitter(
        private val controller: TimeUseDiaryController,
        val study: UUID,
        code: UUID,
    ) {
        val day: LocalDate = LocalDate.of(2026, 1, 2)
        val request = MockHttpServletRequest().apply {
            setAttribute(ParticipantFormAccessFilter.REQUEST_SCOPE_ATTRIBUTE, ParticipantFormAccessScope(
                code, study, "fixture", ParticipantFormKind.TIME_USE_DIARY, null, null,
                OffsetDateTime.now().plusDays(1)))
            setAttribute(ParticipantFormAccessFilter.IDEMPOTENCY_ATTRIBUTE, UUID.randomUUID())
            setAttribute(ParticipantFormAccessFilter.SUBMISSION_DATE_ATTRIBUTE, day)
        }
        val start: OffsetDateTime = OffsetDateTime.parse("2026-01-02T09:00:00-06:00")
        val activity =
            TimeUseDiaryResponse("primaryActivity", "activity", setOf("Home"), start, start.plusHours(1))
        private val next = activity.copy(startDateTime = activity.endDateTime, endDateTime = start.plusHours(2))

        fun submit(
            second: TimeUseDiaryResponse = next,
            date: LocalDate = day,
        ): UUID = TestSecurityUtils.withServletRequest(request) {
            controller.submitTimeUseDiary(study, "fixture", listOf(
                TimeUseDiaryResponse("activityDate", "date", setOf(date.toString()), null, null), activity, second))
        }
    }
}
