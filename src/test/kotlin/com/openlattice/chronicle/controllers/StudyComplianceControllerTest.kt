package com.openlattice.chronicle.controllers

import com.openlattice.chronicle.auditing.AuditingManager
import com.openlattice.chronicle.authorization.AuthorizationManager
import com.openlattice.chronicle.authorization.Permission
import com.openlattice.chronicle.study.ParticipantAlertPage
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException
import com.openlattice.chronicle.services.studies.StudyLimitsManager
import com.openlattice.chronicle.services.studies.StudyService
import com.openlattice.chronicle.study.StudyComplianceApi
import com.openlattice.chronicle.study.StudyComplianceManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito
import org.mockito.Mockito.verify
import org.springframework.web.bind.annotation.RequestMapping
import java.util.*

class StudyComplianceControllerTest {
    @Test
    fun missingStudyIsNotFound() {
        Mockito.`when`(authorizationManager.checkIfHasPermissions(kAny(), kAny(), kAny())).thenReturn(true)
        TestSecurityUtils.setupSecurityContext()
        try {
            org.junit.Assert.assertThrows(com.openlattice.chronicle.exceptions.StudyNotFoundException::class.java) {
                controller.getStudyComplianceViolations(UUID.randomUUID())
            }
        } finally {
            TestSecurityUtils.clearSecurityContext()
        }
    }


    private val studyLimitsMgr = Mockito.mock(StudyLimitsManager::class.java)
    private val studyService = Mockito.mock(StudyService::class.java)
    private val studyComplianceManager = Mockito.mock(StudyComplianceManager::class.java)
    private val auditingManager = Mockito.mock(AuditingManager::class.java)
    private val authorizationManager = Mockito.mock(AuthorizationManager::class.java)
    private val audit = com.openlattice.chronicle.audit.RecordingAuditingManager()
    private val auditService = com.openlattice.chronicle.audit.AuditService(audit)
    private val controller = StudyComplianceController(
        studyLimitsMgr, studyService, studyComplianceManager,
        auditingManager, authorizationManager, auditService
    )

    

    /**
     * The researcher dashboard fetches /chronicle/api/web/compliance/study/{id}, and both
     * reverse proxies rewrite that prefix to /chronicle/v3/. With only the unversioned
     * "/compliance" mapping the rewritten request hit no handler and the Compliance tab
     * returned 404 for every study. Both forms must stay mapped.
     */
    @Test
    fun testControllerIsMappedOnBothTheV3AndUnversionedPaths() {
        val mapping = StudyComplianceController::class.java
            .getAnnotation(RequestMapping::class.java)
        assertNotNull(mapping)
        val paths = mapping.value.toSet()
        assertTrue("missing unversioned mapping: $paths", paths.contains("/compliance"))
        assertTrue("missing dashboard-facing mapping: $paths", paths.contains("/v3/compliance"))
        assertEquals("/v3/compliance", StudyComplianceApi.V3_CONTROLLER)
    }

    @Test
    fun testGetStudyComplianceViolationsAuditsSuccessfulParticipantDataAccess() {
        val studyId = UUID.randomUUID()
        Mockito.`when`(authorizationManager.checkIfHasPermissions(
            kAny(), kAny(), kAny()
        )).thenReturn(true)
        Mockito.`when`(studyService.getStudyId(studyId)).thenReturn(studyId)
        Mockito.`when`(studyComplianceManager.getStudyCompliancePage(studyId, 100, 0))
            .thenReturn(com.openlattice.chronicle.study.StudyCompliancePage(emptyMap(), null))

        TestSecurityUtils.setupSecurityContext()

        val result = controller.getStudyComplianceViolations(studyId)
        assertNotNull(result)
        verify(studyComplianceManager).getStudyCompliancePage(studyId, 100, 0)
        val event = audit.events.single()
        assertEquals(com.openlattice.chronicle.auditing.AuditEventType.PARTICIPANT_DATA_ACCESS, event.eventType)
        assertEquals(studyId, event.study)
        assertEquals(true, event.data["success"])
        assertEquals(true, event.data["accessedPHI"])
        TestSecurityUtils.clearSecurityContext()
    }

