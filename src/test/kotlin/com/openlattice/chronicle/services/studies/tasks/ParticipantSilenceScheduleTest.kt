package com.openlattice.chronicle.services.studies.tasks

import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito
import java.time.Duration
import java.time.OffsetDateTime

class ParticipantSilenceScheduleTest {
    private val task = StudyComplianceHazelcastTask()

    @Test
    fun alertScanLagIsAtMostOneHour() {
        val period = Duration.ofMillis(task.getTimeUnit().toMillis(task.getPeriod()))
        assertTrue("Proposed maximum scan lag is one hour. Actual period: $period", period <= Duration.ofHours(1))
    }

    @Test
    fun firstScanAlsoRunsWithinOneHourOfAnAnyTimeRestart() {
        val now = OffsetDateTime.parse("2026-11-30T14:01:00Z")
        Mockito.mockStatic(OffsetDateTime::class.java, Mockito.CALLS_REAL_METHODS).use { clock ->
            clock.`when`<OffsetDateTime> { OffsetDateTime.now() }.thenReturn(now)
            val delay = Duration.ofMillis(task.getTimeUnit().toMillis(task.getInitialDelay()))
            assertTrue("Proposed maximum startup lag is one hour. Actual restart delay: $delay", delay <= Duration.ofHours(1))
        }
    }

}
