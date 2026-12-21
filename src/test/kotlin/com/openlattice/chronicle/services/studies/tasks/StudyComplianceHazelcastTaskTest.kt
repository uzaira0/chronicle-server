package com.openlattice.chronicle.services.studies.tasks

import com.openlattice.chronicle.study.StudyComplianceManager
import org.junit.Assert.assertEquals
import org.junit.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoMoreInteractions
import org.mockito.kotlin.whenever

class StudyComplianceHazelcastTaskTest {
    @Test fun theHourlyTaskOnlyRefreshesAlertsAndHoldsNothingThatSendsMessages() {
        val compliance = mock<StudyComplianceManager>()
        whenever(compliance.getAllNonCompliantStudies()).thenReturn(emptyMap())
        val dependencies = StudyComplianceHazelcastTaskDependencies(compliance)
        val task = object : StudyComplianceHazelcastTask() { override fun getDependency() = dependencies }
        task.runTask()
        verify(compliance).getAllNonCompliantStudies()
        verifyNoMoreInteractions(compliance)
        assertEquals(
            listOf(StudyComplianceManager::class.java),
            StudyComplianceHazelcastTaskDependencies::class.java.declaredConstructors.single().parameterTypes.toList(),
        )
    }
}
