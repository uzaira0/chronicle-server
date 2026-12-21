package com.openlattice.chronicle.controllers

import com.fasterxml.jackson.databind.JsonMappingException
import com.openlattice.chronicle.services.studies.ParticipantWithdrawnException
import com.openlattice.chronicle.study.SilenceFormSetting
import com.openlattice.chronicle.services.upload.BatteryRequestRejected
import com.openlattice.chronicle.auditing.AuditingManager
import com.openlattice.chronicle.configuration.ErrorSanitizationConfig
import com.openlattice.chronicle.constants.CustomMediaType.FILE_TYPE_PARAMETER
import com.openlattice.chronicle.exceptions.CandidateNotFoundException
import com.openlattice.chronicle.exceptions.OrganizationNotFoundException
import com.openlattice.chronicle.exceptions.StudyNotFoundException
import com.openlattice.chronicle.util.SsrfException
import com.openlattice.chronicle.util.SsrfViolationType
import jakarta.servlet.http.HttpServletRequest
import java.sql.SQLException
import java.sql.SQLTransientConnectionException
import java.util.*
import com.openlattice.chronicle.storage.CollectionHistoryIncomplete
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.Mockito
import org.springframework.core.MethodParameter
import org.springframework.http.HttpStatus
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.security.access.AccessDeniedException
import org.springframework.security.authentication.BadCredentialsException
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.bind.MissingRequestHeaderException
import org.springframework.web.bind.MissingServletRequestParameterException
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ResponseStatusException

class ChronicleServerExceptionHandlerTest : ChronicleServerExceptionHandlerTestSupport() {

    @Test
    fun onlyADisabledSilenceFormTellsThePhoneToClearItsAnswer() {
        requireSilenceFormEnabled(SilenceFormSetting(24))
        for (disabled in listOf(null, SilenceFormSetting())) {
            val error = assertThrows(SilenceFormDisabledException::class.java) { requireSilenceFormEnabled(disabled) }
            val response = handler.handleResponseStatusException(mockRequest(), error)
            assertEquals(HttpStatus.CONFLICT, response.statusCode)
            assertEquals("SILENCE_FORM_DISABLED", response.body?.code)
            val generic = ResponseStatusException(HttpStatus.CONFLICT, error.reason)
            assertNull(handler.handleResponseStatusException(mockRequest(), generic).body?.code)
        }
    }

    @Test
    fun phoneWithdrawalHasAStableConflictCode() {
        val response = handler.handleResponseStatusException(MockHttpServletRequest(), ParticipantWithdrawnException())
        assertEquals(HttpStatus.CONFLICT, response.statusCode)
        assertEquals("PARTICIPANT_WITHDRAWN", response.body?.code)
    }

    @Test
    fun batteryProblemsOnlyIdentifyRejectedRowsForRowDefects() {
        val row = mapOf("index" to 2, "field" to "record_id", "reason" to "INVALID_FIELD")
        for (code in listOf("UPLOAD_EVIDENCE_MISSING", "REQUEST_FIELD_REJECTED", "UPLOAD_ROW_REJECTED")) {
            val rejected = row.takeIf { code == "UPLOAD_ROW_REJECTED" }
            val result = handler.batteryRequestRejected(BatteryRequestRejected(code, rejected))
            assertEquals(400, result.statusCode.value())
            assertEquals("application/problem+json", result.headers.contentType.toString())
            val body = requireNotNull(result.body)
            assertEquals(code, body["code"])
            assertEquals("tag:chronicle.internal,2026:$code", body["type"])
            assertEquals(rejected?.let { listOf(it) }, body["rejectedRows"])
            UUID.fromString(body["instance"].toString().removePrefix("urn:uuid:"))
        }
    }


