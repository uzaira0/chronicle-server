package com.openlattice.chronicle.filters

import com.fasterxml.jackson.databind.ObjectMapper
import com.openlattice.chronicle.ScopedLogCapture
import com.openlattice.chronicle.apikey.ApiKeyScope
import com.openlattice.chronicle.generated.ChronicleHeaders
import com.openlattice.chronicle.generated.UploadLimits
import com.openlattice.chronicle.services.upload.UploadRefusalRecorder
import com.openlattice.chronicle.services.upload.UploadRefusalRecorder.Device
import jakarta.servlet.FilterChain
import jakarta.servlet.ServletInputStream
import java.util.UUID
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoMoreInteractions
import org.slf4j.MDC
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.security.core.context.SecurityContextHolder

class MinServerReleaseFilterTest {
    private val refusals = mock<UploadRefusalRecorder>()
    private val study = UUID.randomUUID()
    private val randomDeviceId = UUID.randomUUID()
    private val device = Device(study, "participant-1", randomDeviceId)
    private val participantRoutes = "/chronicle/v4/study/$study/participant/participant-1"

    @After
    fun clear() = SecurityContextHolder.clearContext()

    private fun authenticate(
        participant: String? = device.participantId,
        randomDeviceId: UUID? = this.randomDeviceId,
        restriction: ApiKeyAuthenticationToken.Restriction? = null,
    ) {
        SecurityContextHolder.getContext().authentication = ApiKeyAuthenticationToken(
            "apikey:fixture", UUID.randomUUID(), study, participant, randomDeviceId, ApiKeyScope.WRITE, emptyList(),
            restriction = restriction,
        )
    }

    /** A request whose body cannot be read: the refusal must not need it. */
    private fun request(path: String, minRelease: String? = null, appBuild: String? = "android/107", method: String = "POST") =
        object : MockHttpServletRequest(method, path) {
            override fun getInputStream(): ServletInputStream = throw AssertionError("the request body was read")
        }.apply {
            minRelease?.let { addHeader(ChronicleHeaders.MIN_SERVER_RELEASE_HEADER, it) }
            appBuild?.let { addHeader(ChronicleHeaders.APP_BUILD_HEADER, it) }
        }

    private class Outcome(val response: MockHttpServletResponse, val reachedController: Boolean)

    private fun filter(
        request: MockHttpServletRequest,
        release: String? = "2026.12.4",
        controller: (MockHttpServletRequest, MockHttpServletResponse) -> Unit = { _, _ -> },
    ): Outcome {
        val response = MockHttpServletResponse()
        var reached = false
        MinServerReleaseFilter(release, refusals).doFilter(request, response, FilterChain { _, _ ->
            reached = true
            controller(request, response)
        })
        return Outcome(response, reached)
    }

    @Test
    fun anAppThatNeedsANewerReleaseIsRefusedBeforeItsBodyIsRead() {
        authenticate()
        ScopedLogCapture(MinServerReleaseFilter::class.java, pattern = "%p|%X{httpStatus}|%X{errorId}|%X{errorClass}|%m").use { log ->
            val outcome = filter(request("$participantRoutes/android", minRelease = "2026.12.5"))

            assertFalse(outcome.reachedController)
            assertEquals(400, outcome.response.status)
            val error = ObjectMapper().readTree(outcome.response.contentAsByteArray)
            assertEquals(UploadLimits.SERVER_UPDATE_REQUIRED_CODE, error.path("code").asText())
            assertEquals(UploadLimits.SERVER_UPDATE_REQUIRED_TYPE, error.path("type").asText())
            assertEquals(400, error.path("status").asInt())
            val errorId = error.path("errorId").asText()
            assertTrue(errorId.isNotBlank())
            verify(refusals).serverUpdateRequired(device, "android/107", "2026.12.5", "2026.12.4")
            verifyNoMoreInteractions(refusals)
            val line = log.messages.single()
            assertTrue(line, line.startsWith("WARN|400|$errorId|${UploadLimits.SERVER_UPDATE_REQUIRED_CODE}|"))
            assertTrue(line, line.contains("android/107") && line.contains("2026.12.5") && line.contains("2026.12.4"))
        }
        assertNull(MDC.get("errorId"))
        assertNull(MDC.get("httpStatus"))
        assertNull(MDC.get("errorClass"))
    }

    @Test
    fun aRequestWithoutADeviceKeyIsRefusedAndNamesNoDevice() {
        val outcome = filter(request("/chronicle/v4/study/$study/participant/participant-1/enroll", minRelease = "v2026.12.5"))

        assertFalse(outcome.reachedController)
        assertEquals(400, outcome.response.status)
        verify(refusals).serverUpdateRequired(null, "android/107", "v2026.12.5", "2026.12.4")
    }

