package com.openlattice.chronicle.controllers

import com.openlattice.chronicle.auditing.AuditingManager
import com.openlattice.chronicle.configuration.ErrorSanitizationConfig
import com.openlattice.chronicle.configuration.JacksonSecurityConfig
import com.openlattice.chronicle.services.studies.ParticipantProcessingService
import com.openlattice.chronicle.study.StudyApi
import com.openlattice.chronicle.util.ifMatchHeader
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.springframework.http.MediaType
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.server.ResponseStatusException

class EntityTagsTest {
    @Test
    fun settingsRequireExactlyOneIssuedStrongRevision() {
        for (revision in listOf(0L, 113L, Long.MAX_VALUE)) {
            assertEquals(revision, parseSettingsRevisionPrecondition("\"$revision\""))
            assertEquals(revision, parseSettingsRevisionPrecondition(" \t\"$revision-gzip\" "))
        }
        fun refused(status: Int, tag: String?) {
            val failure = assertThrows(ResponseStatusException::class.java) { parseSettingsRevisionPrecondition(tag) }
            assertEquals(tag, status, failure.statusCode.value())
        }
        for (missing in listOf(null, "  ")) refused(428, missing)
        refused(400, " * ")
        for (suffix in listOf("--gzip", "-GZIP", "-gzip-gzip", "-br", "--br", "-zstd", "--zstd", "-deflate", "--deflate")) {
            refused(412, "\"113$suffix\"")
        }
        for (tag in listOf("W/\"113\"", "W/\"113-gzip\"", "113", "\"0113\"", "\"113\", \"114\"",
                          "\"-7\"", "\"not-a-revision\"", "\"9223372036854775808\"", "\"\"113\"\"")) {
            refused(412, tag)
        }
        val repeated = MockHttpServletRequest().apply {
            addHeader("If-Match", "\"113\"")
            addHeader("If-Match", "\"114\"")
        }
        refused(412, repeated.ifMatchHeader())
    }

    @Test
    fun participantWriteRequiresTheQuotedBodyRevisionAndRefusesTheWildcardAsAProblem() {
        val service = mock(ParticipantProcessingService::class.java)
        val handler = ChronicleServerExceptionHandler(mock(AuditingManager::class.java), ErrorSanitizationConfig())
        val mapper = JacksonSecurityConfig().secureObjectMapper()
        val mvc = MockMvcBuilders.standaloneSetup(ParticipantProcessingController(service)).setControllerAdvice(handler)
            .setMessageConverters(MappingJackson2HttpMessageConverter(mapper)).build()
        val study = UUID.randomUUID()
        val path = "${StudyApi.BASE}/$study/participant/p1/processing-block"
        fun change(tag: String?) = mvc.perform(post(path).contentType(MediaType.APPLICATION_JSON)
            .content("""{"reason":"Review"}""").apply { if (tag != null) header("If-Match", tag) }).andReturn().response

        assertEquals(428, change(null).status)
        assertEquals(412, change("W/\"113\"").status)
        assertEquals(412, change("\"113-gzip\"").status)
        val wildcard = change("*")
        assertEquals(400, wildcard.status)
        assertEquals(MediaType.APPLICATION_PROBLEM_JSON_VALUE, wildcard.contentType)
        val problem = mapper.readTree(wildcard.contentAsByteArray)
        assertEquals("tag:chronicle.internal,2026:PRECONDITION_WILDCARD_REFUSED", problem.path("type").asText())
        assertEquals(400, problem.path("status").intValue())
        verifyNoInteractions(service)
        assertEquals(200, change("\"113\"").status)
        verify(service).block(study, "p1", "Review", 113L)
    }
}
