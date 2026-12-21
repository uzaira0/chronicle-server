package com.openlattice.chronicle.filters

import com.geekbeast.mappers.mappers.ObjectMappers
import com.openlattice.chronicle.collection.CollectionSource
import com.openlattice.chronicle.controllers.ApiError
import com.openlattice.chronicle.generated.UploadLimits
import com.openlattice.chronicle.study.StudyApi
import com.openlattice.chronicle.util.parsedPath
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.http.HttpStatus
import org.springframework.web.util.pattern.PathPatternParser

internal fun filterError(status: Int, message: String, code: String? = null, retryAfterSeconds: Long? = null): ApiError =
    ApiError(status, HttpStatus.resolve(status)?.reasonPhrase ?: "Request Failed", message,
        errorId = ApiError.generateErrorId(), code = code, retryAfterSeconds = retryAfterSeconds)

internal fun writeFilterError(
    response: HttpServletResponse,
    status: Int,
    message: String,
    code: String? = null,
    retryAfterSeconds: Long? = null,
) {
    writeJsonError(response, status, filterError(status, message, code, retryAfterSeconds))
}

internal fun writeJsonError(
    response: HttpServletResponse, status: Int, body: Any, contentType: String = "application/json",
) {
    response.status = status
    response.contentType = contentType
    // JSON is UTF-8 (RFC 8259); bytes avoid the container's ISO-8859-1 writer default without a charset parameter.
    response.outputStream.write(ObjectMappers.getJsonMapper().writeValueAsBytes(body))
}

// The wire filter runs before MVC has selected a handler. Include operational routes without collection sources.
private val mobileUploadPaths by lazy {
    val participant = StudyApi.V4_BASE + StudyApi.STUDY_ID_PATH + StudyApi.PARTICIPANT_PATH + StudyApi.PARTICIPANT_ID_PATH
    val paths = CollectionSource.entries.mapNotNullTo(mutableSetOf()) { it.uploadPath }
    paths += participant + StudyApi.IOS_PATH + StudyApi.UPLOAD_DIAGNOSTICS_PATH
    paths += participant + StudyApi.ANDROID_PATH + StudyApi.RELEASE_DIAGNOSTICS_PATH
    paths += participant + StudyApi.IOS_PATH + StudyApi.COLLECTION_ACK_PATH
    paths += participant + StudyApi.ANDROID_PATH + StudyApi.COLLECTION_ACK_PATH
    paths.map(PathPatternParser.defaultInstance::parse)
}

// Consent acknowledgments share the upload size limit above but carry no collected data.
private val mobileDataUploadRoutes by lazy {
    val participant = StudyApi.V4_BASE + StudyApi.STUDY_ID_PATH + StudyApi.PARTICIPANT_PATH + StudyApi.PARTICIPANT_ID_PATH
    mobileUploadPaths.filterNot { it.patternString.endsWith(StudyApi.COLLECTION_ACK_PATH) }
        .map { it to it.patternString.removePrefix("$participant/") }
}

/**
 * The route template of a device data upload, without its study and participant (`android`,
 * `android/device-settings`, `ios/screen-time`), or null when [request] is not one.
 */
internal fun mobileDataUploadRoute(request: HttpServletRequest): String? {
    if (request.method != "POST") return null
    val path = request.parsedPath() ?: return null
    return mobileDataUploadRoutes.firstOrNull { it.first.matches(path) }?.second
}

internal fun uploadOverflowProblem(request: HttpServletRequest): Map<String, Any>? {
    val path = request.parsedPath() ?: return null
    if (request.method != "POST" || mobileUploadPaths.none { it.matches(path) }) return null
    return mapOf("status" to 413, "type" to UploadLimits.REQUEST_TOO_LARGE_TYPE, "message" to "Request body too large")
}

internal fun writeUploadOverflow(request: HttpServletRequest, response: HttpServletResponse): Boolean {
    val problem = uploadOverflowProblem(request) ?: return false
    writeJsonError(response, HttpStatus.CONTENT_TOO_LARGE.value(), problem)
    return true
}
