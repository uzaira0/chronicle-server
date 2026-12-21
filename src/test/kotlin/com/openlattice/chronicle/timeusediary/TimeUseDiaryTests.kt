package com.openlattice.chronicle.timeusediary

import org.junit.Assert.assertThrows

import com.geekbeast.retrofit.RhizomeRetrofitCallException
import com.openlattice.chronicle.ChronicleServerTests
import com.openlattice.chronicle.data.ParticipationStatus
import com.openlattice.chronicle.storage.rls.RLSDataSources
import com.openlattice.chronicle.util.tests.TestDataFactory
import org.junit.Assert
import org.junit.Test
import okhttp3.MediaType.Companion.toMediaType
import java.time.OffsetDateTime
import java.util.UUID

class TimeUseDiaryTests : ChronicleServerTests() {

    private fun createStudyWithParticipant(): Pair<UUID, String> {
        val study = TestDataFactory.study()
        val studyId = clientUser1.studyApi.createStudy(study)
        val participant = TestDataFactory.participant(ParticipationStatus.ENROLLED)
        clientUser1.studyApi.registerParticipant(studyId, participant)
        return studyId to participant.participantId
    }

    @Test
    fun testSubmitTimeUseDiary() {
        val (studyId, participantId) = createStudyWithParticipant()
        val responses = TestDataFactory.timeUseDiaryResponses()
        val submissionId = clientUser1.testTimeUseDiaryApi.submitTimeUseDiary(studyId, participantId, responses)
        Assert.assertNotNull("Submission should return a non-null UUID", submissionId)
    }

    @Test
    fun testGetParticipantSubmissionIds() {
        val (studyId, participantId) = createStudyWithParticipant()
        val responses = TestDataFactory.timeUseDiaryResponses()
        clientUser1.testTimeUseDiaryApi.submitTimeUseDiary(studyId, participantId, responses)

        val start = OffsetDateTime.now().minusDays(1)
        val end = OffsetDateTime.now().plusDays(1)
        val submissions = clientUser1.timeUseDiaryApi.getParticipantTUDSubmissionIdsByDate(
            studyId, participantId, start, end
        )
        Assert.assertTrue("Should have at least one submission", submissions.isNotEmpty())
    }

    @Test
    fun testGetStudySubmissionIds() {
        val study = TestDataFactory.study()
        val studyId = clientUser1.studyApi.createStudy(study)

        val p1 = TestDataFactory.participant(ParticipationStatus.ENROLLED)
        val p2 = TestDataFactory.participant(ParticipationStatus.ENROLLED)
        clientUser1.studyApi.registerParticipant(studyId, p1)
        clientUser1.studyApi.registerParticipant(studyId, p2)

        clientUser1.testTimeUseDiaryApi.submitTimeUseDiary(studyId, p1.participantId, TestDataFactory.timeUseDiaryResponses())
        clientUser1.testTimeUseDiaryApi.submitTimeUseDiary(studyId, p2.participantId, TestDataFactory.timeUseDiaryResponses())

        val start = OffsetDateTime.now().minusDays(1)
        val end = OffsetDateTime.now().plusDays(1)
        val submissions = clientUser1.timeUseDiaryApi.getStudyTUDSubmissionIdsByDate(studyId, start, end)
        Assert.assertTrue("Should have submissions from both participants", submissions.isNotEmpty())

        val allIds = submissions.values.flatMap { it }
        Assert.assertTrue("Should have at least 2 submission IDs", allIds.size >= 2)
    }

    @Test
    fun testSubmitMultipleDiaries() {
        val (studyId, participantId) = createStudyWithParticipant()

        val ids = (0 until 3).map {
            clientUser1.testTimeUseDiaryApi.submitTimeUseDiary(
                studyId, participantId, TestDataFactory.timeUseDiaryResponses()
            )
        }

        Assert.assertEquals("Should have 3 submission IDs", 3, ids.size)
        Assert.assertEquals("All IDs should be unique", ids.size, ids.toSet().size)
    }

    @Test
    fun testGetSubmissionsEmptyDateRange() {
        val (studyId, participantId) = createStudyWithParticipant()

        val start = OffsetDateTime.now().minusDays(100)
        val end = OffsetDateTime.now().minusDays(90)
        val submissions = clientUser1.timeUseDiaryApi.getParticipantTUDSubmissionIdsByDate(
            studyId, participantId, start, end
        )
        Assert.assertTrue("Should return empty for past date range", submissions.isEmpty())
    }

