package com.openlattice.chronicle.controllers

import com.fasterxml.jackson.databind.node.ObjectNode
import com.geekbeast.mappers.mappers.ObjectMappers
import com.openlattice.chronicle.services.enrollment.EnrollmentService
import com.openlattice.chronicle.sources.AndroidDevice
import java.util.UUID
import org.junit.Assert.assertEquals

internal object StudyDeviceGolden {
    const val PARTICIPANT = "device-participant"

    fun register(enrollment: EnrollmentService, study: UUID) {
        val id = UUID.fromString("11111111-1111-4111-8111-111111111111")
        val device = AndroidDevice(
            device = "fixture", model = "fixture-device", codename = "test", brand = "fixture",
            osVersion = "14", sdkVersion = "34", product = "fixture",
            additionalInfo = mapOf("variant" to "sample"), fcmRegistrationToken = "excluded-from-storage"
        )
        assertEquals(id, enrollment.registerDevice(study, PARTICIPANT, id, device))
    }

    fun assertMatches(devices: Map<String, List<Map<String, Any>>>, iosId: UUID? = null) {
        val mapper = ObjectMappers.getJsonMapper()
        val file = if (iosId == null) "backend-study-devices" else "backend-ios-study-devices"
        val expected = checkNotNull(javaClass.getResourceAsStream("/web-golden/$file.json")).use {
            mapper.readTree(it) as ObjectNode
        }
        expected.remove("_comment")
        if (iosId != null) (expected.path(PARTICIPANT).single() as ObjectNode).put("randomDeviceId", iosId.toString())
        assertEquals(expected, mapper.readTree(mapper.writeValueAsBytes(devices)))
    }
}
