package com.openlattice.chronicle.controllers

import com.openlattice.chronicle.auditing.AuditEventType
import com.openlattice.chronicle.auditing.AuditingManager
import com.openlattice.chronicle.audit.AuditService
import com.openlattice.chronicle.audit.logWithContext
import com.openlattice.chronicle.authorization.AclKey
import com.openlattice.chronicle.authorization.AuthorizationManager
import com.openlattice.chronicle.authorization.AuthorizingComponent
import com.openlattice.chronicle.authorization.principals.Principals
import com.openlattice.chronicle.base.OK
import com.openlattice.chronicle.study.ComplianceViolation
import com.openlattice.chronicle.study.ParticipantAlertPage
import com.openlattice.chronicle.study.UploadRefusalSummary
import com.openlattice.chronicle.study.StudyComplianceManager
import com.openlattice.chronicle.services.studies.StudyLimitsManager
import com.openlattice.chronicle.services.studies.StudyService
import com.openlattice.chronicle.services.studies.requireStudyId
import com.openlattice.chronicle.i18n.Messages
import com.openlattice.chronicle.study.StudyComplianceApi
import com.openlattice.chronicle.study.StudyLimitsApi.Companion.STUDY
import com.openlattice.chronicle.study.StudyLimitsApi.Companion.STUDY_ID
import com.openlattice.chronicle.study.StudyLimitsApi.Companion.STUDY_ID_PATH
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ResponseStatusException
import java.util.*
import jakarta.inject.Inject

/**
 *
 * @author Matthew Tamayo-Rios &lt;matthew@openlattice.com&gt;
 */
