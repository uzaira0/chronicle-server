package com.openlattice.chronicle.filters

import com.openlattice.chronicle.generated.ChronicleHeaders
import com.openlattice.chronicle.generated.UploadLimits
import com.openlattice.chronicle.i18n.Messages
import com.openlattice.chronicle.services.upload.UploadRefusalRecorder
import com.openlattice.chronicle.services.upload.UploadRefusalRecorder.Device
import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.slf4j.LoggerFactory
import org.slf4j.MDC
import org.springframework.http.HttpStatus
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.web.filter.OncePerRequestFilter

/**
 * Answers an app that needs a newer server than this one, and keeps the study team's record of uploads this server
 * refused as a whole request.
 *
 * Every app request names the oldest server release its build works with in
 * [ChronicleHeaders.MIN_SERVER_RELEASE_HEADER]. When that release is newer than this server's own
 * (`RELEASE_VERSION`, the name [ServerReleaseHeaderFilter] sends), the request is answered 400
 * `SERVER_UPDATE_REQUIRED` here, after authentication and before any body is read, so the phone keeps its rows and
 * the dashboard can say which devices wait for an update. A name that is absent or is not a release name on either
 * side refuses nothing.
 *
 * After the request, for an authenticated device: a 400 for the whole request on a data upload route is recorded
 * (a row's own defect, `UPLOAD_ROW_REJECTED`, is the phone's to report), and an accepted upload on a route resolves
 * what was recorded for it.
 */
internal class MinServerReleaseFilter(
    configuredRelease: String?,
    private val refusals: UploadRefusalRecorder,
) : OncePerRequestFilter() {
    private val releaseName = ServerReleaseHeaderFilter.releaseOrNull(configuredRelease)
    private val release = ServerRelease.parse(releaseName)

    override fun doFilterInternal(request: HttpServletRequest, response: HttpServletResponse, chain: FilterChain) {
        val device = authenticatedDevice()
        val appBuild = UploadRefusalRecorder.appBuild(request.getHeader(ChronicleHeaders.APP_BUILD_HEADER))
        val requiredName = request.getHeader(ChronicleHeaders.MIN_SERVER_RELEASE_HEADER)
        val required = ServerRelease.parse(requiredName)
        if (releaseName != null && requiredName != null && isNewerThanThisServer(required)) {
            refuse(request, response, device, appBuild, requiredName, releaseName)
            return
        }
        chain.doFilter(request, response)
        if (device == null) return
        if (required != null) refusals.serverCanServe(device)
        val route = mobileDataUploadRoute(request) ?: return
        when {
            response.status == HttpStatus.BAD_REQUEST.value() -> {
                val code = request.getAttribute(RefusedRequest.CODE) as? String ?: UploadRefusalRecorder.BAD_REQUEST
                if (code != UploadLimits.UPLOAD_ROW_REJECTED_CODE) {
                    refusals.uploadRefused(device, route, code, request.getAttribute(RefusedRequest.ERROR_ID) as? String, appBuild)
                }
            }
            response.status in 200..299 -> refusals.uploadAccepted(device, route)
        }
    }

    private fun isNewerThanThisServer(required: ServerRelease?): Boolean =
        release != null && required != null && required > release

    private fun refuse(
        request: HttpServletRequest,
        response: HttpServletResponse,
        device: Device?,
        appBuild: String?,
        requiredName: String,
        releaseName: String,
    ) {
        val error = filterError(HttpStatus.BAD_REQUEST.value(), Messages.get("error.server.updateRequired", request),
            code = UploadLimits.SERVER_UPDATE_REQUIRED_CODE).copy(type = UploadLimits.SERVER_UPDATE_REQUIRED_TYPE)
        withLogFields(error.errorId) {
            log.warn("Server update required [ErrorId: {}]: app build {} needs release {}, this server is {}",
                error.errorId, appBuild ?: "unknown", requiredName, releaseName)
        }
        refusals.serverUpdateRequired(device, appBuild, requiredName, releaseName)
        writeJsonError(response, error.status, error)
    }

    private fun authenticatedDevice(): Device? {
        val key = SecurityContextHolder.getContext().authentication as? ApiKeyAuthenticationToken ?: return null
        val participant = key.participantId ?: return null
        val randomDeviceId = key.randomDeviceId ?: return null
        if (key.restriction != null) return null
        return Device(key.studyId, participant, randomDeviceId)
    }

    private inline fun withLogFields(errorId: String?, write: () -> Unit) {
        val fields = mapOf("errorId" to errorId, "httpStatus" to HttpStatus.BAD_REQUEST.value().toString(),
            "errorClass" to UploadLimits.SERVER_UPDATE_REQUIRED_CODE)
        fields.forEach { (name, value) -> if (value != null) MDC.put(name, value) }
        try {
            write()
        } finally {
            fields.keys.forEach(MDC::remove)
        }
    }

    private companion object {
        val log = LoggerFactory.getLogger(MinServerReleaseFilter::class.java)
    }
}

/** What an exception handler tells [MinServerReleaseFilter] about the 400 it answered. */
internal object RefusedRequest {
    val CODE: String = RefusedRequest::class.java.name + ".code"
    val ERROR_ID: String = RefusedRequest::class.java.name + ".errorId"

    fun mark(request: HttpServletRequest, errorId: String?, code: String?) {
        errorId?.let { request.setAttribute(ERROR_ID, it) }
        if (request.getAttribute(CODE) == null) code?.let { request.setAttribute(CODE, it) }
    }
}