    @Test
    fun invalidEnumQueryParametersReturnSanitized400AcrossControllers() {
        val mapper = com.openlattice.chronicle.configuration.JacksonSecurityConfig().secureObjectMapper()
        val pod = com.openlattice.chronicle.pods.servlet.ChronicleServerMvcPod(mapper)
        pod.setServletContext(org.springframework.mock.web.MockServletContext())
        val mvc = MockMvcBuilders.standaloneSetup(
            Mockito.mock(SurveyController::class.java), Mockito.mock(AuthorizationsController::class.java),
        ).setControllerAdvice(handler)
            .setContentNegotiationManager(pod.mvcContentNegotiationManager())
            .setCustomHandlerMapping {
                org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping().apply {
                    setContentNegotiationManager(pod.mvcContentNegotiationManager())
                }
            }
            .setMessageConverters(org.springframework.http.converter.json.MappingJackson2HttpMessageConverter(mapper))
            .build()
        val id = UUID.randomUUID()
        val questionnaireData = "/chronicle/v3/survey/$id/questionnaire/$id/data"
        val invalidValue = "AAA"
        val badRequest = HttpStatus.BAD_REQUEST.value()
        for ((path, parameters, status) in listOf(
            Triple(questionnaireData, mapOf("type" to invalidValue, FILE_TYPE_PARAMETER to invalidValue), badRequest),
            Triple("/chronicle/v3/authorizations", mapOf("objectType" to invalidValue, "permission" to "READ"), badRequest),
            // CSV is supported, but the route also requires the type parameter.
            Triple(questionnaireData, mapOf(FILE_TYPE_PARAMETER to "csv"), badRequest),
            Triple(questionnaireData, mapOf(FILE_TYPE_PARAMETER to "parquet"), HttpStatus.NOT_ACCEPTABLE.value()),
        )) {
            val request = get(path).contextPath("/chronicle")
            parameters.forEach { (name, value) -> request.param(name, value) }
            val response = mvc.perform(request).andReturn().response
            assertEquals(path, status, response.status)
            val body = mapper.readTree(response.contentAsString)
            assertTrue("Expected a JSON error body: ${response.contentAsString}", body.isObject)
            assertEquals(status, body["status"].asInt())
            assertTrue(body["errorId"].asText().startsWith("ERR-"))
            for (internal in listOf(invalidValue, "com.openlattice", "org.springframework", id.toString())) {
                assertFalse(response.contentAsString, response.contentAsString.contains(internal))
            }
        }
    }

    @RestController
    class MissingDecisionFixture {
        @PostMapping("/missing-authority")
        fun acknowledge(): Unit = throw com.openlattice.chronicle.services.studies.ReceiptAuthorityUnavailable()

        @PostMapping("/incomplete-history")
        fun gap(): Unit = throw CollectionHistoryIncomplete()

        @PostMapping("/missing-decision")
        fun upload(): Unit = throw com.openlattice.chronicle.services.studies.CollectionDecisionPendingException()
    }

    @Test
    fun missingDecisionIsDistinctFromPendingConsentCopy() {
        val mapper = com.openlattice.chronicle.configuration.JacksonSecurityConfig().secureObjectMapper()
        val mvc = MockMvcBuilders.standaloneSetup(MissingDecisionFixture()).setControllerAdvice(handler)
            .setMessageConverters(org.springframework.http.converter.json.MappingJackson2HttpMessageConverter(mapper))
            .build()
        val result = mvc.perform(post("/missing-decision")).andReturn().response
        assertEquals(400, result.status)
        val body = mapper.readTree(result.contentAsByteArray)
        assertEquals(400, body.path("status").intValue())
        assertEquals("tag:chronicle.internal,2026:DECISION_UNKNOWN", body.path("type").asText())
        for (route in listOf("/missing-authority", "/incomplete-history")) {
            val pending = mvc.perform(post(route)).andReturn().response
            assertEquals(503, pending.status)
            assertEquals("5", pending.getHeader("Retry-After"))
            val retry = mapper.readTree(pending.contentAsByteArray)
            assertEquals(503, retry.path("status").intValue())
            assertEquals("SERVICE_UNAVAILABLE", retry.path("type").asText())
        }
    }

