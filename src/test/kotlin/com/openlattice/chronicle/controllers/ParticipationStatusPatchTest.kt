package com.openlattice.chronicle.controllers

import com.openlattice.chronicle.configuration.ErrorSanitizationConfig
import com.openlattice.chronicle.configuration.JacksonSecurityConfig
import com.openlattice.chronicle.data.ParticipationStatus
import com.openlattice.chronicle.study.StudyApi
import java.util.UUID
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.springframework.http.MediaType
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch
import org.springframework.test.web.servlet.setup.MockMvcBuilders

internal class ParticipationStatusPatchTest : StudyControllerFixture() {
    @After fun clear() = TestSecurityUtils.clearSecurityContext()

    @Test
    fun rejectsReadOnlyStatusesBeforeRevisionAndReturnsEmptySuccess() {
        val mapper = JacksonSecurityConfig().secureObjectMapper()
        val handler = ChronicleServerExceptionHandler(auditingManager, ErrorSanitizationConfig())
        val mvc = MockMvcBuilders.standaloneSetup(controller).setControllerAdvice(handler)
            .setMessageConverters(MappingJackson2HttpMessageConverter(mapper)).build()
        val study = UUID.randomUUID()
        val path = "${StudyApi.CONTROLLER}/$study/participant/p1/status"
        fun change(target: String, tag: String?) = mvc.perform(patch(path).param("participationStatus", target)
            .apply { if (tag != null) header("If-Match", tag) }).andReturn().response

        for (target in listOf("ERASED", "UNKNOWN")) {
            for (tag in listOf(null, "*", "W/\"3\"", "\"3\"")) {
                val response = change(target, tag)
                assertEquals(400, response.status)
                assertEquals(MediaType.APPLICATION_PROBLEM_JSON_VALUE, response.contentType)
                val problem = mapper.readTree(response.contentAsByteArray)
                assertEquals("tag:chronicle.internal,2026:PARTICIPATION_STATUS_NOT_WRITABLE", problem.path("type").asText())
                assertEquals(400, problem.path("status").intValue())
            }
        }
        verifyNoInteractions(studyService)
        val success = change("PAUSED", "\"3\"")
        assertEquals(204, success.status)
        assertEquals(0, success.contentAsByteArray.size)
        verify(studyService).updateParticipationStatus(study, "p1", ParticipationStatus.PAUSED, 3L)
    }
}
