package com.openlattice.chronicle.configuration

import com.openlattice.chronicle.audit.AuditService
import com.openlattice.chronicle.util.ClientIpRecord
import com.openlattice.chronicle.filters.MobileEnrollmentAuthenticationToken
import com.openlattice.chronicle.filters.MobileReviewerAuthenticationToken
import com.openlattice.chronicle.services.participantaccess.EnrollmentAccessCodeScope
import com.openlattice.chronicle.services.participantaccess.ParticipantFormAccessService
import com.openlattice.chronicle.util.API_KEY_HEADER
import jakarta.servlet.http.Cookie
import jakarta.servlet.http.HttpServletRequest
import java.io.ByteArrayOutputStream
import java.time.OffsetDateTime
import java.util.*
import java.util.zip.DeflaterOutputStream
import org.junit.After
import org.junit.Assert
import org.junit.Test
import org.mockito.Mockito
import org.mockito.Mockito.`when`
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.springframework.mock.web.MockFilterChain
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.security.core.context.SecurityContextHolder

class MobileApiRequestFilterTest {

    companion object {
        private const val MOBILE_DATA_PATH =
            "/chronicle/v4/study/00000000-0000-0000-0000-000000000001/participant/test-participant/android"
        private const val MOBILE_UPLOAD_PATH =
            "/chronicle/v4/study/00000000-0000-0000-0000-000000000001/participant/test-participant/android/upload"
        private const val REVIEWER_ENROLLMENT_PATH = "/chronicle/v4/mobile/reviewer-enrollment"
        private const val MOBILE_ENROLLMENT_PATH =
            "/chronicle/v4/study/00000000-0000-0000-0000-000000000001/participant/test-participant/enroll"
        private const val MOBILE_ENROLLMENT_PREVIEW_PATH =
            "/chronicle/v4/study/00000000-0000-0000-0000-000000000001/participant/test-participant/enrollment-preview"
        private const val PUBLIC_DATA_COLLECTION_SETTINGS_PATH =
            "/chronicle/v3/study/00000000-0000-0000-0000-000000000001/settings/collection/android"
        private const val PUBLIC_IOS_COLLECTION_SETTINGS_PATH =
            "/chronicle/v3/study/00000000-0000-0000-0000-000000000001/settings/collection/ios"
        private const val WEB_ACCESS_CODE_PATH =
            "/chronicle/v3/study/00000000-0000-0000-0000-000000000001/participant/test-participant/form-access-codes"
        private fun deflate(body: ByteArray): ByteArray {
            val output = ByteArrayOutputStream()
            DeflaterOutputStream(output).use { it.write(body) }
            return output.toByteArray()
        }
    }

    private fun newFilter(
        internalWebSecret: String = "",
        participantFormAccessService: ParticipantFormAccessService? = null,
        reviewerEnrollmentSecret: String = "",
        reviewerStudyId: UUID? = null,
        auditService: AuditService? = null,
    ): MobileApiRequestFilter {
        return MobileApiRequestFilter(
            internalWebSecret = internalWebSecret,
            participantFormAccessService = participantFormAccessService,
            reviewerEnrollmentSecret = reviewerEnrollmentSecret,
            reviewerStudyId = reviewerStudyId,
            auditService = auditService,
        )
    }

    @After
    fun clearSecurityContext() {
        SecurityContextHolder.clearContext()
    }