    // --- handleResponseStatusException ---
    //
    // Regression: with no handler for ResponseStatusException these fell through to
    // handleOtherExceptions, so a controller's deliberate 401/404/400 reached the client as
    // "500 Internal Server Error" while the log recorded the real status. Observed live on
    // POST /chronicle/v3/participant-access/exchange: reusing a spent participant access code
    // logged `401 UNAUTHORIZED "Access code is invalid, expired, revoked, or already used"`
    // and answered 500.

    @Test
    fun testHandleResponseStatusExceptionKeepsTheChosenStatus() {
        val e = ResponseStatusException(HttpStatus.UNAUTHORIZED, "Access code is invalid, expired, revoked, or already used")
        val result = handler.handleResponseStatusException(mockRequest(), e)
        assertEquals(HttpStatus.UNAUTHORIZED, result.statusCode)
        assertEquals(401, result.body?.status)
    }

    @Test
    fun testHandleResponseStatusExceptionKeepsTheControllerReason() {
        val e = ResponseStatusException(HttpStatus.NOT_FOUND, "Participant is not registered")
        val result = handler.handleResponseStatusException(mockRequest(), e)
        assertEquals(HttpStatus.NOT_FOUND, result.statusCode)
        assertEquals("Participant is not registered", result.body?.message)
        assertEquals("Not Found", result.body?.error)
    }

    @Test
    fun testHandleResponseStatusExceptionFallsBackToTheStatusPhraseWithoutAReason() {
        val e = ResponseStatusException(HttpStatus.FORBIDDEN)
        val result = handler.handleResponseStatusException(mockRequest(), e)
        assertEquals(HttpStatus.FORBIDDEN, result.statusCode)
        assertEquals("Forbidden", result.body?.message)
    }

    @Test
    fun testHandleResponseStatusExceptionPreservesPayloadTooLargeText() {
        for (reason in listOf(null, "Export exceeds the limit")) {
            val result = handler.handleResponseStatusException(
                mockRequest(), ResponseStatusException(HttpStatus.CONTENT_TOO_LARGE, reason))
            assertEquals(413, result.statusCode.value())
            assertEquals(ChronicleServerExceptionHandler.PAYLOAD_TOO_LARGE_REASON, result.body?.error)
            assertEquals(reason ?: result.body?.error, result.body?.message)
        }
    }

