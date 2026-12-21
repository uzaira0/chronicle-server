/*
 * Copyright (C) 2024. Chronicle.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
package com.openlattice.chronicle.configuration

import com.openlattice.chronicle.generated.ChronicleHeaders
import com.openlattice.chronicle.auditing.AuditEventType
import com.openlattice.chronicle.audit.AuditEntryBuilder
import com.openlattice.chronicle.audit.AuditService
import com.openlattice.chronicle.filters.MobileEnrollmentAuthenticationToken
import com.openlattice.chronicle.filters.MobileReviewerAuthenticationToken
import com.openlattice.chronicle.filters.writeFilterError
import com.openlattice.chronicle.controllers.ReviewerEnrollmentController
import com.openlattice.chronicle.generated.EnrollmentAttemptContracts
import com.openlattice.chronicle.generated.UploadLimits
import com.openlattice.chronicle.filters.writeUploadOverflow
import com.openlattice.chronicle.i18n.Messages
import com.openlattice.chronicle.services.enrollment.EnrollmentAttemptDigest
import com.openlattice.chronicle.services.participantaccess.EnrollmentRefusal
import com.openlattice.chronicle.services.participantaccess.ParticipantFormAccessService
import com.openlattice.chronicle.study.StudyApi
import com.openlattice.chronicle.util.API_KEY_HEADER
import com.openlattice.chronicle.util.ClientIpRecord
import com.openlattice.chronicle.util.matchingSegments
import com.openlattice.chronicle.util.parsedPath
import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.InflaterInputStream
import org.springframework.http.HttpStatus
import org.springframework.http.server.PathContainer
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.web.filter.OncePerRequestFilter
import org.springframework.web.util.pattern.PathPattern
import org.springframework.web.util.pattern.PathPatternParser

/** Handles mobile enrollment credentials and bounded transport decompression. */
public open class MobileApiRequestFilter(
    private val maxDecodedBodyBytes: Int = UploadLimits.MAX_REQUEST_SIZE_BYTES.toInt(),
    private val internalWebSecret: String = "",
    private val participantFormAccessService: ParticipantFormAccessService? = null,
    private val reviewerEnrollmentSecret: String = "",
    private val reviewerStudyId: UUID? = null,
    private val auditService: AuditService? = null,
) : OncePerRequestFilter() {

    internal companion object {

        public const val HEADER_ENROLLMENT_CODE = ChronicleHeaders.ENROLLMENT_CODE_HEADER
        public const val HEADER_MANIFEST_DIGEST = ChronicleHeaders.MANIFEST_DIGEST_HEADER
        public const val HEADER_ENROLLMENT_ATTEMPT_ID = ChronicleHeaders.ENROLLMENT_ATTEMPT_ID_HEADER
        public const val HEADER_PROPOSED_API_KEY = ChronicleHeaders.PROPOSED_API_KEY_HEADER
        public const val HEADER_REVIEWER_SECRET = ChronicleHeaders.REVIEWER_SECRET_HEADER

        // Mobile API path prefixes — must match actual mobile endpoint paths
        private val MOBILE_API_PREFIXES = listOf(
            "${StudyApi.BASE}/",
            "${StudyApi.V4_BASE}/",
            "${ReviewerEnrollmentController.PATH.substringBeforeLast('/')}/",
        )
        private val MOBILE_API_SEGMENTS = MOBILE_API_PREFIXES.map { PathContainer.parsePath(it).matchingSegments() }

        const val RANDOM_DEVICE_ID_HEADER = ChronicleHeaders.RANDOM_DEVICE_ID_HEADER
        private const val AUTH_COOKIE = "chronicle_auth"
        private val REVIEWER_ENROLLMENT_PATH =
            PathPatternParser.defaultInstance.parse(ReviewerEnrollmentController.PATH)
        private val V4_ENROLLMENT_PATH =
            PathPatternParser.defaultInstance.parse(StudyApi.V4_BASE + StudyApi.STUDY_ID_PATH +
                StudyApi.PARTICIPANT_PATH + StudyApi.PARTICIPANT_ID_PATH + StudyApi.ENROLL_PATH)
        private val V4_ENROLLMENT_PREVIEW_PATH =
            PathPatternParser.defaultInstance.parse(StudyApi.V4_BASE + StudyApi.STUDY_ID_PATH +
                StudyApi.PARTICIPANT_PATH + StudyApi.PARTICIPANT_ID_PATH + StudyApi.ENROLLMENT_PREVIEW_PATH)
        private val ENROLLMENT_PATHS = listOf(
            V4_ENROLLMENT_PATH,
            V4_ENROLLMENT_PREVIEW_PATH,
        )
        internal const val ENROLLMENT_METRIC_ENDPOINT = "enrollment"

        internal fun enrollmentMetricEndpoint(request: HttpServletRequest): String? {
            val path = request.parsedPath() ?: return null
            if (request.method == "POST" && REVIEWER_ENROLLMENT_PATH.matches(path)) return ENROLLMENT_METRIC_ENDPOINT
            return enrollmentPaths(request).asSequence().mapNotNull { it.matchAndExtract(path) }
                .firstOrNull {
                    runCatching { UUID.fromString(it.uriVariables.getValue(StudyApi.STUDY_ID).trim()) }.isSuccess
                }
                ?.let { ENROLLMENT_METRIC_ENDPOINT }
        }

        private fun enrollmentPaths(request: HttpServletRequest): List<PathPattern> =
            when (request.method.uppercase()) {
                "POST" -> listOf(V4_ENROLLMENT_PATH)
                "GET" -> listOf(V4_ENROLLMENT_PREVIEW_PATH)
                else -> emptyList()
            }
        /** The two device settings reads, one per platform; nothing else under settings is public. */
        private val PUBLIC_SETTINGS_PATHS = listOf(StudyApi.ANDROID_PATH, StudyApi.IOS_PATH).map { platform ->
            PathPatternParser.defaultInstance.parse(
                StudyApi.BASE + StudyApi.STUDY_ID_PATH + StudyApi.SETTINGS_PATH + StudyApi.COLLECTION_PATH + platform,
            )
        }
        internal const val WIRE_BYTES = "chronicle.mobile.wireBytes"
        private const val CONTENT_ENCODING = "Content-Encoding"
        private const val IDENTITY_ENCODING = "identity"
        private const val DEFLATE_ENCODING = "deflate"
        private const val DECODE_BUFFER_BYTES = 8 * 1024
    }

    override fun doFilterInternal(
        request: HttpServletRequest,
        response: HttpServletResponse,
        filterChain: FilterChain,
    ) {
        val path = request.parsedPath()
        val enrollmentCode = request.getHeader(HEADER_ENROLLMENT_CODE)
        when {
            path == null -> sendError(response, HttpStatus.BAD_REQUEST, "Invalid request path")
            !isMobileApiRequest(path) -> filterChain.doFilter(request, response)
            REVIEWER_ENROLLMENT_PATH.matches(path) -> authenticateReviewerRequest(request, response, filterChain)
            isPublicSettingsRequest(request) || isInternalWebRequest(request) -> filterChain.doFilter(request, response)
            !enrollmentCode.isNullOrBlank() -> authenticateEnrollmentCodeRequest(request, response, filterChain, enrollmentCode)
            V4_ENROLLMENT_PREVIEW_PATH.matches(path) -> sendError(response, HttpStatus.UNAUTHORIZED, "Invalid enrollment credential")
            else -> continueWithDecodedBody(CachedBodyHttpServletRequest(request), response, filterChain)
        }
    }

    private fun authenticateEnrollmentCodeRequest(
        request: HttpServletRequest,
        response: HttpServletResponse,
        filterChain: FilterChain,
        enrollmentCode: String,
    ) {
        val enrollmentTarget = enrollmentTarget(request)
        if (enrollmentTarget == null || participantFormAccessService == null) {
            sendError(response, HttpStatus.UNAUTHORIZED, "Invalid enrollment credential")
            return
        }
        val securityContext = SecurityContextHolder.getContext()
        val previousAuthentication = securityContext.authentication
        val bootstrapAuthentication = MobileEnrollmentAuthenticationToken(enrollmentTarget.studyId)
        // The access-code table is protected by study RLS. Install only the narrowly
        // scoped bootstrap identity before borrowing the connection. V4 validates
        // without consuming so the controller can first bind final enrollment to the
        // accepted manifest digest. An enrollment target is only ever the v4 POST or preview GET.
        securityContext.authentication = bootstrapAuthentication
        var accepted = false
        try {
            accepted = if (isV4EnrollmentPost(request)) {
                participantFormAccessService.resolveEnrollmentAccessCodeForRequest(
                    enrollmentCode,
                    enrollmentTarget.studyId,
                    enrollmentTarget.participantId,
                ) != null
            } else {
                participantFormAccessService.resolveEnrollmentAccessCode(
                    enrollmentCode,
                    enrollmentTarget.studyId,
                    enrollmentTarget.participantId,
                ) != null
            }
        } finally {
            if (!accepted) {
                securityContext.authentication = previousAuthentication
            }
        }
        if (!accepted) {
            // A cancel revoked this invitation: the phone's enroll of that attempt is told so, not a bare 401.
            val attemptId = request.getHeader(ChronicleHeaders.ENROLLMENT_ATTEMPT_ID_HEADER)
                ?.let { EnrollmentAttemptDigest.parseCanonicalUuid(it) }
            // Only the v4 POST names an attempt; a preview's code counts as used by any earlier attempt.
            when (participantFormAccessService.enrollmentRefusal(enrollmentCode, enrollmentTarget.studyId,
                enrollmentTarget.participantId, attemptId.takeIf { isV4EnrollmentPost(request) })) {
                EnrollmentRefusal.CANCELLED -> sendError(response, HttpStatus.GONE, Messages.get("error.enrollment.cancelled"),
                    EnrollmentAttemptContracts.ENROLLMENT_CANCELLED_CODE)
                EnrollmentRefusal.CODE_ALREADY_USED -> sendError(response, HttpStatus.UNAUTHORIZED,
                    Messages.get("error.enrollment.codeAlreadyUsed"), EnrollmentAttemptContracts.ENROLLMENT_CODE_ALREADY_USED_CODE)
                null -> sendError(response, HttpStatus.UNAUTHORIZED, "Invalid enrollment credential")
            }
            return
        }
        val cachedRequest = CachedBodyHttpServletRequest(request)
        continueWithDecodedBody(cachedRequest, response, filterChain)
    }

    private fun authenticateReviewerRequest(
        request: HttpServletRequest,
        response: HttpServletResponse,
        filterChain: FilterChain,
    ) {
        if (!request.method.equals("POST", ignoreCase = true)) {
            auditReviewerFailure(request, HttpStatus.NOT_FOUND, "wrong_method")
            sendError(response, HttpStatus.NOT_FOUND, "Not found")
            return
        }
        val configuredStudyId = reviewerStudyId
        if (reviewerEnrollmentSecret.isBlank() || configuredStudyId == null) {
            auditReviewerFailure(request, HttpStatus.NOT_FOUND, "disabled")
            sendError(response, HttpStatus.NOT_FOUND, "Not found")
            return
        }
        val providedSecret = request.getHeader(HEADER_REVIEWER_SECRET)
        if (providedSecret.isNullOrBlank() || !constantTimeEquals(providedSecret, reviewerEnrollmentSecret)) {
            auditReviewerFailure(request, HttpStatus.UNAUTHORIZED, "invalid_credential", configuredStudyId)
            sendError(response, HttpStatus.UNAUTHORIZED, "Invalid reviewer credential")
            return
        }

        SecurityContextHolder.getContext().authentication = MobileReviewerAuthenticationToken(configuredStudyId)
        filterChain.doFilter(request, response)
    }

    private fun auditReviewerFailure(
        request: HttpServletRequest,
        status: HttpStatus,
        outcome: String,
        studyId: UUID? = null,
    ) {
        val service = auditService ?: return
        service.log(
            AuditEntryBuilder()
                .request(request, ClientIpRecord.WITHHELD)
                .action(AuditEventType.UNAUTHORIZED_ACCESS)
                .resourceType("PlayReviewerEnrollmentBootstrap")
                .studyId(studyId)
                .success(false)
                .responseCode(status.value())
                .additionalData(mapOf("outcome" to outcome)),
        )
    }

    private fun enrollmentTarget(request: HttpServletRequest): EnrollmentTarget? {
        val path = request.parsedPath() ?: return null
        return enrollmentPaths(request).asSequence()
            .mapNotNull { pattern -> pattern.matchAndExtract(path) }
            .mapNotNull { match ->
                val studyId = runCatching {
                    UUID.fromString(match.uriVariables.getValue(StudyApi.STUDY_ID).trim())
                }.getOrNull() ?: return@mapNotNull null
                EnrollmentTarget(
                    studyId,
                    match.uriVariables.getValue(StudyApi.PARTICIPANT_ID),
                )
            }
            .firstOrNull()
    }

    private fun isV4EnrollmentPost(request: HttpServletRequest): Boolean =
        request.method.equals("POST", ignoreCase = true) &&
            request.parsedPath()?.let(V4_ENROLLMENT_PATH::matches) == true

    private data class EnrollmentTarget(val studyId: UUID, val participantId: String)

    private fun continueWithDecodedBody(
        request: CachedBodyHttpServletRequest,
        response: HttpServletResponse,
        filterChain: FilterChain,
    ) {
        val contentEncoding = request.getHeader(CONTENT_ENCODING)?.trim()
        if (contentEncoding.isNullOrEmpty() || contentEncoding.equals(IDENTITY_ENCODING, ignoreCase = true)) {
            filterChain.doFilter(request, response)
            return
        }

        if (!contentEncoding.equals(DEFLATE_ENCODING, ignoreCase = true)) {
            sendError(response, HttpStatus.UNSUPPORTED_MEDIA_TYPE, "Unsupported Content-Encoding")
            return
        }

        val decodedBody = inflateOrRespond(request, response) ?: return
        filterChain.doFilter(DecodedBodyHttpServletRequest(request, decodedBody), response)
    }

    /** The inflated body, or null once the error response for an oversized or invalid deflate body is written. */
    private fun inflateOrRespond(request: CachedBodyHttpServletRequest, response: HttpServletResponse): ByteArray? =
        try {
            val encoded = request.getCachedBody()
            request.setAttribute(WIRE_BYTES, encoded.size)
            inflate(encoded)
        } catch (_: DecodedBodyTooLargeException) {
            if (!writeUploadOverflow(request, response)) {
                sendError(response, HttpStatus.CONTENT_TOO_LARGE, "Decoded request body too large")
            }
            null
        } catch (_: IOException) {
            sendError(response, HttpStatus.BAD_REQUEST, "Invalid deflate request body")
            null
        }

    private fun inflate(encodedBody: ByteArray): ByteArray {
        if (encodedBody.isEmpty()) {
            throw IOException("Empty deflate stream")
        }

        InflaterInputStream(ByteArrayInputStream(encodedBody)).use { input ->
            val output = ByteArrayOutputStream(minOf(maxDecodedBodyBytes, DECODE_BUFFER_BYTES))
            val buffer = ByteArray(DECODE_BUFFER_BYTES)
            var decodedByteCount = 0

            while (true) {
                val read = input.read(buffer)
                if (read == -1) {
                    break
                }
                if (read > maxDecodedBodyBytes - decodedByteCount) {
                    throw DecodedBodyTooLargeException()
                }
                output.write(buffer, 0, read)
                decodedByteCount += read
            }

            return output.toByteArray()
        }
    }

    /**
     * Checks if the request is for a mobile API endpoint.
     */
    private fun isMobileApiRequest(path: PathContainer): Boolean {
        val segments = path.matchingSegments()
        return MOBILE_API_SEGMENTS.any { prefix -> segments.size > prefix.size && segments.take(prefix.size) == prefix }
    }

    private fun isPublicSettingsRequest(request: HttpServletRequest): Boolean {
        if (!request.method.equals("GET", ignoreCase = true)) return false
        val path = request.parsedPath() ?: return false
        val match = PUBLIC_SETTINGS_PATHS.firstNotNullOfOrNull { it.matchAndExtract(path) } ?: return false
        return runCatching { UUID.fromString(match.uriVariables.getValue(StudyApi.STUDY_ID).trim()) }.isSuccess
    }

    /** The trusted proxy marks console requests before rewriting them into the study namespace. */
    private fun isInternalWebRequest(request: HttpServletRequest): Boolean {
        val marker = request.getHeader(MobileSecurityConfiguration.INTERNAL_WEB_HEADER)
        if (!MobileSecurityConfiguration.isTrustedInternalWebMarker(internalWebSecret, marker)) {
            return false
        }
        if (request.parsedPath()?.let { path -> ENROLLMENT_PATHS.any { it.matches(path) } } == true) return false
        if (
            !request.getHeader(API_KEY_HEADER).isNullOrBlank() ||
            !request.getHeader(RANDOM_DEVICE_ID_HEADER).isNullOrBlank()
        ) {
            return false
        }
        val bearerCredential = request.getHeader("Authorization")
            ?.startsWith("Bearer ", ignoreCase = true) == true
        val cookieCredential = request.cookies?.any { cookie ->
            cookie.name == AUTH_COOKIE && cookie.value.isNotBlank()
        } == true
        return bearerCredential || cookieCredential
    }

    private fun constantTimeEquals(provided: String, expected: String): Boolean =
        MessageDigest.isEqual(provided.toByteArray(Charsets.UTF_8), expected.toByteArray(Charsets.UTF_8))

    private fun sendError(response: HttpServletResponse, status: HttpStatus, message: String, code: String? = null) {
        writeFilterError(response, status.value(), message, code)
    }

    private class DecodedBodyTooLargeException : IOException()
}
