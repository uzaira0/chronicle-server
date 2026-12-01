package com.openlattice.chronicle.services.timeusediary

import com.geekbeast.configuration.postgres.PostgresFlavor
import com.geekbeast.jdbc.DataSourceManager
import com.hazelcast.core.HazelcastInstance
import com.openlattice.chronicle.configuration.ChronicleStorageConfiguration
import com.openlattice.chronicle.configuration.ErrorSanitizationConfig
import com.openlattice.chronicle.configuration.JacksonSecurityConfig
import com.openlattice.chronicle.controllers.ChronicleServerExceptionHandler
import com.openlattice.chronicle.controllers.TestSecurityUtils
import com.openlattice.chronicle.controllers.TimeUseDiaryController
import com.openlattice.chronicle.filters.ParticipantFormAccessFilter
import com.openlattice.chronicle.generated.ChronicleHeaders
import com.openlattice.chronicle.hazelcast.HazelcastMap
import com.openlattice.chronicle.ids.HazelcastIdGenerationService
import com.openlattice.chronicle.mapstores.stats.HazelcastParticipantStatsCache
import com.openlattice.chronicle.mapstores.stats.ParticipantKey
import com.openlattice.chronicle.participantaccess.ParticipantFormKind
import com.openlattice.chronicle.participants.ParticipantStats
import com.openlattice.chronicle.pods.servlet.controllerValidator
import com.openlattice.chronicle.services.delete.ServerSweepTestFixture
import com.openlattice.chronicle.services.enrollment.EnrollmentService
import com.openlattice.chronicle.services.participantaccess.ParticipantAccessCodeIssuerType
import com.openlattice.chronicle.services.participantaccess.ParticipantFormSubmissionReceiptService
import com.openlattice.chronicle.services.studies.StudyService
import com.openlattice.chronicle.storage.StorageResolver
import com.openlattice.chronicle.storage.rls.RLSConnectionContext
import com.openlattice.chronicle.storage.rls.RLSRequestContext
import com.openlattice.chronicle.study.Study
import com.openlattice.chronicle.timeusediary.TimeUseDiaryApi
import com.openlattice.chronicle.timeusediary.TimeUseDiaryColumnTitles
import com.openlattice.chronicle.timeusediary.TimeUseDiaryDownloadDataType
import com.openlattice.chronicle.util.tests.participantFormAccessServiceForTest
import com.zaxxer.hikari.HikariDataSource
import jakarta.servlet.http.Cookie
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.springframework.http.MediaType
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.test.web.servlet.setup.StandaloneMockMvcBuilder

