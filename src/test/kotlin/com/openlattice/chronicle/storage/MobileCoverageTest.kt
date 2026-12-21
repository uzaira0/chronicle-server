package com.openlattice.chronicle.storage

import com.openlattice.chronicle.controllers.MobileCoverageAdvice
import com.openlattice.chronicle.controllers.MobileReminderController
import com.openlattice.chronicle.controllers.StudyV4Controller
import com.openlattice.chronicle.services.studies.CollectionUploadRequest
import com.openlattice.chronicle.services.upload.AndroidRowReceipt
import com.openlattice.chronicle.services.upload.IngestRow
import com.zaxxer.hikari.HikariDataSource
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.Mockito
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.springframework.core.MethodParameter
import org.springframework.http.MediaType
import org.springframework.http.converter.StringHttpMessageConverter
import org.springframework.http.server.ServletServerHttpRequest
import org.springframework.http.server.ServletServerHttpResponse
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.context.request.RequestContextHolder
import org.springframework.web.servlet.mvc.method.RequestMappingInfo
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping
import org.springframework.web.context.request.ServletRequestAttributes
import org.springframework.web.server.ResponseStatusException
import java.sql.Connection
import java.sql.ResultSet
import java.sql.SQLException
import java.sql.Statement
import java.time.OffsetDateTime
import java.util.UUID

class MobileCoverageTest {
    private val mapping = RequestMappingHandlerMapping()
    private val request = MockHttpServletRequest()
    private val connection = mock<Connection>()
    private val pool = mock<HikariDataSource>()
    private val statement = mock<Statement>()
    private val available = mock<ResultSet>()
    private val marks = mock<ResultSet>()

    @Before
    fun bind() {
        RequestContextHolder.setRequestAttributes(ServletRequestAttributes(request))
        whenever(connection.createStatement()).thenReturn(statement)
        whenever(statement.executeQuery(any())).thenReturn(available, marks)
        whenever(available.next()).thenReturn(true)
        whenever(available.getBoolean(1)).thenReturn(true)
        whenever(marks.next()).thenReturn(true)
        whenever(marks.getString("current_lsn")).thenReturn("0/123ABC")
        whenever(marks.getString("system_identifier")).thenReturn("7890123456789012345")
        whenever(marks.getString("timeline")).thenReturn("12")
        whenever(marks.getString("backed_up_through")).thenReturn("0/101")
    }

    @After
    fun clear() = RequestContextHolder.resetRequestAttributes()

    private fun headers(
        status: Int = 200, upload: Boolean = true, route: String = "uploadScreenTimeDataV4",
    ): MockHttpServletResponse {
        val response = MockHttpServletResponse()
        response.status = status
        val output = ServletServerHttpResponse(response)
        val method = if (upload) {
            StudyV4Controller::class.java.declaredMethods.single { it.name == route }
        } else {
            MobileReminderController::class.java.declaredMethods.single { it.name == "getParticipationStatus" }
        }
        val parameter = MethodParameter(method, -1)
        val advice = MobileCoverageAdvice(mapping)
        assertTrue(advice.supports(parameter, StringHttpMessageConverter::class.java))
        assertEquals(3, advice.beforeBodyWrite(3, parameter, MediaType.APPLICATION_JSON,
            StringHttpMessageConverter::class.java, ServletServerHttpRequest(request), output))
        output.flush()
        return response
    }

    @Test
    fun onlyTheCommitOwnerSuppliesTheAcceptanceMark() {
        PinnedPlatformConnection.committing(pool, connection) {
            MobileCoverage.afterUpload(pool)
            assertNull(request.getAttribute(MobileCoverage.attribute))
        }
        Mockito.inOrder(connection).apply {
            verify(connection).commit()
            verify(connection).createStatement()
        }
        verify(pool, never()).connection
        val response = headers()
        assertEquals("0/123ABC", response.getHeader("X-Chronicle-Accepted-LSN"))
        assertEquals("7890123456789012345", response.getHeader("X-Chronicle-System-ID"))
        assertEquals("12", response.getHeader("X-Chronicle-Timeline"))
        assertEquals("0/101", response.getHeader("X-Chronicle-Backed-Up-Through"))
        assertEquals(if (System.getenv("CHRONICLE_PHONE_HOLD") == "accepted") "accepted" else "covered",
            response.getHeader("X-Chronicle-Phone-Hold"))
        assertTrue(headers(503).headerNames.isEmpty())
    }

