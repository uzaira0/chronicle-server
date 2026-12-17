package com.openlattice.chronicle.controllers

import com.geekbeast.controllers.exceptions.ForbiddenException
import com.openlattice.chronicle.data.FileType
import com.openlattice.chronicle.services.download.SensorParquetUnavailable
import com.openlattice.chronicle.study.ParticipantDataType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import org.springframework.http.HttpStatus
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.web.server.ResponseStatusException
import java.io.OutputStream
import java.util.UUID

internal class SensorParquetControllerTest : StudyControllerFixture() {
    private val study = UUID.randomUUID()
    private val request = SynchronousExportRequest(
        ParticipantDataType.AndroidSensor, setOf("fixture"), responseType = FileType.parquet,
        sensorTypes = setOf("light"), fileName = "sensors",
    )

    @Test fun deniedStudyAndUnsupportedDataDoNotOpenTheCursor() {
        val response = MockHttpServletResponse()
        whenever(authorizationManager.checkIfHasPermissions(any(), any(), any())).thenReturn(false, true)
        assertThrows(ForbiddenException::class.java) { controller.postParticipantsData(study, request, response) }
        val refused = assertThrows(ResponseStatusException::class.java) {
            controller.getParticipantsData(study, request.copy(dataType = ParticipantDataType.AndroidBattery), response)
        }
        assertEquals(HttpStatus.NOT_ACCEPTABLE, refused.statusCode)
        verifyNoInteractions(downloadService)
    }

    @Test fun legacyLayoutIsRefusedBeforeOpeningTheResponse() {
        val response = MockHttpServletResponse()
        whenever(authorizationManager.checkIfHasPermissions(any(), any(), any())).thenReturn(true)
        doAnswer { throw SensorParquetUnavailable() }
            .whenever(downloadService).downloadSensorParquet(any(), any(), any(), any(), any(), any())
        val refused = assertThrows(ResponseStatusException::class.java) {
            controller.getParticipantsData(study, request, response)
        }
        assertEquals(HttpStatus.NOT_ACCEPTABLE, refused.statusCode)
        assertNull(response.getHeader("Content-Disposition"))
        assertEquals(0, audit.events.size)
    }

    @Test fun writesOnlyTheBinaryResponseWithAnAuditEntry() {
        val response = MockHttpServletResponse()
        whenever(authorizationManager.checkIfHasPermissions(any(), any(), any())).thenReturn(true)
        doAnswer {
            it.getArgument<() -> OutputStream>(5).invoke().write("PAR1".toByteArray())
        }.whenever(downloadService).downloadSensorParquet(
            eq(study), eq(request.participantId), any(), any(), eq(request.sensorTypes), any(),
        )
        assertNull(controller.postParticipantsData(study, request, response))
        assertEquals("PAR1", response.contentAsString)
        assertEquals("application/vnd.apache.parquet", response.contentType)
        assertEquals("attachment; filename=\"sensors.parquet\"", response.getHeader("Content-Disposition"))
        assertEquals(1, audit.events.size)
    }
}
