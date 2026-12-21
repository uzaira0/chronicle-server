package com.openlattice.chronicle.controllers

import com.openlattice.chronicle.util.sqlCause

import com.openlattice.chronicle.configuration.ErrorSanitizationConfig
import com.openlattice.chronicle.util.ClientIpRecord
import com.openlattice.chronicle.util.LogSanitizer
import jakarta.servlet.http.HttpServletRequest
import com.fasterxml.jackson.databind.JsonMappingException
import com.fasterxml.jackson.databind.exc.UnrecognizedPropertyException
import java.sql.SQLException
import org.slf4j.LoggerFactory
import org.slf4j.MDC
import org.slf4j.event.Level
import org.springframework.http.converter.HttpMessageNotReadableException
import org.springframework.web.servlet.NoHandlerFoundException

internal class ExceptionLogging(private val errorSanitizationConfig: ErrorSanitizationConfig) {
    /**
     * Logs an exception with the error ID for correlation.
     */
    fun logExceptionWithId(
        errorId: String,
        req: HttpServletRequest,
        e: Exception,
        // The HTTP status the handler answers with; written to the line's `status` field.
        status: Int,
        // For body-parse exceptions (HttpMessageNotReadableException / JsonMappingException) the
        // exception MESSAGE and stack embed the offending request VALUE — which can be participant
        // content (PHI). Those call sites pass logMessage=false so only the error id + exception
        // CLASS are logged here; the field path / body length is already logged (without the value)
        // by the caller.
        logMessage: Boolean = true,
        // A 4xx answer is the client's mistake, not a server failure: WARN keeps it out of the
        // ERROR stream that operators watch for real faults.
        clientError: Boolean = false,
    ): Unit = withErrorFields(errorId, status, e) {
        val log = logger.atLevel(if (clientError) Level.WARN else Level.ERROR)
        val databaseFailure = e.sqlCause()
        if (databaseFailure != null) {
            logDatabaseException(errorId, databaseFailure, status)
            return@withErrorFields
        }
        // Spring builds NoHandlerFoundException messages from the raw request URI. That URI can
        // contain arbitrary participant content, so never pass this framework-generated message,
        // stack, or URI to an application logger. A one-way route reference retains correlation
        // without assuming an unknown path follows any known route schema.
        if (e is NoHandlerFoundException) {
            log.log(
                "Error ID: {} | Method: {} | URI: unmapped-route | routeRef: {} | Exception: {} | Message: request-derived message omitted",
                errorId,
                sanitizeLogValue(req.method),
                LogSanitizer.stableFingerprint(req.requestURI, prefix = "route"),
                e.javaClass.name,
            )
            return@withErrorFields
        }
        if (!logMessage) {
            log.log(
                "Error ID: {} - {} (message/stack omitted: may contain request content)",
                errorId,
                e.javaClass.simpleName,
            )
            return@withErrorFields
        }
        if (errorSanitizationConfig.logFullErrors) {
            log.log(
                "Error ID: {} | Method: {} | URI: {} | IP: {} | Exception: {} | Message: {}",
                errorId,
                sanitizeLogValue(req.method),
                safeErrorPath(req),
                ClientIpRecord.logReference(req),
                e.javaClass.name,
                errorSanitizationConfig.sanitizeMessage(e.message)
            )
        } else {
            log.log(
                "Error ID: {} - {} - {}",
                errorId,
                e.javaClass.simpleName,
                errorSanitizationConfig.sanitizeMessage(e.message)
            )
        }
    }

    fun logDatabaseException(errorId: String, failure: SQLException, status: Int): Unit =
        withErrorFields(errorId, status, failure) {
            logger.error("Database error [ErrorId: {}] - SQLState: {}, ErrorCode: {}",
                errorId, failure.sqlState, failure.errorCode)
        }

    /**
     * Says why a body could not be read without repeating any of it: the parser's exception class, the names on the
     * JSON path to the failure, and the name of a property the server does not know. Names come from the request,
     * so each is kept only when it looks like a field name ([fieldName]); values, messages and stacks are never
     * written.
     */
    fun logUnreadableBody(errorId: String, e: HttpMessageNotReadableException, status: Int) {
        val bodyLength = try {
            e.httpInputMessage.body.readBytes().size
        } catch (_: Exception) {
            logger.debug("Could not measure unreadable request body length [ErrorId: {}]", errorId)
            -1
        }
        val causes = generateSequence<Throwable>(e) { it.cause }.take(MAX_CAUSES).toList()
        val mapping = causes.filterIsInstance<JsonMappingException>().firstOrNull()
        val unknownProperty = (mapping as? UnrecognizedPropertyException)?.propertyName?.let(::fieldName)
        val path = mapping?.path?.take(MAX_PATH_NAMES)?.joinToString(".") { reference ->
            reference.fieldName?.let(::fieldName) ?: "[${reference.index}]"
        }
        withErrorFields(errorId, status, e, cause = causes.last().takeIf { it !== e }) {
            logger.warn(
                "Unreadable request body [ErrorId: {}], length={} bytes, cause={}, path={}, unknownProperty={} " +
                    "(content not logged)",
                errorId, bodyLength, causes.last().javaClass.simpleName, path ?: "-", unknownProperty ?: "-",
            )
        }
    }

    /**
     * Puts the fields log4j2.xml's JSON line reads from the thread context (`status`, `error_id`, `error_class`,
     * `error_cause`) around [write], then restores what was there, so a line written later in the same request
     * does not repeat them.
     */
    inline fun withErrorFields(
        errorId: String,
        status: Int,
        e: Throwable,
        cause: Throwable? = generateSequence(e) { it.cause }.take(MAX_CAUSES).last().takeIf { it !== e },
        write: () -> Unit,
    ) {
        val fields = mapOf(
            "errorId" to errorId,
            "httpStatus" to status.toString(),
            "errorClass" to e.javaClass.name,
            "errorCause" to cause?.javaClass?.name,
        )
        val before = fields.keys.associateWith(MDC::get)
        fields.forEach { (name, value) -> if (value == null) MDC.remove(name) else MDC.put(name, value) }
        try {
            write()
        } finally {
            before.forEach { (name, value) -> if (value == null) MDC.remove(name) else MDC.put(name, value) }
        }
    }

    companion object {
        /**
         * Sanitizes a value for safe logging (prevents log injection).
         */
        fun sanitizeLogValue(value: String?): String {
            if (value == null) return "null"
            return value
                .replace("\n", "\\n")
                .replace("\r", "\\r")
                .replace("\t", "\\t")
                .take(500)
        }

        fun safeErrorPath(req: HttpServletRequest): String = LogSanitizer.sanitizeRequestPath(req.requestURI)

        const val MAX_CAUSES = 16
        private const val MAX_PATH_NAMES = 16
        private val FIELD_NAME = Regex("[A-Za-z0-9_.-]{1,64}")

        /** [name] when it has the shape of a field name; otherwise a mark that a name was there. */
        fun fieldName(name: String): String = name.takeIf(FIELD_NAME::matches) ?: "?"

        private val logger = LoggerFactory.getLogger(ChronicleServerExceptionHandler::class.java)
    }
}