    @Test
    fun `v4 enrollment code authenticates without consuming before digest verification`() {
        val accessService = mock(ParticipantFormAccessService::class.java)
        val enrollmentCode = "a".repeat(64)
        val studyId = UUID.fromString("00000000-0000-0000-0000-000000000001")
        `when`(accessService.resolveEnrollmentAccessCodeForRequest(enrollmentCode, studyId, "test-participant"))
            .thenAnswer {
                val authentication = SecurityContextHolder.getContext().authentication
                Assert.assertTrue(authentication is MobileEnrollmentAuthenticationToken)
                Assert.assertEquals(studyId, (authentication as MobileEnrollmentAuthenticationToken).studyId)
                EnrollmentAccessCodeScope(
                    UUID.randomUUID(),
                    studyId,
                    "test-participant",
                    OffsetDateTime.parse("2026-08-17T00:00:00Z"),
                    OffsetDateTime.parse("2026-08-24T00:00:00Z"),
                )
            }
        val filter = newFilter(participantFormAccessService = accessService)
        val request = MockHttpServletRequest("POST", MOBILE_ENROLLMENT_PATH).apply {
            setContent("""{"device":"test"}""".toByteArray())
            addHeader(MobileApiRequestFilter.HEADER_ENROLLMENT_CODE, enrollmentCode)
        }
        val response = MockHttpServletResponse()
        val chain = MockFilterChain()

        filter.doFilter(request, response, chain)

        verify(accessService).resolveEnrollmentAccessCodeForRequest(enrollmentCode, studyId, "test-participant")
        val authentication = SecurityContextHolder.getContext().authentication
        Assert.assertTrue(authentication is MobileEnrollmentAuthenticationToken)
        Assert.assertEquals(studyId, (authentication as MobileEnrollmentAuthenticationToken).studyId)
        Assert.assertNotNull(chain.request)
        Assert.assertEquals(200, response.status)
    }

    @Test
    fun `invalid enrollment code is rejected without entering the controller chain`() {
        val accessService = mock(ParticipantFormAccessService::class.java)
        val enrollmentCode = "b".repeat(64)
        val studyId = UUID.fromString("00000000-0000-0000-0000-000000000001")
        `when`(accessService.resolveEnrollmentAccessCodeForRequest(enrollmentCode, studyId, "test-participant"))
            .thenAnswer {
                val authentication = SecurityContextHolder.getContext().authentication
                Assert.assertTrue(authentication is MobileEnrollmentAuthenticationToken)
                Assert.assertEquals(studyId, (authentication as MobileEnrollmentAuthenticationToken).studyId)
                null
            }
        val filter = newFilter(participantFormAccessService = accessService)
        val request = MockHttpServletRequest("POST", MOBILE_ENROLLMENT_PATH).apply {
            addHeader(MobileApiRequestFilter.HEADER_ENROLLMENT_CODE, enrollmentCode)
        }
        val response = MockHttpServletResponse()
        val chain = MockFilterChain()

        val endpoint = MobileApiRequestFilter.ENROLLMENT_METRIC_ENDPOINT
        val errors = com.openlattice.chronicle.observability.ChronicleMetrics.apiErrorsTotal.labels(endpoint, "POST", "401")
        val before = errors.get()
        com.openlattice.chronicle.observability.ApiMetricsFilter().doFilter(request, response) { req, res ->
            filter.doFilter(req, res, chain)
        }

        Assert.assertEquals(401, response.status)
        Assert.assertNull(chain.request)
        Assert.assertNull(SecurityContextHolder.getContext().authentication)
        Assert.assertEquals(before + 1, errors.get(), 0.0)
        Assert.assertTrue("Enrollment failures must match the alert selector", endpoint.matches(Regex(".*enroll.*")))
    }

    @Test
    fun `preview validates enrollment code without consuming it`() {
        val accessService = mock(ParticipantFormAccessService::class.java)
        val enrollmentCode = "c".repeat(64)
        val studyId = UUID.fromString("00000000-0000-0000-0000-000000000001")
        `when`(accessService.resolveEnrollmentAccessCode(enrollmentCode, studyId, "test-participant"))
            .thenReturn(
                EnrollmentAccessCodeScope(
                    UUID.randomUUID(),
                    studyId,
                    "test-participant",
                    OffsetDateTime.parse("2026-08-17T00:00:00Z"),
                    OffsetDateTime.parse("2026-08-24T00:00:00Z"),
                ),
            )
        val filter = newFilter(participantFormAccessService = accessService)
        val request = MockHttpServletRequest("GET", MOBILE_ENROLLMENT_PREVIEW_PATH).apply {
            addHeader(MobileApiRequestFilter.HEADER_ENROLLMENT_CODE, enrollmentCode)
        }
        val response = MockHttpServletResponse()
        val chain = MockFilterChain()

        filter.doFilter(request, response, chain)

        verify(accessService).resolveEnrollmentAccessCode(enrollmentCode, studyId, "test-participant")
        Assert.assertNotNull(chain.request)
        Assert.assertEquals(200, response.status)
    }