    @Test
    fun testHandleResponseStatusExceptionStillSanitizesServerErrors() {
        // A 5xx must not leak the reason, even though the controller supplied one.
        val e = ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "postgres pool exhausted on host db-7")
        val result = handler.handleResponseStatusException(mockRequest(), e)
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, result.statusCode)
        assertEquals(503, result.body?.status)
        assertEquals("Service Unavailable", result.body?.error)
        assertFalse(requireNotNull(result.body?.message) { "Server error response should include a message" }.contains("db-7"))
    }

    @Test
    fun testHandleResponseStatusExceptionIncludesErrorId() {
        val e = ResponseStatusException(HttpStatus.BAD_REQUEST, "resourceId is only valid for QUESTIONNAIRE access codes")
        val result = handler.handleResponseStatusException(mockRequest(), e)
        assertNotNull(result.body?.errorId)
        assertTrue(result.body?.errorId?.startsWith("ERR-") == true)
    }

    // --- handleNullPointerException ---

    @Test
    fun testHandleNullPointerExceptionReturns500() {
        val e = NullPointerException("null ref")
        val result = handler.handleNullPointerException(mockRequest(), e)
        assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, result.statusCode)
        assertEquals(500, result.body?.status)
    }

    @Test
    fun testHandleNullPointerExceptionIncludesErrorId() {
        val e = NullPointerException("null ref")
        val result = handler.handleNullPointerException(mockRequest(), e)
        assertNotNull(result.body?.errorId)
        assertTrue(result.body?.errorId?.startsWith("ERR-") == true)
    }

    @Test
    fun testHandleNullPointerExceptionIncludesPath() {
        val e = NullPointerException("null ref")
        val result = handler.handleNullPointerException(mockRequest("/api/studies"), e)
        assertEquals("/api/studies", result.body?.path)
    }

    @Test
    fun testErrorPathRedactsRequestIdentifiers() {
        val studyId = "550e8400-e29b-41d4-a716-446655440000"
        val participantId = "u15-device-owner"
        val e = NullPointerException("null ref")

        val result = handler.handleNullPointerException(
            mockRequest("/chronicle/v4/study/$studyId/participant/$participantId/ios/screen-time?token=secret"),
            e
        )

        assertEquals(
            "/chronicle/v4/study/{studyId}/participant/{participantId}/ios/screen-time",
            result.body?.path
        )
        assertFalse(result.body?.path?.contains(studyId) == true)
        assertFalse(result.body?.path?.contains(participantId) == true)
        assertFalse(result.body?.path?.contains("token=secret") == true)
    }

    @Test
    fun testHandleNullPointerExceptionGenericMessage() {
        val e = NullPointerException("internal details")
        val result = handler.handleNullPointerException(mockRequest(), e)
        assertTrue(result.body?.message?.contains("unexpected error") == true)
        assertFalse(result.body?.message?.contains("internal details") == true)
    }

    // --- handleNotFoundException ---

    @Test
    fun testHandleStudyNotFoundReturns404() {
        val studyId = UUID.randomUUID()
        val e = StudyNotFoundException(studyId, "study not found")
        val result = handler.handleNotFoundException(mockRequest(), e)
        assertEquals(HttpStatus.NOT_FOUND, result.statusCode)
        assertEquals(404, result.body?.status)
    }

    @Test
    fun testHandleCandidateNotFoundReturns404() {
        val candidateId = UUID.randomUUID()
        val e = CandidateNotFoundException(candidateId)
        val result = handler.handleNotFoundException(mockRequest(), e)
        assertEquals(HttpStatus.NOT_FOUND, result.statusCode)
    }

    @Test
    fun testHandleOrganizationNotFoundReturns404() {
        val orgId = UUID.randomUUID()
        val e = OrganizationNotFoundException(orgId, "org not found")
        val result = handler.handleNotFoundException(mockRequest(), e)
        assertEquals(HttpStatus.NOT_FOUND, result.statusCode)
    }

    @Test
    fun testHandleNoSuchElementReturns404() {
        val e = NoSuchElementException("no element")
        val result = handler.handleNotFoundException(mockRequest(), e)
        assertEquals(HttpStatus.NOT_FOUND, result.statusCode)
    }

    @Test
    fun testHandleNotFoundGenericMessage() {
        val e = NoSuchElementException("secret details")
        val result = handler.handleNotFoundException(mockRequest(), e)
        assertEquals("The requested resource was not found", result.body?.message)
    }

    // --- handleIllegalArgumentException ---

    @Test
    fun testHandleIllegalArgumentReturns400() {
        val e = IllegalArgumentException("bad input")
        val result = handler.handleIllegalArgumentException(mockRequest(), e)
        assertEquals(HttpStatus.BAD_REQUEST, result.statusCode)
        assertEquals(400, result.body?.status)
    }

    @Test
    fun testHandleIllegalArgumentSanitizesMessage() {
        val e = IllegalArgumentException("SELECT * FROM users WHERE id=1")
        val result = handler.handleIllegalArgumentException(mockRequest(), e)
        assertFalse(result.body?.message?.contains("SELECT") == true)
    }

    @Test
    fun testHandleIllegalArgumentIncludesErrorId() {
        val e = IllegalArgumentException("bad input")
        val result = handler.handleIllegalArgumentException(mockRequest(), e)
        assertNotNull(result.body?.errorId)
    }

    // --- handleIllegalStateException ---

    @Test
    fun testHandleIllegalStateReturns409() {
        val e = IllegalStateException("invalid state")
        val result = handler.handleIllegalStateException(mockRequest(), e)
        assertEquals(HttpStatus.CONFLICT, result.statusCode)
        assertEquals(409, result.body?.status)
    }

    @Test
    fun testHandleIllegalStateSanitizesMessage() {
        val e = IllegalStateException("com.openlattice.chronicle.internal.Class failed")
        val result = handler.handleIllegalStateException(mockRequest(), e)
        assertFalse(result.body?.message?.contains("com.openlattice") == true)
    }

    // --- handleAuthenticationException ---

    @Test
    fun testHandleAuthenticationReturns401() {
        val e = BadCredentialsException("invalid token")
        val result = handler.handleAuthenticationException(mockRequest(), e)
        assertEquals(HttpStatus.UNAUTHORIZED, result.statusCode)
        assertEquals(401, result.body?.status)
    }

    @Test
    fun testHandleAuthenticationGenericMessage() {
        val e = BadCredentialsException("token expired at 2024-01-01")
        val result = handler.handleAuthenticationException(mockRequest(), e)
        assertEquals("Authentication required", result.body?.message)
    }

    // --- handleUnauthorizedExceptions (AccessDeniedException) ---

    @Test
    fun testHandleAccessDeniedReturns403() {
        val e = AccessDeniedException("access denied")
        val result = handler.handleUnauthorizedExceptions(mockRequest(), e)
        assertEquals(HttpStatus.FORBIDDEN, result.statusCode)
        assertEquals(403, result.body?.status)
    }

    @Test
    fun testHandleAccessDeniedGenericMessage() {
        val e = AccessDeniedException("user xyz cannot access resource abc")
        val result = handler.handleUnauthorizedExceptions(mockRequest(), e)
        assertEquals("Access denied", result.body?.message)
    }

    // --- handleJsonExceptions ---

    @Test
    fun testHandleJsonExceptionReturns400() {
        val e = Mockito.mock(JsonMappingException::class.java)
        Mockito.`when`(e.originalMessage).thenReturn("invalid json field")
        Mockito.`when`(e.message).thenReturn("invalid json field")

        val result = handler.handleJsonExceptions(mockRequest(), e)
        assertEquals(HttpStatus.BAD_REQUEST, result.statusCode)
        assertEquals("Invalid JSON format", result.body?.message)
    }

    // --- handleOtherExceptions ---

    @Test
    fun testHandleOtherExceptionsReturns500InProd() {
        val e = Exception("unexpected error")
        val result = handler.handleOtherExceptions(mockRequest(), e)
        assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, result.statusCode)
    }

    @Test
    fun testHandleOtherExceptionsGenericMessageInProd() {
        val e = Exception("internal class details exposed")
        val result = handler.handleOtherExceptions(mockRequest(), e)
        assertTrue(result.body?.message?.contains("unexpected error") == true)
    }

    @Test
    fun testHandleOtherExceptionsInDevModeShowsDetails() {
        val devHandler = ChronicleServerExceptionHandler(auditingManager, devConfig)
        val e = Exception("detailed error message")
        val result = devHandler.handleOtherExceptions(mockRequest(), e)
        assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, result.statusCode)
        assertEquals("detailed error message", result.body?.message)
    }

    @Test
    fun testHandleOtherExceptionsInDevModeDoesNotExposeStackTrace() {
        val devHandler = ChronicleServerExceptionHandler(auditingManager, devConfig)
        val e = Exception("detailed error")
        val result = devHandler.handleOtherExceptions(mockRequest(), e)
        assertNull(result.body?.trace)
    }

    @Test
    fun testHandleOtherExceptionsInProdExcludesStackTrace() {
        val e = Exception("detailed error")
        val result = handler.handleOtherExceptions(mockRequest(), e)
        assertNull(result.body?.trace)
    }

    // --- Error ID uniqueness ---

    @Test
    fun testUniqueErrorIds() {
        val e = RuntimeException("test")
        val req = mockRequest()
        val result1 = handler.handleOtherExceptions(req, e)
        val result2 = handler.handleOtherExceptions(req, e)
        assertNotEquals(result1.body?.errorId, result2.body?.errorId)
    }

    // --- No error ID config ---

    @Test
    fun testNoErrorIdConfig() {
        val noIdHandler = ChronicleServerExceptionHandler(auditingManager, noErrorIdConfig)
        val e = NullPointerException("test")
        val result = noIdHandler.handleNullPointerException(mockRequest(), e)
        assertNull(result.body?.errorId)
    }

    private val noErrorIdConfig = ErrorSanitizationConfig(
        includeErrorId = false
    )

    // --- handleSsrfException ---

    @Test
    fun testHandleSsrfExceptionReturns403() {
        val e = SsrfException(
            SsrfViolationType.PRIVATE_IP,
            "http://internal:8080",
            "Blocked private IP"
        )
        val result = handler.handleSsrfException(mockRequest(), e)
        assertEquals(HttpStatus.FORBIDDEN, result.statusCode)
        assertEquals("Access denied", result.body?.message)
    }


}

