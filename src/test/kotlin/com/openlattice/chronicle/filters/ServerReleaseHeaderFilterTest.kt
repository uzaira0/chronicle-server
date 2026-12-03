package com.openlattice.chronicle.filters

import com.openlattice.chronicle.generated.ChronicleHeaders
import jakarta.servlet.http.HttpServletResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse

/** What the server names in X-Chronicle-Server-Release for each RELEASE_VERSION it can be given. */
class ServerReleaseHeaderFilterTest {
    private fun answer(configured: String?): MockHttpServletResponse {
        val response = MockHttpServletResponse()
        // A later filter refuses the upload and commits the reply before the filter returns.
        ServerReleaseHeaderFilter(configured).doFilter(MockHttpServletRequest("POST", UPLOAD), response) { _, reply ->
            (reply as HttpServletResponse).status = HttpServletResponse.SC_BAD_REQUEST
            reply.writer.write("""{"code":"UPLOAD_ROW_REJECTED"}""")
            reply.flushBuffer()
        }
        assertTrue(response.isCommitted)
        return response
    }

    @Test fun aBundledReleaseIsNamedOnARefusalCommittedDownstream() {
        assertEquals("2026.12.4", answer("2026.12.4").getHeader(ChronicleHeaders.SERVER_RELEASE_HEADER))
    }

    @Test fun anAbsentOrEmptyReleaseSendsNoHeaderRatherThanAnEmptyOne() {
        for (configured in listOf(null, "")) {
            assertFalse("$configured", answer(configured).containsHeader(ChronicleHeaders.SERVER_RELEASE_HEADER))
        }
    }

    @Test fun aReleaseThePhoneWouldDiscardSendsNoHeader() {
        val unusable = listOf(" ", "2026.12.4 ", "2026 12 4", "2026.12.4\n", "versión", "x".repeat(65))
        for (configured in unusable) {
            assertNull(configured, ServerReleaseHeaderFilter.releaseOrNull(configured))
            assertFalse(configured, answer(configured).containsHeader(ChronicleHeaders.SERVER_RELEASE_HEADER))
        }
    }

    @Test fun everyPrintableAsciiCharacterUpToSixtyFourIsKept() {
        val printable = ('!'..'~').joinToString("")
        for (configured in listOf("!", "development", printable.take(64), printable.takeLast(64))) {
            assertEquals(configured, answer(configured).getHeader(ChronicleHeaders.SERVER_RELEASE_HEADER))
        }
    }

    private companion object {
        const val UPLOAD = "/chronicle/v4/study/00000000-0000-0000-0000-000000000001/participant/p/android/battery"
    }
}