    @Test
    fun `wrong method never consumes an enrollment code`() {
        val accessService = mock(ParticipantFormAccessService::class.java)
        val request = MockHttpServletRequest("GET", MOBILE_ENROLLMENT_PATH).apply {
            addHeader(MobileApiRequestFilter.HEADER_ENROLLMENT_CODE, "e".repeat(64))
        }
        val response = MockHttpServletResponse()
        val chain = MockFilterChain()

        newFilter(participantFormAccessService = accessService).doFilter(request, response, chain)

        Mockito.verifyNoInteractions(accessService)
        Assert.assertNull(chain.request)
        Assert.assertEquals(401, response.status)
    }

    @Test
    fun `reviewer secret authenticates only the exact bootstrap POST with configured study scope`() {
        val studyId = UUID.fromString("00000000-0000-0000-0000-000000000001")
        val reviewerSecret = "reviewer-console-secret-with-at-least-32-random-chars"
        val filter = newFilter(
            reviewerEnrollmentSecret = reviewerSecret,
            reviewerStudyId = studyId,
        )
        val request = MockHttpServletRequest("POST", REVIEWER_ENROLLMENT_PATH).apply {
            addHeader(MobileApiRequestFilter.HEADER_REVIEWER_SECRET, reviewerSecret)
        }
        val response = MockHttpServletResponse()
        val chain = MockFilterChain()

        filter.doFilter(request, response, chain)

        val authentication = SecurityContextHolder.getContext().authentication
        Assert.assertTrue(authentication is MobileReviewerAuthenticationToken)
        Assert.assertEquals(studyId, (authentication as MobileReviewerAuthenticationToken).studyId)
        Assert.assertNotNull(chain.request)
        Assert.assertEquals(200, response.status)
    }

    @Test
    fun `reviewer bootstrap is disabled as not found when no operator secret is configured`() {
        val response = MockHttpServletResponse()
        val chain = MockFilterChain()

        newFilter().doFilter(
            MockHttpServletRequest("POST", REVIEWER_ENROLLMENT_PATH),
            response,
            chain,
        )

        Assert.assertNull(chain.request)
        Assert.assertEquals(404, response.status)
    }

    @Test
    fun `reviewer authentication rejects a wrong secret and ignores other paths`() {
        val studyId = UUID.fromString("00000000-0000-0000-0000-000000000001")
        val reviewerSecret = "reviewer-console-secret-with-at-least-32-random-chars"
        val audit = com.openlattice.chronicle.audit.RecordingAuditingManager()
        val auditService = AuditService(audit)
        val filter = newFilter(
            reviewerEnrollmentSecret = reviewerSecret,
            reviewerStudyId = studyId,
            auditService = auditService,
        )

        val wrongSecretResponse = MockHttpServletResponse()
        val wrongSecretChain = MockFilterChain()
        filter.doFilter(
            MockHttpServletRequest("POST", REVIEWER_ENROLLMENT_PATH).apply {
                addHeader(MobileApiRequestFilter.HEADER_REVIEWER_SECRET, "wrong-secret")
            },
            wrongSecretResponse,
            wrongSecretChain,
        )
        Assert.assertNull(wrongSecretChain.request)
        Assert.assertEquals(401, wrongSecretResponse.status)
        Assert.assertNull(SecurityContextHolder.getContext().authentication)
        val event = audit.events.single()
        Assert.assertEquals(studyId, event.study)
        Assert.assertEquals(false, event.data["success"])
        Assert.assertEquals(401, event.data["responseCode"])
        Assert.assertEquals(ClientIpRecord.WITHHELD, event.request?.clientIpRef)
        Assert.assertFalse(event.toString().contains(reviewerSecret))

        val lookalikeResponse = MockHttpServletResponse()
        val lookalikeChain = MockFilterChain()
        filter.doFilter(
            MockHttpServletRequest("POST", "$REVIEWER_ENROLLMENT_PATH/extra").apply {
                addHeader(MobileApiRequestFilter.HEADER_REVIEWER_SECRET, reviewerSecret)
            },
            lookalikeResponse,
            lookalikeChain,
        )
        Assert.assertNotNull(lookalikeChain.request)
        Assert.assertNull(SecurityContextHolder.getContext().authentication)
        Assert.assertEquals(1, audit.events.size)
    }