abstract class ChronicleServerExceptionHandlerTestSupport {
    protected val auditingManager = Mockito.mock(AuditingManager::class.java)
    protected val config = ErrorSanitizationConfig(
        sanitizeErrors = true,
        includeErrorId = true,
        logFullErrors = false
    )
    protected val devConfig = ErrorSanitizationConfig(
        sanitizeErrors = false,
        includeStackTrace = true,
        includeErrorId = true,
        logFullErrors = false
    )

    protected var handler = ChronicleServerExceptionHandler(auditingManager, config)

    @Before
    fun setUp() {
        handler = ChronicleServerExceptionHandler(auditingManager, config)
    }

    protected fun mockRequest(uri: String = "/api/test"): MockHttpServletRequest {
        return MockHttpServletRequest("GET", uri)
    }

}

class ChronicleServerSqlExceptionHandlerTest : ChronicleServerExceptionHandlerTestSupport() {
    @Test
    fun databaseCauseClassificationReturnsClientAndRetryableStatusesWithoutPayload() {
        val mapper = com.openlattice.chronicle.configuration.JacksonSecurityConfig().secureObjectMapper()
        val cases = listOf(
            SQLException("uniquePayloadSentinel", "22021") to 400,
            SQLException("uniquePayloadSentinel", "22P05") to 400,
            SQLException("uniquePayloadSentinel", "42501") to 403,
            SQLException("uniquePayloadSentinel", "42P01") to 500,
            SQLException("uniquePayloadSentinel", "53100") to 503,
            SQLTransientConnectionException("uniquePayloadSentinel") to 503,
        )
        for ((error, status) in cases) {
            for (wrapped in listOf(false, true)) {
                val result = if (wrapped) handler.handleOtherExceptions(mockRequest(), RuntimeException("uniquePayloadSentinel", error))
                    else handler.handleSqlException(mockRequest(), error)
                assertEquals(status, result.statusCode.value())
                assertFalse(result.body.toString().contains("uniquePayloadSentinel"))
                val body = mapper.readTree(mapper.writeValueAsBytes(result.body))
                if (status == 503) {
                    assertEquals("5", result.headers.getFirst("Retry-After"))
                    assertEquals("SERVICE_UNAVAILABLE", body.path("type").asText())
                    assertEquals(5, body.path("retryAfter").intValue())
                } else {
                    assertNull(result.headers.getFirst("Retry-After"))
                    assertFalse(body.has("type"))
                    assertFalse(body.has("retryAfter"))
                }
            }
        }
    }

