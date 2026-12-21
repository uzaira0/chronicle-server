package com.openlattice.chronicle.services.studies.tasks

import com.geekbeast.tasks.HazelcastFixedRateTask
import com.geekbeast.tasks.HazelcastTaskDependencies
import com.geekbeast.tasks.Task
import com.openlattice.chronicle.observability.ChronicleMetrics
import com.openlattice.chronicle.storage.rls.RLSRequestContext
import com.openlattice.chronicle.study.StudyComplianceManager
import org.slf4j.LoggerFactory
import java.util.concurrent.TimeUnit

/**
 * Hourly refresh of every study's participant alerts. The dashboard's Compliance page and the compliance counts read
 * what this writes; the server sends no message to anyone.
 *
 * @author Matthew Tamayo-Rios &lt;matthew@getmethodic.com&gt;
 */
public open class StudyComplianceHazelcastTask : HazelcastFixedRateTask<StudyComplianceHazelcastTaskDependencies> {
    internal companion object {
        private val logger = LoggerFactory.getLogger(StudyComplianceHazelcastTask::class.java)
    }

    override fun getInitialDelay(): Long = 0

    override fun getPeriod(): Long = 1

    override fun getTimeUnit(): TimeUnit = TimeUnit.HOURS

    override fun runTask(): Unit = runCatching {
        RLSRequestContext.withSystemContext {
            val studies = getDependency().studyComplianceManager.getAllNonCompliantStudies()
            logger.info("Refreshed participant alerts; {} studies have open alerts", studies.size)
        }
    }.onFailure {
        ChronicleMetrics.recordBackgroundTaskFailure(ChronicleMetrics.BackgroundTask.COMPLIANCE)
    }.getOrThrow()

    override fun getName(): String = Task.STUDY_COMPLIANCE_TASK.name

    override fun getDependenciesClass(): Class<out StudyComplianceHazelcastTaskDependencies> =
        StudyComplianceHazelcastTaskDependencies::class.java
}

public data class StudyComplianceHazelcastTaskDependencies(
    val studyComplianceManager: StudyComplianceManager,
) : HazelcastTaskDependencies
