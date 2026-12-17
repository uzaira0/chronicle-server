package com.openlattice.chronicle.configuration

import com.geekbeast.mappers.mappers.ObjectMappers
import com.openlattice.chronicle.auditing.AuditingManager
import com.openlattice.chronicle.controllers.ChronicleServerExceptionHandler
import com.openlattice.chronicle.controllers.StudyController
import com.openlattice.chronicle.controllers.StudyV4Controller
import com.openlattice.chronicle.generated.UploadLimits
import jakarta.servlet.Filter
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletRequestWrapper
import java.io.ByteArrayOutputStream
import java.util.zip.DeflaterOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.mockito.Mockito.mock
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.mock.web.MockServletContext
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.setup.DefaultMockMvcBuilder
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext
import org.springframework.web.servlet.config.annotation.EnableWebMvc

class UploadBodyLimitTest {
    private fun assertUploadOverflow(response: MockHttpServletResponse) {
        assertEquals(413, response.status)
        val json = ObjectMappers.getJsonMapper().readTree(response.contentAsByteArray)
        assertEquals(413, json.required("status").intValue())
        assertEquals("tag:chronicle.internal,2026:REQUEST_TOO_LARGE", json.required("type").textValue())
        assertEquals("Request body too large", json.required("message").textValue())
        assertEquals(3, json.size())
    }

    @Test fun onlyServerSizeRefusalsOnMobileUploadRoutesAreTyped() {
        val filter = SecurityHardeningConfig().requestSizeLimitFilter()
        fun request(path: String, method: String = "POST", oversized: Boolean = true): MockHttpServletResponse {
            val request = object : MockHttpServletRequest(method, "/chronicle/v4/study/test/participant/test/$path") {
                override fun getContentLengthLong(): Long = if (oversized) UploadLimits.MAX_REQUEST_SIZE_BYTES + 1 else 0
            }
            val response = MockHttpServletResponse()
            filter.doFilter(request, response) { _, res -> (res as MockHttpServletResponse).sendError(413) }
            return response
        }
        for (path in listOf("android", "android/sensors/receipt", "android/release-diagnostics", "ios/upload-diagnostics",
            "ios/screen-time", "ios/collection-ack")) assertUploadOverflow(request(path))
        for (response in listOf(request("enroll"), request("ios/unknown"), request("android", "GET"),
            request("android", oversized = false))) {
            assertEquals(413, response.status)
            assertEquals(0, response.contentAsByteArray.size)
        }
    }

    @Test fun mvcConversionReturns413ForStreamingMobileUploadOverflow() {
        AnnotationConfigApplicationContext(SecurityHardeningConfig::class.java, ParameterPollutionConfig::class.java).use { context ->
            context.beanFactory.registerSingleton("studyController", mock(StudyController::class.java))
            val streaming = Filter { request, response, chain ->
                chain.doFilter(object : HttpServletRequestWrapper(request as HttpServletRequest) {
                    override fun getContentLengthLong(): Long = -1
                    override fun getContentLength(): Int = -1
                }, response)
            }
            val hardening = context.getBean(SecurityHardeningConfig::class.java)
            AnnotationConfigWebApplicationContext().use { child ->
                child.parent = context
                child.servletContext = MockServletContext()
                child.register(UploadLimitMvcFixture::class.java)
                child.refresh()
                val mvc = MockMvcBuilders.webAppContextSetup(child)
                    .addFilters<DefaultMockMvcBuilder>(streaming, hardening.requestSizeLimitFilter()).build()
                assertMvcUploadBoundary(mvc)
            }
        }
    }

    private fun assertMvcUploadBoundary(mvc: MockMvc) {
        for (protocol in listOf("HTTP/1.1", "HTTP/2")) for (extra in 0..1) {
            val bytes = ByteArray(UploadLimits.MAX_REQUEST_SIZE_BYTES.toInt() + extra) { ' '.code.toByte() }
            bytes[bytes.size - 2] = '['.code.toByte()
            bytes[bytes.size - 1] = ']'.code.toByte()
            val response = mvc.perform(post("/chronicle/v4/study/11111111-1111-1111-1111-111111111111/participant/test/android/battery")
                .contextPath("/chronicle").header(MobileApiRequestFilter.RANDOM_DEVICE_ID_HEADER, "test")
                .contentType(MediaType.APPLICATION_JSON).content(bytes)
                .with { it.protocol = protocol; it }).andReturn().response
            assertEquals("protocol=$protocol extra=$extra",
                if (extra == 0) HttpStatus.OK.value() else HttpStatus.CONTENT_TOO_LARGE.value(), response.status)
            if (extra > 0) assertUploadOverflow(response)
        }
    }

