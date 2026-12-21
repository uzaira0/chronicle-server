package com.openlattice.chronicle.controllers

import com.openlattice.chronicle.i18n.Messages
import com.openlattice.chronicle.services.upload.AndroidRowReceipt
import com.openlattice.chronicle.storage.MobileCoverage
import com.openlattice.chronicle.storage.SensorBurstCodec
import jakarta.servlet.http.HttpServletRequest
import org.springframework.core.MethodParameter
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.converter.HttpMessageConverter
import org.springframework.http.server.ServerHttpRequest
import org.springframework.http.server.ServerHttpResponse
import org.springframework.http.server.ServletServerHttpRequest
import org.springframework.http.server.ServletServerHttpResponse
import org.springframework.web.bind.annotation.RestControllerAdvice
import org.springframework.web.server.ResponseStatusException
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyAdvice

@RestControllerAdvice(assignableTypes = [StudyV4Controller::class, MobileReminderController::class])
public class MobileCoverageAdvice(mapping: RequestMappingHandlerMapping) : ResponseBodyAdvice<Any> {
    private val sensorUpload by lazy {
        mapping.handlerMethods.any { (route, handler) ->
            handler.method.name == "uploadAndroidSensorBurstsV4" &&
                StudyV4Controller::class.java.isAssignableFrom(handler.beanType) &&
                route.consumesCondition.consumableMediaTypes.any { it.toString() == "application/x-protobuf" }
        } && try {
            SensorBurstCodec.compress(longArrayOf(0L), listOf(intArrayOf(0)), intArrayOf(0)).payload.isNotEmpty()
        } catch (_: LinkageError) {
            false
        } catch (_: IllegalStateException) {
            false
        }
    }

    private val phoneHold = if (System.getenv("CHRONICLE_PHONE_HOLD") == "accepted") "accepted" else "covered"

    override fun supports(returnType: MethodParameter, converterType: Class<out HttpMessageConverter<*>>): Boolean =
        returnType.method?.name?.let {
            it.startsWith("upload") || it.startsWith("reportCollectionAcknowledgment") ||
                it == "reportAndroidSensorAvailabilityV4" || it == "getParticipationStatus"
        } == true

    override fun beforeBodyWrite(
        body: Any?, returnType: MethodParameter, selectedContentType: MediaType,
        selectedConverterType: Class<out HttpMessageConverter<*>>, request: ServerHttpRequest, response: ServerHttpResponse,
    ): Any? {
        if (response !is ServletServerHttpResponse || response.servletResponse.status != 200) return body
        val http = (request as? ServletServerHttpRequest)?.servletRequest ?: return body
        val mark = http.getAttribute(MobileCoverage.attribute) as? MobileCoverage
        val result = rowReceiptOrBody(body, returnType, http, mark)
        if (mark == null) return body
        writeCoverageHeaders(response.headers, mark, returnType)
        return result
    }

    /** Only integer list uploads negotiate row receipts. Status and Screen Time retain their wire format. */
    private fun rowReceiptOrBody(body: Any?, returnType: MethodParameter, http: HttpServletRequest, mark: MobileCoverage?): Any? {
        if (body !is Int || returnType.method?.parameterTypes?.contains(List::class.java) != true ||
            http.getHeader(AndroidRowReceipt.HEADER) != "1") {
            return body
        }
        val rows = http.getAttribute(AndroidRowReceipt.attribute) as? AndroidRowReceipt
        if (mark?.accepted == null || rows == null || rows.acceptedIds.size != body) {
            throw ResponseStatusException(
                HttpStatus.SERVICE_UNAVAILABLE,
                Messages.get("error.upload.receiptUnavailable"),
            )
        }
        return rows
    }

    private fun writeCoverageHeaders(headers: HttpHeaders, mark: MobileCoverage, returnType: MethodParameter) {
        headers.apply {
            if (mark.sensorStorage && returnType.method?.name == "getParticipationStatus" && sensorUpload) {
                set("X-Chronicle-Sensor-Upload", "protobuf")
            }
            set("X-Chronicle-System-ID", mark.systemId)
            set("X-Chronicle-Timeline", mark.timeline)
            set("X-Chronicle-Phone-Hold", phoneHold)
            mark.accepted?.let { set("X-Chronicle-Accepted-LSN", it) }
            mark.backedUpThrough?.let { set("X-Chronicle-Backed-Up-Through", it) }
        }
    }
}
