package com.openlattice.chronicle.services.upload

import com.fasterxml.jackson.core.JsonProcessingException
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import com.openlattice.chronicle.configuration.JacksonSecurityConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test
import java.time.OffsetDateTime
import java.util.UUID

class WirePayloadValidationTest {
    private val mapper: ObjectMapper = JacksonSecurityConfig().secureObjectMapper()

    @Test
    fun `canonical wire enums retain their exact OpenAPI values`() {
        assertEquals(
            listOf("application", "webDomain", "deviceHour", "categoryHour", "selection"),
            ScreenTimeUsageRowKind.entries.map { it.wire },
        )
    }

    @Test
    fun `rejects unsupported Screen Time enum values during wire decoding`() {
        val record = validScreenTimeRecord()
        listOf("unknownRowKind", "categorySummary", "thresholdEvent").forEach { kind ->
            assertUnknownEnumRejected(record, "rowKind", kind, ScreenTimeUsageRecord::class.java)
        }
    }

    @Test
    fun `a record without a row kind or with a field the bare app never sends is refused`() {
        val missingKind = mapper.valueToTree<ObjectNode>(validScreenTimeRecord()).apply { remove("rowKind") }
        assertThrows(JsonProcessingException::class.java) { mapper.treeToValue(missingKind, ScreenTimeUsageRecord::class.java) }
        listOf("source", "confidence", "thresholdSeconds", "rawSourceLabel").forEach { field ->
            val tree = mapper.valueToTree<ObjectNode>(validScreenTimeRecord()).put(field, "x")
            assertThrows(field, JsonProcessingException::class.java) { mapper.treeToValue(tree, ScreenTimeUsageRecord::class.java) }
        }
    }

    /** The iPhone's selection row (ScreenTimeUsageRecord.selection in chronicle-ios) as it arrives on the wire. */
    @Test
    fun `a Screen Time selection row decodes and passes only in its own shape`() {
        val changed = "2026-06-24T01:07:00Z"
        val selection = mapper.readValue("""
            {"id":"${UUID.randomUUID()}","rowKind":"selection","capturedAt":"2026-06-24T02:00:00Z",
             "observationStart":"$changed","observationEnd":"$changed","timezoneIdentifier":"America/Santiago",
             "durationSeconds":0,"selectedAppCount":3,"selectedCategoryCount":1,"selectedWebDomainCount":0,
             "selectionChangedAt":"$changed"}
        """.trimIndent(), ScreenTimeUsageRecord::class.java)
        assertEquals(ScreenTimeUsageRowKind.SELECTION, selection.rowKind)
        assertTrue(selection.isObservationRangeValid)
        selection.requireLabelsMatchRowKind()
        selection.requireSelectionValues()
        selection.requireDeviceHourValues()
        assertTrue(selection.needsSchemaTwo())
        assertThrows(UploadRowRejectedException::class.java) { selection.requireFitsSchema(1) }
        // Start = end = the change, no duration.
        assertFalse(selection.copy(observationEnd = selection.observationEnd.plusSeconds(1)).isObservationRangeValid)
        assertFalse(selection.copy(durationSeconds = 5).isObservationRangeValid)
        assertFalse(selection.copy(selectionChangedAt = selection.observationStart.minusSeconds(1)).isObservationRangeValid)
        // All four selection values, and no labels.
        listOf(
            selection.copy(selectedAppCount = null),
            selection.copy(selectionChangedAt = null),
            validScreenTimeRecord().copy(selectedAppCount = 1),
            validScreenTimeRecord().copy(selectionChangedAt = selection.selectionChangedAt),
        ).forEach { invalid ->
            assertThrows(invalid.toString(), UploadRowRejectedException::class.java) { invalid.requireSelectionValues() }
        }
        assertThrows(UploadRowRejectedException::class.java) { selection.copy(appName = "Maps").requireLabelsMatchRowKind() }
        assertThrows(UploadRowRejectedException::class.java) { selection.copy(categoryName = "Social").requireLabelsMatchRowKind() }
    }

    @Test
    fun `rejects numeric enum values during production wire decoding`() {
        val tree = mapper.valueToTree<ObjectNode>(validScreenTimeRecord())
        tree.put("rowKind", 0)
        assertThrows(JsonProcessingException::class.java) {
            mapper.treeToValue(tree, ScreenTimeUsageRecord::class.java)
        }
    }

    private fun <T : Any> assertUnknownEnumRejected(
        value: T,
        field: String,
        unsupportedValue: String,
        valueClass: Class<T>,
    ) {
        val tree = mapper.valueToTree<ObjectNode>(value)
        tree.put(field, unsupportedValue)
        assertThrows(JsonProcessingException::class.java) {
            mapper.treeToValue(tree, valueClass)
        }
    }

    private fun validScreenTimeRecord(): ScreenTimeUsageRecord {
        val capturedAt = OffsetDateTime.parse("2026-07-01T12:00:00Z")
        return ScreenTimeUsageRecord(
            id = UUID.fromString("00000000-0000-4000-8000-000000000301"),
            rowKind = ScreenTimeUsageRowKind.application,
            capturedAt = capturedAt,
            observationStart = capturedAt.minusMinutes(5),
            observationEnd = capturedAt,
            timezoneIdentifier = "UTC",
            appName = "Maps",
            durationSeconds = 300,
        )
    }
}
