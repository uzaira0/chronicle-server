package com.openlattice.chronicle.controllers

import com.openlattice.chronicle.data.FileType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.springframework.context.i18n.LocaleContextHolder
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException
import java.time.OffsetDateTime
import java.util.Locale

class SynchronousExportLimitsTest {
    private val start = OffsetDateTime.parse("2026-07-01T00:00:00Z")
    private val end = start.plusDays(400)

    @Test
    fun `invalid schema version uses the request language`() {
        val previous = LocaleContextHolder.getLocaleContext()
        val messages = mapOf(
            Locale.ENGLISH to "schemaVersion must be 1, or 2 for JSON exports.",
            Locale.forLanguageTag("es") to "schemaVersion debe ser 1, o 2 para las exportaciones en JSON.",
        )
        try {
            messages.forEach { (locale, message) ->
                LocaleContextHolder.setLocale(locale)
                val error = assertThrows(ResponseStatusException::class.java) {
                    SynchronousExportLimits.usesTypedProjection(2, FileType.csv)
                }
                assertEquals(HttpStatus.BAD_REQUEST, error.statusCode)
                assertEquals(message, error.reason)
            }
        } finally {
            LocaleContextHolder.setLocaleContext(previous)
        }
    }

    @Test
    fun `accepts a 400 day synchronous export`() {
        val result = SynchronousExportLimits.validate(setOf("participant-1"), start, end)
        assertEquals(start, result.start)
        assertEquals(end, result.end)
    }

    @Test
    fun `accepts independently omitted bounds`() {
        for ((lower, upper) in listOf(null to null, start to null, null to end)) {
            val result = SynchronousExportLimits.validate(setOf("participant-1"), lower, upper)
            assertEquals(lower ?: OffsetDateTime.MIN, result.start)
            assertEquals(upper ?: OffsetDateTime.MAX, result.end)
        }
    }

    @Test
    fun `rejects nonpositive ranges`() {
        listOf(
            { SynchronousExportLimits.validate(setOf("participant-1"), start, start) },
            { SynchronousExportLimits.validate(setOf("participant-1"), start, start.minusDays(1)) },
        ).forEach { action ->
            val error = assertThrows(ResponseStatusException::class.java) { action() }
            assertEquals(HttpStatus.BAD_REQUEST, error.statusCode)
        }
    }

    @Test
    fun `rejects an empty participant set but never a large one`() {
        val error = assertThrows(ResponseStatusException::class.java) {
            SynchronousExportLimits.validate(emptySet(), start, start.plusDays(1))
        }
        assertEquals(HttpStatus.BAD_REQUEST, error.statusCode)
        val everyone = (1..10_000).map { "p-$it" }.toSet()
        assertEquals(start, SynchronousExportLimits.validate(everyone, start, start.plusDays(1)).start)
    }
}