    @Test
    fun aReleaseThisServerCanServePassesAndResolvesTheRecord() {
        authenticate()
        for (served in listOf("2026.12.4", "v2026.12.4", "2026.12.3", "2026.12.4-rc.1", "2026.12.4+build.2")) {
            val outcome = filter(request("$participantRoutes/status", minRelease = served, method = "GET"))
            assertTrue(served, outcome.reachedController)
            assertEquals(served, 200, outcome.response.status)
        }
        verify(refusals, org.mockito.kotlin.times(5)).serverCanServe(device)
        verify(refusals, never()).serverUpdateRequired(anyOrNull(), anyOrNull(), any(), any())
    }

    @Test
    fun aNameThatIsNotAReleaseNameOnEitherSideRefusesNothing() {
        authenticate()
        for (name in listOf(null, "", "development", "2026.12", "2026.12.4.1", "newest", "9".repeat(80))) {
            assertTrue("header $name", filter(request("$participantRoutes/status", minRelease = name, method = "GET")).reachedController)
        }
        for (own in listOf(null, "", "development", "2026.12", "has space")) {
            assertTrue("server $own",
                filter(request("$participantRoutes/status", minRelease = "9999.1.1", method = "GET"), release = own).reachedController)
        }
        // A header that is not a release name says nothing about the device. A release name this server cannot
        // compare with its own was served, so the device is not waiting for an update.
        verify(refusals, times(5)).serverCanServe(device)
        verifyNoMoreInteractions(refusals)
    }

    @Test
    fun aWholeRequest400OnAnUploadRouteIsRecordedWithItsRouteCodeAndErrorId() {
        authenticate()
        val outcome = filter(request("$participantRoutes/android/device-settings")) { request, response ->
            RefusedRequest.mark(request, "error-id-1", UploadRefusalRecorder.BODY_UNREADABLE)
            response.status = 400
        }

        assertTrue(outcome.reachedController)
        verify(refusals).uploadRefused(device, "android/device-settings", UploadRefusalRecorder.BODY_UNREADABLE, "error-id-1", "android/107")
        verifyNoMoreInteractions(refusals)
    }

    @Test
    fun a400WithoutACodeIsRecordedAsABadRequestAndABadBuildHeaderIsDropped() {
        authenticate()
        filter(request("$participantRoutes/ios/screen-time", appBuild = "ios/12; participant=secret")) { _, response ->
            response.status = 400
        }

        verify(refusals).uploadRefused(device, "ios/screen-time", UploadRefusalRecorder.BAD_REQUEST, null, null)
    }

    @Test
    fun aRowDefectIsThePhonesToReportAndIsNotRecorded() {
        authenticate()
        filter(request("$participantRoutes/android")) { request, response ->
            RefusedRequest.mark(request, "error-id-2", UploadLimits.UPLOAD_ROW_REJECTED_CODE)
            response.status = 400
        }

        verifyNoMoreInteractions(refusals)
    }

    @Test
    fun anAcceptedUploadResolvesWhatWasRecordedForItsRoute() {
        authenticate()
        filter(request("$participantRoutes/android", minRelease = "2026.12.4")) { _, response -> response.status = 200 }

        verify(refusals).serverCanServe(device)
        verify(refusals).uploadAccepted(device, "android")
        verifyNoMoreInteractions(refusals)
    }

    @Test
    fun onlyDataUploadsOfALiveDeviceKeyAreRecorded() {
        authenticate()
        // Not uploads: a status poll, a consent acknowledgment, and another method on an upload path.
        filter(request("$participantRoutes/status", method = "GET")) { _, response -> response.status = 400 }
        filter(request("$participantRoutes/android/collection-ack")) { _, response -> response.status = 400 }
        filter(request("$participantRoutes/android", method = "PUT")) { _, response -> response.status = 400 }
        // Other answers on an upload route.
        for (status in listOf(401, 403, 409, 413, 429, 500, 503)) {
            filter(request("$participantRoutes/android")) { _, response -> response.status = status }
        }
        // Keys that are not a device's live key.
        authenticate(participant = null)
        filter(request("$participantRoutes/android")) { _, response -> response.status = 400 }
        authenticate(randomDeviceId = null)
        filter(request("$participantRoutes/android")) { _, response -> response.status = 400 }
        authenticate(restriction = ApiKeyAuthenticationToken.Restriction.Erased)
        filter(request("$participantRoutes/android")) { _, response -> response.status = 400 }
        SecurityContextHolder.clearContext()
        filter(request("$participantRoutes/android")) { _, response -> response.status = 400 }

        verifyNoMoreInteractions(refusals)
    }
}
