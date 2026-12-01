package com.openlattice.chronicle.controllers

import com.geekbeast.mappers.mappers.ObjectMappers
import com.openlattice.chronicle.participantaccess.ParticipantFormKind
import com.openlattice.chronicle.participantaccess.ParticipantFormSessionResponse
import com.openlattice.chronicle.study.StudyParticipantPolicy
import com.openlattice.chronicle.study.StudySettingType
import com.openlattice.chronicle.timeusediary.TimeUseDiarySettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

class ParticipantFormPolicyLinksTest {
    private val session = ParticipantFormSessionResponse(
        csrfToken = "csrf",
        studyId = UUID.randomUUID(),
        participantId = "p1",
        formKind = ParticipantFormKind.APP_USAGE,
        expiresAt = OffsetDateTime.parse("2026-01-01T00:00:00Z"),
    )

    @Test
    fun `session carries the study privacy and withdrawal links`() {
        val policy = StudyParticipantPolicy(
            responsibleInstitution = "Inst",
            serverOperator = "Inst",
            researchContact = "r@example.org",
            purpose = "p",
            expectedDuration = "d",
            procedures = "p",
            foreseeableRisks = "r",
            expectedBenefits = "b",
            dataUseAndSharing = "u",
            retentionAndDeletion = "r",
            privacyPolicyUrl = "https://example.org/privacy",
            withdrawalUrl = "https://example.org/withdrawal",
            version = "v1",
            effectiveAt = OffsetDateTime.parse("2026-01-01T00:00:00Z"),
        )

        val linked = session.withStudyContext(mapOf(StudySettingType.ParticipantPolicy to policy))

        assertEquals("https://example.org/privacy", linked.privacyPolicyUrl)
        assertEquals("https://example.org/withdrawal", linked.withdrawalUrl)
    }

    @Test
    fun `session exposes the study day without a participant policy`() {
        val study = mapOf(StudySettingType.TimeUseDiary to TimeUseDiarySettings(timeZone = "America/Santiago"))
        val dated = session.copy(logicalDate = LocalDate.parse("2027-04-02"))
        for ((utc, expectedDay) in listOf(
            "2027-04-04T02:30Z" to "2027-04-03",
            "2027-04-04T03:30Z" to "2027-04-03",
            "2027-09-05T03:59Z" to "2027-09-04",
            "2027-09-05T04:00Z" to "2027-09-05",
        )) {
            val now = OffsetDateTime.parse(utc)
            val context = dated.withStudyContext(study, now)
            assertEquals(LocalDate.parse(expectedDay), context.studyToday)
            assertEquals("America/Santiago", context.studyTimeZone)
            assertEquals(now, context.serverTime)
            assertEquals(dated.logicalDate, context.logicalDate)
        }
    }

    @Test
    fun `unconfigured zone has no study day, so forms use the participant day, while an explicit UTC remains a study zone`() {
        val now = OffsetDateTime.parse("2027-07-07T00:30:00Z")
        val unconfigured = session.withStudyContext(emptyMap(), now)
        val utc = session.withStudyContext(mapOf(StudySettingType.TimeUseDiary to TimeUseDiarySettings(timeZone = "UTC")), now)
        val mapper = ObjectMappers.newJsonMapper()
        val json = mapper.readTree(mapper.writeValueAsString(unconfigured))

        assertNull(unconfigured.studyToday)
        assertEquals(now, unconfigured.serverTime)
        assertEquals("UTC", utc.studyTimeZone)
        assertEquals(now.toLocalDate(), utc.studyToday)
        assertNotNull(json.get("studyTimeZone"))
        assertTrue(json.get("studyTimeZone").isNull)
    }

    @Test
    fun `session without a participant policy has no links`() {
        val linked = session.withStudyContext(emptyMap())

        assertNull(linked.privacyPolicyUrl)
        assertNull(linked.withdrawalUrl)
    }
}