class DatedTimeUseDiarySubmissionTest : ServerSweepTestFixture() {
    @Test
    fun researcherLinksStoreOvernightAnswersOnTheBoundDateAndExportElapsedSleep() {
        val study = UUID.randomUUID()
        val participant = "diary-dates"
        seed(study, participant)
        val researcher = RLSConnectionContext("diary-test-researcher", setOf(study), isAdmin = true)
        val beforeSubmissions = OffsetDateTime.now().minusMinutes(1)
        pool("dated-diary").use { pool ->
            val storage = fixtureStorage(pool)
            val ids = mock<HazelcastIdGenerationService>()
            whenever(ids.getNextId()).thenAnswer { UUID.randomUUID() }
            val enrollment = EnrollmentService(storage, ids, mock())
            val studies = fixtureStudyService(storage, ids, enrollment)
            val forms = participantFormAccessServiceForTest(storage)
            val mapper = JacksonSecurityConfig().secureObjectMapper()
            val receipts = ParticipantFormSubmissionReceiptService(storage, mapper)
            val diary = TimeUseDiaryService(storage, ids, studies)
            val controller = TimeUseDiaryController(mock(), mock(), storage, ids,
                diary, studies, mock(), enrollment, receipts)
            TestSecurityUtils.initPrincipalsIfNeeded()
            val mvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(ChronicleServerExceptionHandler(mock(), ErrorSanitizationConfig()))
                .setMessageConverters(MappingJackson2HttpMessageConverter(mapper))
                .setValidator(controllerValidator().apply { afterPropertiesSet() })
                .addFilters<StandaloneMockMvcBuilder>(ParticipantFormAccessFilter(forms))
                .build()
            val expected = examples.associate { example ->
                val day = LocalDate.parse(example.day)
                val code = RLSRequestContext.withContext(researcher) {
                    forms.createAccessCode(study, participant, ParticipantFormKind.TIME_USE_DIARY, null, day,
                        null, ParticipantAccessCodeIssuerType.RESEARCHER, "diary-test")
                }
                val session = checkNotNull(forms.exchangeAccessCode(code.accessCode))
                val key = UUID.randomUUID()
                val payload = listOf(
                    mapOf("code" to "activityDate", "question" to "Date", "response" to listOf(example.day)),
                    clock("dayStartTime", "07:00", "${example.day}T07:00${example.startOffset}"),
                    clock("dayEndTime", example.endTime, "${example.day}T${example.endTime}${example.endOffset}", "endDateTime"),
                    clock(example.sleepCode, example.sleepInstant.substring(11, 16), example.sleepInstant),
                    clock("primaryActivity", "Playing indoors", "${example.day}T07:00${example.startOffset}") +
                        ("endDateTime" to "${example.day}T${example.endTime}${example.endOffset}"),
                )
                fun submit(): UUID {
                    val response = mvc.perform(post("${TimeUseDiaryApi.BASE}/$study/participant/$participant")
                        .contextPath(TimeUseDiaryApi.SERVICE)
                        .cookie(Cookie(ParticipantFormAccessFilter.SESSION_COOKIE, session.rawSessionToken))
                        .header(ParticipantFormAccessFilter.CSRF_HEADER, session.response.csrfToken)
                        .header(ParticipantFormAccessFilter.IDEMPOTENCY_HEADER, key)
                        .header(ChronicleHeaders.PARTICIPANT_FORM_DATE_HEADER, day)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsBytes(payload)))
                        .andExpect(status().isOk).andReturn().response
                    return mapper.readValue(response.contentAsByteArray, UUID::class.java)
                }
                val stored = submit()
                assertEquals(stored, submit())
                stored to example.sleepHours
            }
            val (exported, dates) = RLSRequestContext.withContext(researcher) {
                diary.getStudyTUDSubmissions(study, null, TimeUseDiaryDownloadDataType.NightTime,
                    beforeSubmissions, OffsetDateTime.now().plusMinutes(1)).flatten() to
                    studies.getParticipantStats(study, participant)?.tudUniqueDates
            }
            assertEquals(expected.size, exported.size)
            assertEquals(expected, exported.associate {
                (it.getValue(TimeUseDiaryColumnTitles.SUBMISSION_ID) as UUID) to it.getValue(TimeUseDiaryColumnTitles.SLEEP_HOURS)
            })
            assertEquals(examples.map { LocalDate.parse(it.day) }.toSet(), dates)
        }
    }

    private fun fixtureStorage(pool: HikariDataSource): StorageResolver {
        val dataSources = mock<DataSourceManager>()
        whenever(dataSources.getDataSource("default")).thenReturn(pool)
        whenever(dataSources.getFlavor("default")).thenReturn(PostgresFlavor.VANILLA)
        whenever(dataSources.dataSources).thenReturn(mapOf("default" to pool))
        return StorageResolver(dataSources, ChronicleStorageConfiguration(
            defaultEventStorage = "default", platformStorage = "default", platformReadStorage = "default",
        ))
    }

    private fun fixtureStudyService(
        storage: StorageResolver,
        ids: HazelcastIdGenerationService,
        enrollment: EnrollmentService,
    ): StudyService {
        val member = mock<HazelcastInstance>()
        whenever(member.getMap<ParticipantKey, ParticipantStats>(HazelcastMap.PARTICIPANT_STATS.name)).thenReturn(mock())
        whenever(member.getMap<UUID, Study>(HazelcastMap.STUDIES.name)).thenReturn(mock())
        return StudyService(storage, mock(), mock(), enrollment, mock(), ids, mock(), mock(), member,
            HazelcastParticipantStatsCache(storage, member), mock())
    }

    private fun clock(code: String, time: String, instant: String, timestamp: String = "startDateTime") =
        mapOf("code" to code, "question" to code, "response" to listOf(time), timestamp to instant)

    private data class Example(
        val day: String,
        val startOffset: String,
        val endTime: String,
        val endOffset: String,
        val sleepCode: String,
        val sleepInstant: String,
        val sleepHours: Long,
    )

    companion object {
        private val examples = listOf(
            Example("2027-04-03", "-03:00", "23:30", "-03:00", "wakeUpTimeAfterActivityDay", "2027-04-04T07:00-04:00", 8),
            Example("2027-04-04", "-04:00", "19:00", "-04:00", "bedTimeBeforeActivityDay", "2027-04-03T23:30-04:00", 7),
            Example("2027-09-06", "-03:00", "19:00", "-03:00", "bedTimeBeforeActivityDay", "2027-09-06T00:30-03:00", 6),
        )
    }
}
