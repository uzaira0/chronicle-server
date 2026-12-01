package com.openlattice.chronicle.services.studies.tasks

import com.openlattice.chronicle.storage.withTransaction
import com.openlattice.chronicle.observability.ChronicleMetrics
import com.geekbeast.tasks.HazelcastFixedRateTask
import com.geekbeast.tasks.HazelcastTaskDependencies
import com.geekbeast.tasks.Task
import com.geekbeast.util.StopWatch
import com.openlattice.chronicle.authorization.principals.Principals
import com.openlattice.chronicle.notifications.DeliveryType
import com.openlattice.chronicle.notifications.NotificationType
import com.openlattice.chronicle.notifications.StudyNotificationSettings
import com.openlattice.chronicle.services.notifications.NotificationManager
import com.openlattice.chronicle.services.notifications.ResearcherNotification
import com.openlattice.chronicle.study.ComplianceViolation
import com.openlattice.chronicle.study.StudyComplianceManager
import com.openlattice.chronicle.services.studies.StudyManager
import com.openlattice.chronicle.storage.StorageResolver
import com.openlattice.chronicle.storage.rls.RLSRequestContext
import com.openlattice.chronicle.study.StudySettingType
import com.openlattice.chronicle.util.LogSanitizer
import org.slf4j.LoggerFactory
import java.util.*
import java.util.concurrent.TimeUnit

/**
 *
 * @author Matthew Tamayo-Rios &lt;matthew@getmethodic.com&gt;
 */
public open class StudyComplianceHazelcastTask : HazelcastFixedRateTask<StudyComplianceHazelcastTaskDependencies> {
    internal companion object {
        private val logger = LoggerFactory.getLogger(StudyComplianceHazelcastTask::class.java)

        internal fun complianceLogSummary(
            participantViolations: Map<String, List<ComplianceViolation>>
        ): String {
            val violationCount = participantViolations.values.sumOf { violations -> violations.size }
            val participantRefs = LogSanitizer.stableFingerprints(
                participantViolations.keys,
                prefix = "participant",
            )
            return "participantCount=${participantViolations.size}, " +
                "violationCount=$violationCount, participantRefs=$participantRefs"
        }
    }

    override fun getInitialDelay(): Long = 0

    override fun getPeriod(): Long = 1

    override fun getTimeUnit(): TimeUnit = TimeUnit.HOURS

    override fun runTask(): Unit = runCatching {
        RLSRequestContext.withSystemContext {
            logger.info("Running study compliance task.")
            StopWatch("Processing notification for non-compliant study participants").run {
                val nonCompliantStudies = getDependency().studyComplianceManager.getAllNonCompliantStudies()
                notifyNonCompliantStudies(nonCompliantStudies)
            }
        }
    }.onFailure {
        ChronicleMetrics.recordBackgroundTaskFailure(ChronicleMetrics.BackgroundTask.COMPLIANCE)
    }.getOrThrow()

    // Persistence failures propagate to both manual trigger endpoints.
    @Suppress("TooGenericExceptionCaught")
    public fun notifyNonCompliantStudies(nonCompliantStudies: Map<UUID, Map<String, List<ComplianceViolation>>>) {
        val studyService = getDependency().studyService
        val storageResolver = getDependency().storageResolver
        val notificationService = getDependency().notificationService
        //For each study look up research contact email
        nonCompliantStudies.forEach { (studyId, participantViolations) ->
            val study = studyService.getStudy(studyId)
            if (!study.getNotifyResearchers()) return@forEach
            val phoneNumbers = (study.settings[StudySettingType.Notifications] as? StudyNotificationSettings)
                ?.researcherPhoneNumbers?.split(",")?.map(String::trim)?.filter(String::isNotEmpty)?.toSet().orEmpty()
            if (phoneNumbers.isEmpty() || participantViolations.isEmpty()) return@forEach
            logger.info(
                "Queueing compliance notifications for study {} ({})",
                studyId,
                complianceLogSummary(participantViolations),
            )
            val researcherNotifications = participantViolations.keys.map { participantId ->
                ResearcherNotification(
                    emptySet(),
                    phoneNumbers,
                    NotificationType.PASSIVE_DATA_COLLECTION_COMPLIANCE,
                    EnumSet.of(DeliveryType.SMS),
                    "Compliance violations for ${study.title} ($studyId)",
                    "Chronicle has a participant upload warning. Open the study's Compliance report in your dashboard to review it.",
                    participantId = participantId,
                )
            }
            storageResolver.getPlatformStorage().connection.use { connection ->
                try {
                    connection.withTransaction {
                        notificationService.sendResearcherNotifications(
                            connection,
                            studyId,
                            researcherNotifications,
                            false,
                            Principals.getChroniclePrincipal()
                        )
                        connection.commit()
                    }
                } catch (ex: Exception) {
                    logger.info("Unable to send notifications.", ex)
                    throw ex
                }
            }
        }
    }

    override fun getName(): String = Task.STUDY_COMPLIANCE_TASK.name

    override fun getDependenciesClass(): Class<out StudyComplianceHazelcastTaskDependencies> =
        StudyComplianceHazelcastTaskDependencies::class.java
}

public data class StudyComplianceHazelcastTaskDependencies(
    val studyComplianceManager: StudyComplianceManager,
    val studyService: StudyManager,
    val storageResolver: StorageResolver,
    val notificationService: NotificationManager,
) : HazelcastTaskDependencies