    // --- handleSqlException ---

    @Test
    fun testHandleSqlExceptionReturns500() {
        val e = SQLException("ERROR: relation does not exist", "42P01")
        val result = handler.handleSqlException(mockRequest(), e)
        assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, result.statusCode)
        assertEquals(500, result.body?.status)
    }

    @Test
    fun testHandleSqlExceptionNeverExposesSqlDetails() {
        val e = SQLException("ERROR: SELECT * FROM secret_table", "42P01", 1)
        val result = handler.handleSqlException(mockRequest(), e)
        assertFalse(result.body?.message?.contains("SELECT") == true)
        assertFalse(result.body?.message?.contains("secret_table") == true)
    }

    @Test
    fun testHandleSqlExceptionIncludesErrorId() {
        val e = SQLException("db error")
        val result = handler.handleSqlException(mockRequest(), e)
        assertNotNull(result.body?.errorId)
    }

}

class ChronicleServerProtocolExceptionHandlerTest : ChronicleServerExceptionHandlerTestSupport() {
    // --- handleMissingServletRequestParameterException ---

    @Test
    fun testHandleMissingParamReturns400() {
        val e = MissingServletRequestParameterException("studyId", "UUID")
        val result = handler.handleMissingServletRequestParameterException(mockRequest(), e)
        assertEquals(HttpStatus.BAD_REQUEST, result.statusCode)
        assertEquals("Missing required parameter", result.body?.message)
        assertNotNull(result.body?.details)
    }