    @Test
    fun `reviewer reusable secret never authorizes a wrong-method request`() {
        val reviewerSecret = "reviewer-console-secret-with-at-least-32-random-chars"
        val filter = newFilter(
            reviewerEnrollmentSecret = reviewerSecret,
            reviewerStudyId = UUID.fromString("00000000-0000-0000-0000-000000000001"),
        )
        val response = MockHttpServletResponse()
        val chain = MockFilterChain()

        filter.doFilter(
            MockHttpServletRequest("GET", REVIEWER_ENROLLMENT_PATH).apply {
                addHeader(MobileApiRequestFilter.HEADER_REVIEWER_SECRET, reviewerSecret)
            },
            response,
            chain,
        )

        Assert.assertNull(chain.request)
        Assert.assertEquals(404, response.status)
        Assert.assertNull(SecurityContextHolder.getContext().authentication)
    }

    @Test
    fun `public settings skip mobile body decoding only on the exact GET routes`() {
        val filter = newFilter()
        val publicPaths = listOf(PUBLIC_DATA_COLLECTION_SETTINGS_PATH, PUBLIC_IOS_COLLECTION_SETTINGS_PATH)
        val paths = publicPaths + listOf(
            "$PUBLIC_DATA_COLLECTION_SETTINGS_PATH/private",
            PUBLIC_DATA_COLLECTION_SETTINGS_PATH.replace("00000000-0000-0000-0000-000000000001", "not-a-uuid"),
            PUBLIC_DATA_COLLECTION_SETTINGS_PATH.replace("android", "windows"),
            PUBLIC_DATA_COLLECTION_SETTINGS_PATH.replace("collection/android", "type/DataCollection"),
        )

        val requests = paths.map { "GET" to it } + ("PATCH" to PUBLIC_DATA_COLLECTION_SETTINGS_PATH)
        requests.forEach { (method, path) ->
            val request = MockHttpServletRequest(method, path).apply { addHeader("Content-Encoding", "br") }
            val response = MockHttpServletResponse()
            val chain = MockFilterChain()
            filter.doFilter(request, response, chain)
            val publicRead = method == "GET" && path in publicPaths
            Assert.assertEquals("$method $path", if (publicRead) 200 else 415, response.status)
            if (publicRead) Assert.assertSame(request, chain.request) else Assert.assertNull(chain.request)
        }
    }

    @Test
    fun `device API key requests continue to API key authentication`() {
        val filter = newFilter()
        val request = MockHttpServletRequest("POST", MOBILE_UPLOAD_PATH).apply {
            setContent("""{"data":"test"}""".toByteArray())
            addHeader(API_KEY_HEADER, "device-key")
        }
        val response = MockHttpServletResponse()
        val chain = MockFilterChain()

        filter.doFilter(request, response, chain)

        Assert.assertNotNull(chain.request)
        Assert.assertEquals(200, response.status)
    }