    @Test
    fun dedicatedRowsRequireOptInAndCommittedCoverage() {
        val advice = MobileCoverageAdvice(mapping)
        val method = StudyV4Controller::class.java.declaredMethods.single { it.name == "uploadConnectivityStateEventsV4" }
        fun response(count: Int) = advice.beforeBodyWrite(count, MethodParameter(method, -1), MediaType.APPLICATION_JSON,
            StringHttpMessageConverter::class.java, ServletServerHttpRequest(request),
            ServletServerHttpResponse(MockHttpServletResponse()))
        val upload = CollectionUploadRequest(UUID.randomUUID(), "fixture", UUID.randomUUID(), 7, 1)
        val ids = listOf("opaque-1", "opaque-2")
        val rows = ids.map { IngestRow(it, OffsetDateTime.parse("2026-01-01T00:00:00Z")) }
        AndroidRowReceipt.stage(13, rows, upload)
        assertEquals(2, response(2))
        request.addHeader("X-Chronicle-Row-Receipt", "1")
        PinnedPlatformConnection.committing(pool, connection) {
            MobileCoverage.afterUpload(pool)
            AndroidRowReceipt.stage(13, rows, upload)
            assertThrows(ResponseStatusException::class.java) { response(2) }
        }
        assertEquals(AndroidRowReceipt(ids, 7), response(2))
        assertThrows(ResponseStatusException::class.java) { response(1) }
        headers(route = "uploadScreenTimeDataV4")
        request.removeAttribute(AndroidRowReceipt.attribute)
        assertThrows(ResponseStatusException::class.java) { response(2) }
    }

    @Test
    fun operationalRoutesPublishTheCommittedMark() {
        PinnedPlatformConnection.committing(pool, connection) { MobileCoverage.afterUpload(pool) }
        listOf("reportCollectionAcknowledgmentV4", "reportCollectionAcknowledgmentIosV4",
            "reportAndroidSensorAvailabilityV4", "uploadDiagnosticsV4", "uploadAndroidReleaseDiagnosticsV4",
            "uploadIosDiagnosticsV4", "uploadAndroidSensorBurstsV4").forEach { name ->
            assertEquals(name, "0/123ABC", headers(route = name).getHeader("X-Chronicle-Accepted-LSN"))
        }
    }

    @Test
    fun protobufRequiresStorageAndTheRegisteredRouteAndAppearsOnlyOnStatus() {
        val name = "X-Chronicle-Sensor-Upload"
        whenever(available.getBoolean(2)).thenReturn(true)
        MobileCoverage.capture(connection, upload = false)
        assertNull(headers(upload = false).getHeader(name))
        val method = StudyV4Controller::class.java.declaredMethods.single { it.name == "uploadAndroidSensorBurstsV4" }
        val annotation = method.getAnnotation(PostMapping::class.java)
        val route = RequestMappingInfo.paths(*annotation.path).consumes(*annotation.consumes).build()
        mapping.registerMapping(route, StudyV4Controller(), method)
        assertEquals("protobuf", headers(upload = false).getHeader(name))
        assertNull(headers().getHeader(name))
        request.removeAttribute(MobileCoverage.attribute)
        whenever(statement.executeQuery(any())).thenReturn(available, marks)
        whenever(available.getBoolean(2)).thenReturn(false)
        MobileCoverage.capture(connection, upload = false)
        assertNull(headers(upload = false).getHeader(name))
    }

    @Test
    fun failedCommitCannotPublish() {
        whenever(connection.commit()).thenThrow(SQLException())
        assertThrows(SQLException::class.java) {
            PinnedPlatformConnection.committing(pool, connection) { MobileCoverage.afterUpload(pool) }
        }
        verify(connection, never()).createStatement()
        assertTrue(headers().headerNames.isEmpty())
    }

    @Test
    fun statusDoesNotAcceptOrInventCoverage() {
        whenever(marks.getString("backed_up_through")).thenReturn(null)
        MobileCoverage.capture(connection, upload = false)
        val response = headers(upload = false)
        assertNull(response.getHeader("X-Chronicle-Accepted-LSN"))
        assertNull(response.getHeader("X-Chronicle-Backed-Up-Through"))
        assertEquals("12", response.getHeader("X-Chronicle-Timeline"))
    }

    @Test
    fun statusPublishesCoverageWithoutAcceptance() {
        MobileCoverage.capture(connection, upload = false)
        val response = headers(upload = false)
        assertEquals("0/101", response.getHeader("X-Chronicle-Backed-Up-Through"))
        assertNull(response.getHeader("X-Chronicle-Accepted-LSN"))
    }

    @Test
    fun unavailableCoverageCannotAuthorizeRelease() {
        whenever(connection.createStatement()).thenThrow(SQLException())
        MobileCoverage.capture(connection, upload = true)
        assertTrue(headers().headerNames.isEmpty())
    }

    @Test
    fun legacyInstallationKeepsItsReceiptWithoutCoverage() {
        whenever(available.getBoolean(1)).thenReturn(false)
        MobileCoverage.capture(connection, upload = true)
        verify(statement, times(1)).executeQuery(any())
        assertTrue(headers().headerNames.isEmpty())
    }
}