@RestController
// Dual-mapped on purpose. The dashboard's RTK Query base is /chronicle/api/web, which both
// reverse proxies rewrite to /chronicle/v3/..., so the browser-facing form of this controller
// is /chronicle/v3/compliance/... The unversioned form stays for the Retrofit StudyComplianceApi
// client, matching how AuthTokenController declares its two paths.
@RequestMapping(value = [StudyComplianceApi.CONTROLLER, StudyComplianceApi.V3_CONTROLLER])
public open class StudyComplianceController @Inject constructor(
    // reason: @Inject-wired DI dependency retained intentionally; removing it would alter the
    // controller's injected collaborator set
    @Suppress("UnusedPrivateProperty")
    private val studyLimitsMgr: StudyLimitsManager,
    private val studyService: StudyService,
    private val studyComplianceManager: StudyComplianceManager,
    override val auditingManager: AuditingManager,
    override val authorizationManager: AuthorizationManager,
    private val auditService: AuditService,
) : StudyComplianceApi, AuthorizingComponent {
    @GetMapping(
        value = [STUDY + STUDY_ID_PATH],
        produces = [MediaType.APPLICATION_JSON_VALUE]
    )
    override fun getStudyComplianceViolations(
        @PathVariable(STUDY_ID) studyId: UUID,
        @org.springframework.web.bind.annotation.RequestParam(defaultValue = "100") limit: Int,
        @org.springframework.web.bind.annotation.RequestParam(defaultValue = "0") offset: Int,
    ): Map<UUID, Map<String, List<ComplianceViolation>>> {
        ensureReadAccess(AclKey(studyId))
        studyService.requireStudyId(studyId)

        val page = studyComplianceManager.getStudyCompliancePage(studyId, limit, offset)
        val request = org.springframework.web.context.request.RequestContextHolder.getRequestAttributes()
            as? org.springframework.web.context.request.ServletRequestAttributes
        page.nextOffset?.let { request?.response?.setHeader("X-Next-Offset", it.toString()) }
        val violations = page.violations
        auditService.logWithContext {
            action(AuditEventType.PARTICIPANT_DATA_ACCESS)
            resourceType("StudyCompliance")
            studyId(studyId)
            success(true)
            accessedPHI(true)
            phiFields(listOf("participantId", "complianceViolations"))
            additionalData(mapOf("participantCount" to (violations[studyId]?.size ?: 0)))
        }
        return violations
    }

    @GetMapping(value = [StudyComplianceApi.ALERTS], produces = [MediaType.APPLICATION_JSON_VALUE])
    override fun getParticipantAlerts(
        @PathVariable(STUDY_ID) studyId: UUID,
        @RequestParam("limit", defaultValue = "100") limit: Int,
        @RequestParam("offset", defaultValue = "0") offset: Int,
    ): ParticipantAlertPage {
        ensureReadAccess(AclKey(studyId))
        studyService.requireStudyId(studyId)
        val page = studyComplianceManager.getParticipantAlerts(studyId, limit, offset)
            ?: throw ResponseStatusException(HttpStatus.NOT_FOUND)
        auditService.logWithContext {
            action(AuditEventType.PARTICIPANT_DATA_ACCESS)
            resourceType("ParticipantAlerts")
            studyId(studyId)
            success(true)
            accessedPHI(true)
            phiFields(listOf("participantId", "lastDataAt", "lastContactAt", "alerts"))
            additionalData(mapOf("participantCount" to page.participants.size))
        }
        return page
    }

    @GetMapping(value = [StudyComplianceApi.COUNTS], produces = [MediaType.APPLICATION_JSON_VALUE])
    override fun getComplianceCounts(
        @RequestParam(StudyComplianceApi.STUDY_IDS, required = false) studyIds: Set<UUID>?,
    ): Map<UUID, Int> {
        val ids = studyIds.orEmpty()
        if (ids.size > StudyComplianceApi.MAX_COUNT_STUDIES) {
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, Messages.get("error.request.invalidParameters"))
        }
        ids.forEach { ensureReadAccess(AclKey(it)) }
        return studyComplianceManager.getComplianceCounts(ids)
    }

    @GetMapping(value = [StudyComplianceApi.UPLOAD_REFUSALS], produces = [MediaType.APPLICATION_JSON_VALUE])
    override fun getUploadRefusals(@PathVariable(STUDY_ID) studyId: UUID): UploadRefusalSummary {
        ensureReadAccess(AclKey(studyId))
        studyService.requireStudyId(studyId)
        val summary = studyComplianceManager.getUploadRefusals(studyId)
        auditService.logWithContext {
            action(AuditEventType.PARTICIPANT_DATA_ACCESS)
            resourceType("UploadRefusals")
            studyId(studyId)
            success(true)
            accessedPHI(true)
            phiFields(listOf("participantId"))
            additionalData(mapOf("participantCount" to summary.entries.distinctBy { it.participantId }.size))
        }
        return summary
    }

    @PostMapping(value = [StudyComplianceApi.ACKNOWLEDGE], produces = [MediaType.APPLICATION_JSON_VALUE])
    override fun acknowledgeParticipantAlert(
        @PathVariable(STUDY_ID) studyId: UUID,
        @PathVariable("alertId") alertId: UUID,
    ): OK = updateAlert(studyId, alertId, "acknowledge") {
        studyComplianceManager.acknowledgeParticipantAlert(studyId, alertId, Principals.getCurrentUser().id)
    }

    @PostMapping(value = [StudyComplianceApi.CLEAR], produces = [MediaType.APPLICATION_JSON_VALUE])
    override fun clearParticipantAlert(
        @PathVariable(STUDY_ID) studyId: UUID,
        @PathVariable("alertId") alertId: UUID,
    ): OK = updateAlert(studyId, alertId, "clear") {
        studyComplianceManager.clearParticipantAlert(studyId, alertId)
    }

    private fun updateAlert(studyId: UUID, alertId: UUID, operation: String, update: () -> Boolean): OK {
        ensureWriteAccess(AclKey(studyId))
        studyService.requireStudyId(studyId)
        if (!update()) throw ResponseStatusException(HttpStatus.NOT_FOUND)
        auditService.logWithContext {
            action(AuditEventType.UPDATE)
            resourceType("ParticipantAlert")
            studyId(studyId)
            success(true)
            additionalData(mapOf("operation" to operation, "alertId" to alertId.toString()))
        }
        return OK()
    }
}