    /**
     * After the filter inflates a phone's deflate upload, every way the application reads the request agrees on the
     * decoded body: no Content-Encoding, the decoded Content-Length, the decoded text through the reader or a skip,
     * and every other header untouched. A body the controller re-reads is the same body.
     */
    @Test
    fun inflatedUploadPresentsOnlyTheDecodedBodyToTheApplication() {
        val filter = newFilter()
        val text = """[{"appPackageName":"cl.example.app","timezone":"America/Santiago"}]""".repeat(50)
        val decodedBody = text.toByteArray(Charsets.UTF_8)
        val encodedBody = deflate(decodedBody)
        val request = MockHttpServletRequest("POST", MOBILE_DATA_PATH).apply {
            setContent(encodedBody)
            characterEncoding = "UTF-8"
            addHeader("Content-Encoding", "deflate")
            addHeader("Content-Length", encodedBody.size.toString())
            addHeader("X-Upload-Attempt", "2")
        }
        val chain = MockFilterChain()

        filter.doFilter(request, MockHttpServletResponse(), chain)

        val downstream = chain.request as HttpServletRequest
        val size = decodedBody.size.toString()
        Assert.assertNull(downstream.getHeader("content-encoding"))
        Assert.assertEquals(size, downstream.getHeader("content-length"))
        Assert.assertEquals("2", downstream.getHeader("X-Upload-Attempt"))
        Assert.assertEquals(emptyList<String>(), java.util.Collections.list(downstream.getHeaders("Content-Encoding")))
        Assert.assertEquals(listOf(size), java.util.Collections.list(downstream.getHeaders("CONTENT-LENGTH")))
        Assert.assertEquals(listOf("2"), java.util.Collections.list(downstream.getHeaders("X-Upload-Attempt")))
        val names = java.util.Collections.list(downstream.headerNames)
        Assert.assertTrue(names.toString(), names.none { it.equals("Content-Encoding", ignoreCase = true) })
        Assert.assertTrue(names.toString(), "X-Upload-Attempt" in names)
        Assert.assertEquals(decodedBody.size, downstream.getIntHeader("Content-Length"))
        Assert.assertEquals(2, downstream.getIntHeader("X-Upload-Attempt"))
        Assert.assertEquals(decodedBody.size.toLong(), downstream.contentLengthLong)
        Assert.assertEquals(text, downstream.reader.readText())
        Assert.assertEquals("the controller can read the body again", text, downstream.reader.readText())
        downstream.inputStream.use { stream ->
            Assert.assertTrue(stream.isReady)
            Assert.assertEquals(2L, stream.skip(2))
            Assert.assertEquals(text.drop(2), String(stream.readBytes(), Charsets.UTF_8))
            Assert.assertTrue(stream.isFinished)
            Assert.assertThrows(UnsupportedOperationException::class.java) { stream.setReadListener(null) }
        }
    }

    @Test
    fun testMalformedDeflateBodyRejected() {
        val filter = newFilter()
        val encodedBody = "not-a-deflate-stream".toByteArray()
        val request = MockHttpServletRequest("POST", MOBILE_DATA_PATH).apply {
            setContent(encodedBody)
            addHeader("Content-Encoding", "deflate")
        }
        val response = MockHttpServletResponse()
        val chain = MockFilterChain()

        filter.doFilter(request, response, chain)

        Assert.assertNull(chain.request)
        Assert.assertEquals(400, response.status)
    }

    @Test
    fun testUnsupportedContentEncodingRejected() {
        val filter = newFilter()
        val body = """{"data":"test"}""".toByteArray()
        val request = MockHttpServletRequest("POST", MOBILE_DATA_PATH).apply {
            setContent(body)
            addHeader("Content-Encoding", "br")
        }
        val response = MockHttpServletResponse()
        val chain = MockFilterChain()

        filter.doFilter(request, response, chain)

        Assert.assertNull(chain.request)
        Assert.assertEquals(415, response.status)
    }