    @Test fun alertReadPermissionCannotAcknowledgeOrClear() {
        val study = UUID.randomUUID()
        val alert = UUID.randomUUID()
        TestSecurityUtils.setupAuthorizedResearcher(authorizationManager)
        try {
            Mockito.`when`(studyService.getStudyId(study)).thenReturn(study)
            val page = ParticipantAlertPage(emptyList(), null)
            Mockito.`when`(studyComplianceManager.getParticipantAlerts(study, 100, 0)).thenReturn(page)
            assertEquals(page, controller.getParticipantAlerts(study))
            org.junit.Assert.assertThrows(com.geekbeast.controllers.exceptions.ForbiddenException::class.java) {
                controller.acknowledgeParticipantAlert(study, alert)
            }
            org.junit.Assert.assertThrows(com.geekbeast.controllers.exceptions.ForbiddenException::class.java) {
                controller.clearParticipantAlert(study, alert)
            }
            verify(studyComplianceManager).getParticipantAlerts(study, 100, 0)
            Mockito.verifyNoMoreInteractions(studyComplianceManager)
            assertEquals(true, audit.events.single().data["accessedPHI"])
        } finally {
            TestSecurityUtils.clearSecurityContext()
        }
    }

    @Test fun alertWritesUseAuthenticatedActorAndNeverClearAnotherStudysAlert() {
        val study = UUID.randomUUID()
        val alert = UUID.randomUUID()
        TestSecurityUtils.setupSecurityContext()
        try {
            Mockito.`when`(authorizationManager.checkIfHasPermissions(
                kAny(), kAny(), org.mockito.kotlin.eq(EnumSet.of(Permission.WRITE)),
            )).thenReturn(true)
            Mockito.`when`(studyService.getStudyId(study)).thenReturn(study)
            Mockito.`when`(studyComplianceManager.acknowledgeParticipantAlert(study, alert, "test-user")).thenReturn(true)
            Mockito.`when`(studyComplianceManager.clearParticipantAlert(study, alert)).thenReturn(true)
            controller.acknowledgeParticipantAlert(study, alert)
            controller.clearParticipantAlert(study, alert)
            val missing = org.junit.Assert.assertThrows(ResponseStatusException::class.java) {
                controller.clearParticipantAlert(study, UUID.randomUUID())
            }
            assertEquals(HttpStatus.NOT_FOUND, missing.statusCode)
            assertEquals(2, audit.events.size)
        } finally {
            TestSecurityUtils.clearSecurityContext()
        }
    }

    @Test fun complianceCountsNeedReadAccessToEveryStudyAndRefuseLongLists() {
        val readable = UUID.randomUUID()
        val other = UUID.randomUUID()
        TestSecurityUtils.setupSecurityContext()
        try {
            Mockito.`when`(authorizationManager.checkIfHasPermissions(
                org.mockito.kotlin.eq(com.openlattice.chronicle.authorization.AclKey(readable)), kAny(), kAny(),
            )).thenReturn(true)
            Mockito.`when`(studyComplianceManager.getComplianceCounts(setOf(readable))).thenReturn(mapOf(readable to 3))
            assertEquals(mapOf(readable to 3), controller.getComplianceCounts(setOf(readable)))
            org.junit.Assert.assertThrows(com.geekbeast.controllers.exceptions.ForbiddenException::class.java) {
                controller.getComplianceCounts(setOf(readable, other))
            }
            val tooMany = (0..StudyComplianceApi.MAX_COUNT_STUDIES).map { UUID.randomUUID() }.toSet()
            val refused = org.junit.Assert.assertThrows(ResponseStatusException::class.java) {
                controller.getComplianceCounts(tooMany)
            }
            assertEquals(HttpStatus.BAD_REQUEST, refused.statusCode)
            Mockito.`when`(studyComplianceManager.getComplianceCounts(emptySet())).thenReturn(emptyMap())
            assertEquals(emptyMap<UUID, Int>(), controller.getComplianceCounts(null))
            verify(studyComplianceManager).getComplianceCounts(setOf(readable))
        } finally {
            TestSecurityUtils.clearSecurityContext()
        }
    }
}