    /** A group lists only what its download returns: the range end is exclusive for both. */
    @Test
    fun testSubmissionAtRangeEndIsNotListed() {
        val (studyId, participantId) = createStudyWithParticipant()
        val submissionId = clientUser1.testTimeUseDiaryApi.submitTimeUseDiary(
            studyId, participantId, TestDataFactory.timeUseDiaryResponses()
        )
        val end = OffsetDateTime.parse("2026-10-02T00:00:00Z")
        RLSDataSources.bootstrapStorage(hds).connection.use { connection ->
            connection.prepareStatement("UPDATE time_use_diary_submissions SET submission_date = ? WHERE submission_id = ?").use {
                it.setObject(1, end)
                it.setObject(2, submissionId)
                Assert.assertEquals(1, it.executeUpdate())
            }
        }

        val listed = clientUser1.timeUseDiaryApi.getStudyTUDSubmissionIdsByDate(studyId, end.minusDays(1), end)
        val nextDay = clientUser1.timeUseDiaryApi.getStudyTUDSubmissionIdsByDate(studyId, end, end.plusDays(1))

        Assert.assertTrue(listed.values.none { submissionId in it })
        Assert.assertTrue(nextDay.values.any { submissionId in it })
    }

    /**
     * The web form's own request body (chronicle-web buildSubmission, fixture time-use-diary/web-form-submission.json)
     * submitted over HTTP, then the researcher's Summarized CSV download over HTTP. Values are worked out in
     * WebFormDiarySummaryTest. The CSV is also written to build/tud-summarized-download.csv.
     */
    @Test
    fun testWebFormSubmissionHasASummarizedDownloadRow() {
        val (studyId, participantId) = createStudyWithParticipant()
        val body = checkNotNull(javaClass.getResource("/time-use-diary/web-form-submission.json")).readText()
        val submissionId = clientUser1.testTimeUseDiaryApi.submitTimeUseDiaryBody(
            studyId, participantId, okhttp3.RequestBody.create("application/json".toMediaType(), body)
        )
        val csv = clientUser1.testTimeUseDiaryApi.downloadStudyTUDSubmissions(
            studyId, TimeUseDiaryDownloadDataType.Summarized, OffsetDateTime.now().minusDays(1), OffsetDateTime.now().plusDays(1)
        )
        java.io.File("build/tud-summarized-download.csv").writeText(csv)
        val lines = csv.trim().lines()
        Assert.assertEquals(TimeUseDiaryDownloadDataType.Summarized.downloadColumnTitles.joinToString(","), lines.first())
        Assert.assertEquals(2, lines.size)
        val row = TimeUseDiaryDownloadDataType.Summarized.downloadColumnTitles.zip(lines[1].split(',')).toMap()
        Assert.assertEquals(submissionId.toString(), row.values.first())
        val expected = mapOf(
            "primary_eating_mins" to "30", "primary_eating_blocks" to "1",
            "primary_play_inside_mins" to "705", "primary_play_inside_blocks" to "1",
            "primary_media_mins" to "45", "primary_media_blocks" to "1",
            "primary_media_coviewers_mins" to "45", "primary_media_coviewers_blocks" to "1",
            "bgTvDay_mins" to "30", "bgTvDay_blocks" to "1", "bgAudioDay_mins" to "0", "bgAudioDay_blocks" to "0",
            "bgMediaDay_mins" to "30", "bgMediaDay_blocks" to "1", "adultMedia_mins" to "30", "adultMedia_blocks" to "1",
            "screen_1hfromsleeping_blocks" to "1", "primaryMediaName" to "Bluey", "dayOfWeek" to "Monday",
            "dayStartTime" to "07:00", "dayEndTime" to "20:00",
            "screen_during_Eating_proportion" to "1.0", "screen_during_Playing_proportion" to "0.0",
            "screen_during_sleeping_proportion" to "",
        )
        expected.forEach { (column, value) -> Assert.assertEquals(column, value, row.getValue(column)) }
    }

    @Test
    fun testSubmitInvalidStudy() {
        assertThrows(RhizomeRetrofitCallException::class.java) {
            clientUser1.testTimeUseDiaryApi.submitTimeUseDiary(
                UUID.randomUUID(), "nonexistent", TestDataFactory.timeUseDiaryResponses()
            )
        }
    }
}
