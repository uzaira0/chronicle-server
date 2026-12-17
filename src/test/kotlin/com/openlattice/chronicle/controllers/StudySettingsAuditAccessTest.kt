package com.openlattice.chronicle.controllers

import com.geekbeast.controllers.exceptions.ForbiddenException
import com.openlattice.chronicle.apikey.ApiKeyScope
import com.openlattice.chronicle.authorization.AclKey
import com.openlattice.chronicle.authorization.Permission
import com.openlattice.chronicle.authorization.StudyAuthorizationService
import com.openlattice.chronicle.authorization.aspects.StudyAuthorizationInterceptor
import com.openlattice.chronicle.filters.ApiKeyAuthenticationToken
import org.junit.After
import org.junit.Assert.assertThrows
import org.junit.Test
import org.mockito.Mockito
import org.mockito.kotlin.any
import org.springframework.aop.framework.ProxyFactory
import org.springframework.security.core.context.SecurityContextHolder
import java.util.UUID

internal class StudySettingsAuditAccessTest : StudyControllerFixture() {
    @After
    fun clear() = TestSecurityUtils.clearSecurityContext()

    @Test
    fun settingsAuditRequiresOwnershipOfTheRequestedStudyAndExcludesApiKeys() {
        val study = UUID.randomUUID()
        val other = UUID.randomUUID()
        val access = StudyAuthorizationService(authorizationManager, auditingManager)
        val endpoint = ProxyFactory(controller).apply {
            isProxyTargetClass = true
            addAdvisor(StudyAuthorizationInterceptor.advisor { access })
        }.proxy as StudyController

        TestSecurityUtils.setupSecurityContext(subject = "reader", admin = false)
        Mockito.`when`(authorizationManager.checkIfHasPermissions(any(), any(), any())).thenAnswer {
            it.getArgument<AclKey>(0) == AclKey(study) &&
                it.getArgument<Set<Permission>>(2) == setOf(Permission.READ)
        }
        assertThrows(ForbiddenException::class.java) { endpoint.getStudySettingsAudit(study, 50, 0) }

        TestSecurityUtils.setupSecurityContext(subject = "owner", admin = false)
        Mockito.`when`(authorizationManager.checkIfHasPermissions(any(), any(), any())).thenAnswer {
            it.getArgument<AclKey>(0) == AclKey(study)
        }
        assertThrows(ForbiddenException::class.java) { endpoint.getStudySettingsAudit(other, 50, 0) }
        val keyId = UUID.randomUUID()
        SecurityContextHolder.getContext().authentication = ApiKeyAuthenticationToken(
            principal = "apikey:$keyId",
            keyId = keyId,
            studyId = study,
            participantId = null,
            randomDeviceId = null,
            scope = ApiKeyScope.ADMIN,
            authorities = emptyList(),
        )
        assertThrows(ForbiddenException::class.java) { endpoint.getStudySettingsAudit(study, 50, 0) }
        Mockito.verifyNoInteractions(studySettingsAuditService)

        TestSecurityUtils.authenticate("owner")
        endpoint.getStudySettingsAudit(study, 50, 0)
        Mockito.verify(studySettingsAuditService).getAuditHistory(study, 50, 0)
    }
}
