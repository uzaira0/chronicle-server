package com.openlattice.chronicle.controllers

import com.fasterxml.jackson.databind.JsonMappingException
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.exc.InvalidFormatException
import com.fasterxml.jackson.databind.exc.UnrecognizedPropertyException
import com.openlattice.chronicle.ScopedLogCapture
import com.openlattice.chronicle.configuration.ErrorSanitizationConfig
import java.io.IOException
import java.io.InputStream
import java.sql.SQLException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.slf4j.MDC
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpInputMessage
import org.springframework.http.converter.HttpMessageNotReadableException
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.web.servlet.NoHandlerFoundException

class ExceptionLoggingTest {
    private val logging = ExceptionLogging(ErrorSanitizationConfig())

    /** The thread-context values log4j2.xml writes as `status`, `error_id`, `error_class` and `error_cause`. */
    private val fields = "%p|%X{httpStatus}|%X{errorId}|%X{errorClass}|%X{errorCause}|%m"

    private class Row {
        var known: Int = 0
    }

    private fun lines(write: () -> Unit): List<String> =
        ScopedLogCapture(ChronicleServerExceptionHandler::class.java, pattern = fields).use { capture ->
            write()
            capture.messages.toList()
        }.also {
            for (name in listOf("httpStatus", "errorId", "errorClass", "errorCause")) {
                assertNull("$name must not reach a later line of the request", MDC.get(name))
            }
        }

    @Test
    fun unreadableBodyMeasurementDoesNotSwallowErrors() {
        val failure = AssertionError("body-error-sentinel")
        val thrown = assertThrows(AssertionError::class.java) {
            logging.logUnreadableBody("error-reference", unreadableBody(failure), status = 400)
        }
        assertTrue(thrown === failure)
    }

    @Test
    fun unreadableBodyMeasurementRecoversFromExceptionsWithoutLoggingContent() {
        ScopedLogCapture(ChronicleServerExceptionHandler::class.java).use { capture ->
            logging.logUnreadableBody("error-reference", unreadableBody(IOException("body-private-sentinel")), status = 400)
            assertTrue(capture.messages.any { it.contains("length=-1") })
            assertFalse(capture.messages.any { it.contains("body-private-sentinel") })
        }
    }

    @Test
    fun everyLineNamesTheStatusTheErrorIdAndTheExceptionClass() {
        val request = MockHttpServletRequest("POST", "/chronicle/v4/study/fixture")
        val logged = lines {
            logging.logExceptionWithId("id-1", request, IllegalStateException("outer", IOException("inner")), status = 500)
            logging.logExceptionWithId("id-2", request, IllegalArgumentException("bad"), status = 400, clientError = true)
            logging.logExceptionWithId("id-3", request, HttpMessageNotReadableException("value-sentinel", input("{}")),
                status = 400, logMessage = false, clientError = true)
            logging.logDatabaseException("id-4", SQLException("statement-sentinel", "23505", 7), status = 409)
            logging.logExceptionWithId("id-5", request, IllegalStateException("wrapped", SQLException("statement-sentinel", "40001")),
                status = 503)
            logging.logExceptionWithId("id-6", request,
                NoHandlerFoundException("GET", "/private/participant-name-sentinel", HttpHeaders()),
                status = 404, clientError = true)
        }

        assertEquals(6, logged.size)
        assertTrue(logged[0], logged[0].startsWith("ERROR|500|id-1|java.lang.IllegalStateException|java.io.IOException|"))
        assertTrue(logged[1], logged[1].startsWith("WARN|400|id-2|java.lang.IllegalArgumentException||"))
        assertTrue(logged[2], logged[2].startsWith("WARN|400|id-3|${HttpMessageNotReadableException::class.java.name}||"))
        assertTrue(logged[3], logged[3].startsWith("ERROR|409|id-4|java.sql.SQLException||"))
        assertTrue(logged[4], logged[4].startsWith("ERROR|503|id-5|java.sql.SQLException||"))
        assertTrue(logged[5], logged[5].startsWith("WARN|404|id-6|${NoHandlerFoundException::class.java.name}||"))
        for (sentinel in listOf("value-sentinel", "statement-sentinel", "participant-name-sentinel")) {
            assertFalse(sentinel, logged.any { it.contains(sentinel) })
        }
    }

