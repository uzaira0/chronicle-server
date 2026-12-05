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

import com.fasterxml.jackson.annotation.JsonProperty
import com.geekbeast.rhizome.configuration.Configuration
import com.geekbeast.rhizome.configuration.ConfigurationKey
import com.geekbeast.rhizome.configuration.SimpleConfigurationKey
import com.geekbeast.rhizome.configuration.configuration.annotation.ReloadableConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.core.Ordered
import org.springframework.core.annotation.Order
import org.springframework.beans.factory.annotation.Autowired
import jakarta.servlet.Filter
import com.openlattice.chronicle.services.participantaccess.ParticipantFormAccessService
import com.openlattice.chronicle.services.enrollment.EnrollmentManifestService
import com.openlattice.chronicle.services.studies.StudyService
import com.openlattice.chronicle.services.studies.StudyLifecycleService
import com.openlattice.chronicle.audit.AuditService
import com.openlattice.chronicle.services.enrollment.EnrollmentManager
import com.openlattice.chronicle.services.enrollment.ReviewerEnrollmentScope
import com.openlattice.chronicle.services.enrollment.ReviewerEnrollmentService
import com.openlattice.chronicle.util.validateParticipantId
import java.util.UUID

/** Configures mobile enrollment and request handling. */
@org.springframework.context.annotation.Configuration
public open class MobileApiSecurityConfig {

    @Autowired(required = false)
    private var mobileSecurityConfiguration: MobileSecurityConfiguration? = null

    @Autowired
    private lateinit var participantFormAccessService: ParticipantFormAccessService

    @Autowired
    private lateinit var auditService: AuditService

    @Bean
    @Order(Ordered.HIGHEST_PRECEDENCE + 10)
    public fun mobileApiRequestFilter(): Filter {
        val config = mobileSecurityConfiguration ?: MobileSecurityConfiguration()
        val reviewerScope = config.reviewerEnrollment.validatedScopeOrNull()
        return MobileApiRequestFilter(
            internalWebSecret = config.internalWebSecret,
            participantFormAccessService = participantFormAccessService,
            reviewerEnrollmentSecret = config.reviewerEnrollment.secret.takeIf { reviewerScope != null }.orEmpty(),
            reviewerStudyId = reviewerScope?.studyId,
            auditService = auditService,
        )
    }

    @Bean
    public fun enrollmentManifestService(studyService: StudyService): EnrollmentManifestService {
        val config = mobileSecurityConfiguration ?: MobileSecurityConfiguration()
        val publicBaseUrl = config.publicBaseUrl.ifBlank { "https://localhost" }
        return EnrollmentManifestService(studyService, participantFormAccessService, publicBaseUrl)
    }

    @Bean
    public fun reviewerEnrollmentService(
        enrollmentManifestService: EnrollmentManifestService,
        enrollmentManager: EnrollmentManager,
        studyService: StudyService,
        studyLifecycleService: StudyLifecycleService,
    ): ReviewerEnrollmentService {
        val config = mobileSecurityConfiguration ?: MobileSecurityConfiguration()
        return ReviewerEnrollmentService(
            config.reviewerEnrollment.validatedScopeOrNull(),
            participantFormAccessService,
            enrollmentManifestService,
            enrollmentManager,
            studyService,
            studyLifecycleService,
            auditService,
        )
    }

}

/**
 * Configuration data class for mobile API security settings.
 *
 * Loaded from mobile-security.yaml configuration file.
 */
@ReloadableConfiguration(uri = "mobile-security.yaml")
public data class MobileSecurityConfiguration(
    /** Proxy-injected secret marking authenticated researcher-console traffic for request handling. */
    @param:JsonProperty("internal-web-secret")
    val internalWebSecret: String = "",

    /** Canonical public HTTPS root origin embedded in enrollment manifests. */
    @param:JsonProperty("public-base-url")
    val publicBaseUrl: String = "",

    /** Optional Play Console reviewer bootstrap. Disabled unless every scoped value is valid. */
    @param:JsonProperty("reviewer-enrollment")
    val reviewerEnrollment: ReviewerEnrollmentConfiguration = ReviewerEnrollmentConfiguration(),
) : Configuration {

    internal companion object {
        internal const val INTERNAL_WEB_HEADER = "X-Chronicle-Internal-Web"

        internal fun isTrustedInternalWebMarker(secret: String, marker: String?): Boolean =
            secret.isNotBlank() && !marker.isNullOrBlank() &&
                java.security.MessageDigest.isEqual(secret.toByteArray(Charsets.UTF_8), marker.toByteArray(Charsets.UTF_8))

        @JvmField
        public val key = SimpleConfigurationKey("mobile-security.yaml")
    }

    override fun getKey(): ConfigurationKey = Companion.key
}

public data class ReviewerEnrollmentConfiguration(
    @param:JsonProperty("enabled")
    val enabled: Boolean = false,
    @param:JsonProperty("secret")
    val secret: String = "",
    @param:JsonProperty("study-id")
    val studyId: String = "",
    @param:JsonProperty("participant-id")
    val participantId: String = "",
) {
    internal fun validatedScopeOrNull(): ReviewerEnrollmentScope? {
        if (!enabled) return null
        check(secret.length in 32..256 && secret.all { it.code in 0x21..0x7e }) {
            "Reviewer enrollment secret must be 32-256 printable ASCII characters without whitespace"
        }
        val parsedStudyId = runCatching { UUID.fromString(studyId) }.getOrNull()
        check(parsedStudyId != null) { "Reviewer enrollment study-id must be a UUID" }
        try {
            validateParticipantId(participantId)
        } catch (exception: IllegalArgumentException) {
            throw IllegalStateException("Reviewer enrollment participant-id is invalid", exception)
        }
        return ReviewerEnrollmentScope(parsedStudyId, participantId)
    }
}