    @Test
    fun testHandleMissingParamIncludesParamName() {
        val e = MissingServletRequestParameterException("studyId", "UUID")
        val result = handler.handleMissingServletRequestParameterException(mockRequest(), e)
        assertTrue(result.body?.details?.any { it.contains("studyId") } == true)
    }

    @Test
    fun testHandleMissingHeaderReturns400WithoutLeakingValues() {
        val methodParameter = MethodParameter(
            String::class.java.getDeclaredMethod("substring", Int::class.javaPrimitiveType),
            0
        )
        val e = MissingRequestHeaderException(
            "Test-Header",
            methodParameter
        )

        val result = handler.handleMissingRequestHeaderException(mockRequest(), e)

        assertEquals(HttpStatus.BAD_REQUEST, result.statusCode)
        assertEquals("Missing required header", result.body?.message)
        assertEquals(
            listOf("Test-Header: Required header is missing"),
            result.body?.details
        )
    }

    // Regression: a GET to a POST-only route went to the catch-all and answered 500, so a
    // client probing a newer GET against an older server could not detect "method not supported".
    @Test
    fun testWrongMethodOnMappedRouteAnswers405NotA500() {
        val mvc = MockMvcBuilders
            .standaloneSetup(PostOnlyController())
            .setControllerAdvice(handler)
            .build()

        val response = mvc.perform(
            get("/reminders")
        ).andReturn().response

        assertEquals(405, response.status)
        assertEquals("POST", response.getHeader("Allow"))
        assertEquals(HttpStatus.OK.value(), mvc.perform(post("/reminders")).andReturn().response.status)
    }

    /** A refusal raised in a handler, of either forbidden type, answers 403 with the generic message and no detail. */
    @Test
    fun forbiddenDomainExceptionsDispatchAs403WithoutTheirDetail() {
        val mvc = MockMvcBuilders.standaloneSetup(ForbiddingController()).setControllerAdvice(handler).build()
        for (path in listOf("/forbidden/domain", "/forbidden/security")) {
            val response = mvc.perform(get(path)).andReturn().response
            assertEquals(path, 403, response.status)
            assertEquals(path, "Access denied", com.geekbeast.mappers.mappers.ObjectMappers.getJsonMapper()
                .readTree(response.contentAsString).get("message").asText())
            for (leak in listOf("SELECT", "studies", "Forbidding.kt")) {
                assertFalse("$path leaked $leak", response.contentAsString.contains(leak))
            }
        }
    }

    @RestController
    class ForbiddingController {
        private val detail = "SELECT * FROM studies WHERE owner = 'x' at Forbidding.kt:1"

        @org.springframework.web.bind.annotation.GetMapping("/forbidden/domain")
        fun domain(): String = throw com.geekbeast.controllers.exceptions.ForbiddenException(detail)

        @org.springframework.web.bind.annotation.GetMapping("/forbidden/security")
        fun security(): String = throw AccessDeniedException(detail)
    }

    @RestController
    class PostOnlyController {
        @PostMapping("/reminders")
        fun reminders(request: HttpServletRequest): String = request.method
    }
}