    @Test
    fun anUnknownPropertyIsNamedWithItsPathAndItsValueIsNot() {
        val body = """[{"known":1},{"known":2,"deviceNickname":"MARKER-VALUE-8c1f"}]"""
        val failure = assertThrows(UnrecognizedPropertyException::class.java) {
            ObjectMapper().readValue(body, Array<Row>::class.java)
        }
        assertTrue("the parser's own message repeats the body", failure.message.orEmpty().contains("deviceNickname"))

        val line = lines {
            logging.logUnreadableBody("id-7", HttpMessageNotReadableException("JSON parse error: ${failure.message}", failure, input(body)),
                status = 400)
        }.single()

        assertTrue(line, line.startsWith(
            "WARN|400|id-7|${HttpMessageNotReadableException::class.java.name}|${UnrecognizedPropertyException::class.java.name}|"))
        assertTrue(line, line.contains("length=${body.length} bytes"))
        assertTrue(line, line.contains("cause=UnrecognizedPropertyException"))
        assertTrue(line, line.contains("path=[1].deviceNickname"))
        assertTrue(line, line.contains("unknownProperty=deviceNickname"))
        assertFalse(line, line.contains("MARKER-VALUE-8c1f"))
    }

    @Test
    fun aValueTheParserQuotesInItsMessageIsNotLogged() {
        val body = """{"known":"MARKER-VALUE-52d0"}"""
        val failure = assertThrows(InvalidFormatException::class.java) { ObjectMapper().readValue(body, Row::class.java) }
        assertTrue("the parser's own message repeats the value", failure.message.orEmpty().contains("MARKER-VALUE-52d0"))

        val line = lines {
            logging.logUnreadableBody("id-8", HttpMessageNotReadableException("JSON parse error: ${failure.message}", failure, input(body)),
                status = 400)
        }.single()

        assertTrue(line, line.contains("cause=InvalidFormatException"))
        assertTrue(line, line.contains("path=known"))
        assertTrue(line, line.contains("unknownProperty=-"))
        assertFalse(line, line.contains("MARKER-VALUE-52d0"))
    }

    @Test
    fun aPropertyNameThatIsNotAFieldNameIsNotRepeated() {
        val long = "n".repeat(65)
        for (name in listOf("participant name MARKER-NAME-77", "line\\nbreak", "quote'x", long)) {
            val body = """{"known":1,"$name":true}"""
            val failure = assertThrows(JsonMappingException::class.java) { ObjectMapper().readValue(body, Row::class.java) }

            val line = lines {
                logging.logUnreadableBody("id-9", HttpMessageNotReadableException("JSON parse error", failure, input(body)), status = 400)
            }.single()

            assertTrue(line, line.contains("path=?,") && line.contains("unknownProperty=?"))
            assertFalse(line, line.contains("MARKER-NAME-77") || line.contains(long))
        }
        assertEquals("a.b_c-9", ExceptionLogging.fieldName("a.b_c-9"))
        assertEquals("n".repeat(64), ExceptionLogging.fieldName("n".repeat(64)))
        assertEquals("?", ExceptionLogging.fieldName(""))
    }

    private fun input(body: String) = object : HttpInputMessage {
        override fun getBody(): InputStream = body.byteInputStream()
        override fun getHeaders() = HttpHeaders()
    }

    private fun unreadableBody(failure: Throwable) = HttpMessageNotReadableException(
        "Unreadable body",
        object : HttpInputMessage {
            override fun getBody(): InputStream = throw failure
            override fun getHeaders() = HttpHeaders()
        },
    )
}