    @Test
    fun testDeflateExpansionBeyondLimitRejected() {
        val filter = MobileApiRequestFilter(
            maxDecodedBodyBytes = 64,
        )
        val encodedBody = deflate(ByteArray(1_024) { 65 })
        val request = MockHttpServletRequest("POST", MOBILE_DATA_PATH).apply {
            setContent(encodedBody)
            addHeader("Content-Encoding", "deflate")
        }
        val response = MockHttpServletResponse()
        val chain = MockFilterChain()

        filter.doFilter(request, response, chain)

        Assert.assertNull(chain.request)
        Assert.assertEquals(413, response.status)
    }

    @Test
    fun testNonMobilePathBypasses() {
        val filter = newFilter()

        val request = MockHttpServletRequest("GET", "/api/web/studies")
        request.setContent(ByteArray(0))

        val response = MockHttpServletResponse()
        val chain = MockFilterChain()

        filter.doFilter(request, response, chain)

        Assert.assertNotNull("Non-mobile path should bypass the filter", chain.request)
        Assert.assertEquals(200, response.status)
    }

    @Test
    fun `browser credentials require the trusted proxy marker to bypass mobile body decoding`() {
        val secret = "internal-web-test-marker"
        for ((configured, marker) in listOf(secret to secret, secret to "true", "" to "true")) {
            for (header in listOf("Authorization", "Cookie", null)) {
                val request = MockHttpServletRequest("POST", WEB_ACCESS_CODE_PATH).apply {
                    addHeader(MobileSecurityConfiguration.INTERNAL_WEB_HEADER, marker)
                    addHeader("Content-Encoding", "br")
                }
                if (header == "Authorization") request.addHeader(header, "Bearer browser-jwt-placeholder")
                if (header == "Cookie") request.setCookies(Cookie("chronicle_auth", "browser-jwt-placeholder"))
                val response = MockHttpServletResponse()
                val chain = MockFilterChain()

                newFilter(internalWebSecret = configured).doFilter(request, response, chain)

                val trusted = configured == marker && header != null
                Assert.assertEquals(if (trusted) 200 else 415, response.status)
                if (trusted) Assert.assertSame(request, chain.request) else Assert.assertNull(chain.request)
            }
        }
    }

    @Test
    fun `device credentials and enrollment requests stay on the mobile path with a trusted marker`() {
        val secret = "internal-web-test-marker"
        for ((method, path) in listOf("POST" to MOBILE_UPLOAD_PATH, "GET" to MOBILE_ENROLLMENT_PREVIEW_PATH)) {
            val request = MockHttpServletRequest(method, path).apply {
                addHeader(MobileSecurityConfiguration.INTERNAL_WEB_HEADER, secret)
                addHeader("Authorization", "Bearer browser-jwt-placeholder")
                addHeader("Content-Encoding", "br")
                if (method == "POST") addHeader(API_KEY_HEADER, "device-key")
            }
            val response = MockHttpServletResponse()
            val chain = MockFilterChain()

            newFilter(internalWebSecret = secret).doFilter(request, response, chain)

            Assert.assertEquals(if (method == "POST") 415 else 401, response.status)
            Assert.assertNull(chain.request)
        }
    }

    @Test
    fun testWebApiPathBypasses() {
        val filter = newFilter()

        val request = MockHttpServletRequest("POST", "/api/web/data")
        request.setContent("""{"data":"test"}""".toByteArray())

        val response = MockHttpServletResponse()
        val chain = MockFilterChain()

        filter.doFilter(request, response, chain)

        Assert.assertNotNull("Web API path should bypass the filter", chain.request)
        Assert.assertEquals(200, response.status)
    }

    @Test
    fun testRootPathBypasses() {
        val filter = newFilter()

        val request = MockHttpServletRequest("GET", "/health")
        request.setContent(ByteArray(0))

        val response = MockHttpServletResponse()
        val chain = MockFilterChain()

        filter.doFilter(request, response, chain)

        Assert.assertNotNull("Root path should bypass the filter", chain.request)
        Assert.assertEquals(200, response.status)
    }

}