    @Test fun committedResponsePropagatesOverflowWithoutSendingAnotherError() {
        val request = object : MockHttpServletRequest("POST", "/upload") {
            override fun getContentLengthLong(): Long = -1
        }
        request.setContent(ByteArray(UploadLimits.MAX_REQUEST_SIZE_BYTES.toInt() + 1))
        val response = MockHttpServletResponse()
        assertThrows(RequestBodyTooLargeException::class.java) {
            SecurityHardeningConfig().requestSizeLimitFilter().doFilter(request, response) { req, res ->
                res.flushBuffer()
                req.inputStream.readBytes()
            }
        }
        assertEquals(HttpStatus.OK.value(), response.status)
    }

    @Test fun wireBoundaryIncludesExactLimitForDeclaredAndStreamingBodies() {
        for (contentType in listOf(null, "application/json"))
            for (streaming in listOf(false, true)) for (extra in 0..1) {
                assertWireBodyBoundary(contentType, streaming, extra)
            }
    }

    private fun assertWireBodyBoundary(contentType: String?, streaming: Boolean, extra: Int) {
        val body = ByteArray(UploadLimits.MAX_REQUEST_SIZE_BYTES.toInt() + extra)
        val request = object : MockHttpServletRequest("POST", "/chronicle/v4/study/test/participant/test/ios/battery") {
            override fun getContentLengthLong(): Long = if (streaming) -1 else body.size.toLong()
        }
        request.contentType = contentType
        request.setContent(body)
        val response = MockHttpServletResponse()
        SecurityHardeningConfig().requestSizeLimitFilter().doFilter(request, response) { req, res ->
            req.inputStream.readBytes()
            (res as MockHttpServletResponse).status = 204
        }
        assertEquals("contentType=$contentType streaming=$streaming extra=$extra",
            if (extra == 0) HttpStatus.NO_CONTENT.value() else HttpStatus.CONTENT_TOO_LARGE.value(), response.status)
        if (extra > 0) assertUploadOverflow(response)
    }

    @Test fun decodedBoundaryIncludesExactLimit() {
        val filter = uploadSizeFilters().last()
        for (extra in 0..1) {
            val bytes = ByteArray(UploadLimits.MAX_REQUEST_SIZE_BYTES.toInt() + extra)
            val compressed = ByteArrayOutputStream().also { output ->
                DeflaterOutputStream(output).use { it.write(bytes) }
            }.toByteArray()
            val request = MockHttpServletRequest("POST", "/chronicle/v4/study/test/participant/test/android")
            request.addHeader("Content-Encoding", "deflate")
            request.setContent(compressed)
            val response = MockHttpServletResponse()
            filter.doFilter(request, response) { req, res ->
                assertEquals(bytes.size, req.inputStream.readBytes().size)
                (res as MockHttpServletResponse).status = 204
            }
            assertEquals(if (extra == 0) HttpStatus.NO_CONTENT.value() else HttpStatus.CONTENT_TOO_LARGE.value(), response.status)
            if (extra > 0) assertUploadOverflow(response)
        }
    }

}

internal fun uploadSizeFilters(): List<Filter> =
    listOf(SecurityHardeningConfig().requestSizeLimitFilter(), MobileApiRequestFilter())

/** Parent hardening advice and child controller advice mirror ChronicleServerMvcPod discovery. */
@Configuration(proxyBeanMethods = false)
@EnableWebMvc
internal class UploadLimitMvcFixture {
    @Bean fun controller() = StudyV4Controller()
    @Bean fun exceptionHandler() = ChronicleServerExceptionHandler(mock(AuditingManager::class.java), ErrorSanitizationConfig())
}
