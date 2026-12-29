package com.openlattice.chronicle.storage.tasks

import com.openlattice.chronicle.observability.ChronicleMetrics
import com.openlattice.chronicle.services.studies.StudyManager
import com.openlattice.chronicle.storage.StorageResolver
import com.zaxxer.hikari.HikariDataSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test
import org.mockito.Mockito
import java.sql.SQLTransientConnectionException
import java.util.UUID
import java.util.concurrent.CancellationException

class RecalculateParticipantStatsFailureTest {
    /**
     * The twelve-hourly stats rebuild runs while Postgres is unreachable. The failure is counted on the
     * background-task failure metric the operator alerts on, and the scheduler thread is not killed by it.
     */
    @Test
    fun aRebuildThatCannotReachTheDatabaseIsCountedAndDoesNotEscapeTheScheduler() {
        val storageResolver = Mockito.mock(StorageResolver::class.java)
        Mockito.`when`(storageResolver.getDefaultEventStorage())
            .thenAnswer { throw SQLTransientConnectionException("HikariPool-1 - Connection is not available") }
        val dependencies = RecalculateParticipantStatsTaskDependencies(storageResolver, Mockito.mock(StudyManager::class.java))
        val task = object : RecalculateParticipantStatsTask() {
            override fun getDependency(): RecalculateParticipantStatsTaskDependencies = dependencies
        }
        val failures = ChronicleMetrics.backgroundTaskFailuresTotal
            .labels(ChronicleMetrics.BackgroundTask.PARTICIPANT_STATS.label)
        val before = failures.get()

        task.runTask()

        assertEquals(before + 1, failures.get(), 0.0)
        Mockito.verify(storageResolver).getDefaultEventStorage()
    }

    @Test
    fun cancellationStopsTheRebuildBeforeTheNextStudy() {
        val manager = Mockito.mock(StudyManager::class.java)
        val studies = listOf(UUID.randomUUID(), UUID.randomUUID())
        for (stop in listOf(InterruptedException(), CancellationException())) {
            val pool = Mockito.mock(HikariDataSource::class.java)
            Mockito.`when`(pool.connection).thenAnswer { throw stop }

            assertSame(stop, assertThrows(stop.javaClass) {
                RecalculateParticipantStatsTask().recalculateParticipantStats(manager, studies, pool)
            })
            Mockito.verify(pool).connection
        }
    }
}
