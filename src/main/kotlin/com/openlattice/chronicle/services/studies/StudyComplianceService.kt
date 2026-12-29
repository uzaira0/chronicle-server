package com.openlattice.chronicle.services.studies

import com.openlattice.chronicle.services.download.DataDownloadService
import com.geekbeast.postgres.PostgresArrays
import com.geekbeast.postgres.streams.BasePostgresIterable
import com.hazelcast.core.HazelcastInstance
import com.openlattice.chronicle.auditing.AuditingComponent
import com.openlattice.chronicle.auditing.AuditingManager
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.collection.CollectionPrivacyClass
import com.openlattice.chronicle.collection.CollectionSettings
import com.openlattice.chronicle.collection.CollectionSource
import com.openlattice.chronicle.collection.IosCollectionSource
import com.openlattice.chronicle.collection.collectionSettingsForFeatures
import com.openlattice.chronicle.data.ParticipationStatus
import com.openlattice.chronicle.hazelcast.HazelcastMap
import com.openlattice.chronicle.notifications.StudyNotificationSettings
import com.openlattice.chronicle.services.upload.UploadType
import com.openlattice.chronicle.sources.SourceDeviceType
import com.openlattice.chronicle.storage.ChroniclePostgresTables
import com.openlattice.chronicle.storage.ChroniclePostgresTables.Companion.DEVICES
import com.openlattice.chronicle.storage.PostgresColumns
import com.openlattice.chronicle.storage.PostgresColumns.Companion.PARTICIPANT_ID
import com.openlattice.chronicle.storage.PostgresColumns.Companion.STUDY_ID
import com.openlattice.chronicle.storage.PostgresEventTables
import com.openlattice.chronicle.storage.StorageResolver
import com.openlattice.chronicle.storage.recordTable
import com.openlattice.chronicle.storage.StreamingReadTransaction
import com.openlattice.chronicle.study.ComplianceViolation
import com.openlattice.chronicle.study.ParticipantAlertPage
import com.openlattice.chronicle.study.StudyComplianceManager
import com.openlattice.chronicle.study.UploadRefusalSummary
import com.openlattice.chronicle.study.StudyDuration
import com.openlattice.chronicle.study.StudyLifecycleStatus
import com.openlattice.chronicle.study.StudySetting
import com.openlattice.chronicle.study.StudySettingType
import com.openlattice.chronicle.study.ViolationReason
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import java.util.*

/**
 *
 * @author Matthew Tamayo-Rios &lt;matthew@getmethodic.com&gt;
 */
@Service
public open class StudyComplianceService(
    private val storageResolver: StorageResolver,
    override val auditingManager: AuditingManager,
    hazelcast: HazelcastInstance,
    /** `RELEASE_VERSION`, the release this deployment was bundled for; blank when it names none. */
    private val releaseVersion: String = "",
) : StudyComplianceManager, AuditingComponent {
    private val alerts = ParticipantAlerts(storageResolver)
    private val studies = HazelcastMap.STUDIES.getMap(hazelcast)
    private val quarantineAwareStudies = QuarantineAwareStudyCache(studies, StudyDeletionGuard(storageResolver))

    private data class ParticipantSource(
        val studyId: UUID,
        val participantId: String,
        val platform: SourceDeviceType,
        val deviceId: UUID?,
        val graceElapsed: Boolean,
    )

    private data class ReceiptScope(val studyId: UUID, val participantId: String, val deviceId: UUID? = null)

    public companion object {
        private val logger = LoggerFactory.getLogger(StudyComplianceService::class.java)

        internal fun activeParticipantSourcesSql(
            settings: Map<UUID, Map<StudySettingType, StudySetting>>,
            modern: Boolean = false,
        ): String {
            val ends = if (modern) "study_ends_at" else "study_ends"
            val revoked = if (modern) "is_revoked" else "revoked"
            val policies = settings.keys.joinToString { "('$it'::uuid, ${receiptInterval(it, settings)})" }
            return """
                WITH participants AS (
                    SELECT p.study_id, p.participant_id, p.updated_at, policy.grace
                    FROM study_participants p
                    JOIN studies s USING(study_id)
                    JOIN (VALUES $policies) policy(study_id, grace) USING(study_id)
                    LEFT JOIN study_limits limits USING(study_id)
                    WHERE p.participation_status = '${ParticipationStatus.ENROLLED}'
                      AND s.lifecycle_status = '${StudyLifecycleStatus.ACTIVE}'
                      AND p.processing_blocked_at IS NULL
                      AND (limits.$ends IS NULL OR limits.$ends > now())
                    ORDER BY p.study_id, p.participant_id COLLATE "C" LIMIT ? OFFSET ?
                ), sources AS (
                    SELECT p.*, d.device_type, d.random_device_id
                    FROM participants p LEFT JOIN ${DEVICES.name} d USING(study_id, participant_id)
                ), enrollment AS (
                    SELECT k.study_id, k.participant_id, k.random_device_id,
                           min(k.created_at) FILTER (WHERE NOT k.$revoked AND k.expires_at > now()) AS enrolled_at
                    FROM api_keys k JOIN sources USING(study_id, participant_id, random_device_id)
                    GROUP BY k.study_id, k.participant_id, k.random_device_id
                )
                SELECT p.study_id, p.participant_id, coalesce(p.device_type, '${SourceDeviceType.None}') AS device_type,
                       p.random_device_id,
                       (enrollment.study_id IS NULL OR enrollment.enrolled_at IS NOT NULL) AND
                           greatest(p.updated_at, enrollment.enrolled_at) < now() - p.grace AS grace_elapsed
                FROM sources p LEFT JOIN enrollment USING(study_id, participant_id, random_device_id)
            """.trimIndent()
        }

        /** A storage stage holding research rows, and the predicate selecting the accepted ones. */
        private data class ResearchStore(val table: String, val acceptedRows: String = "true")

        /**
         * Every storage stage whose rows show that a phone's research data reached the server: the tables of the
         * platform's sources (from the generated source catalog). Each records the server's receipt in `uploaded_at`.
         * An accepted Android usage or sensor upload waits in the buffer until the mover materializes it; rows the
         * sensor mover quarantined carry another type and do not count. Availability reports and diagnostics are not
         * research data.
         */
        private val RESEARCH_STORES: Map<SourceDeviceType, List<ResearchStore>> = mapOf(
            SourceDeviceType.Android to researchTables(AndroidCollectionSource.activeSources).map { ResearchStore(it) } +
                ResearchStore(ChroniclePostgresTables.UPLOAD_BUFFER.name,
                    "${PostgresColumns.UPLOAD_TYPE.name} IN (${UploadType.entries
                        .filter { it.countsAsResearchReceipt }.joinToString { "'${it.name}'" }})"),
            SourceDeviceType.Ios to researchTables(IosCollectionSource.activeSources).map { ResearchStore(it) },
        )

        private fun researchTables(sources: Collection<CollectionSource>): List<String> = sources
            .filter { it.privacyClass != CollectionPrivacyClass.OPERATIONAL_DIAGNOSTICS &&
                it.privacyClass != CollectionPrivacyClass.DEVICE_CAPABILITY }
            .mapNotNull { it.table }
            .distinct()

        private val ANDROID_APP_USAGE_STORES = listOf(
            ResearchStore(PostgresEventTables.CHRONICLE_USAGE_EVENTS.name, "app_package_name <> 'android'"),
            ResearchStore(ChroniclePostgresTables.UPLOAD_BUFFER.name, """
                upload_type = '${UploadType.Android}' AND EXISTS (
                    SELECT 1 FROM jsonb_array_elements(data) event WHERE event #>> '{app_package_name,value}' <> 'android'
                )
            """.trimIndent()),
        )

        // A receipt needs a surviving record. Bound the search by recent IDs, then verify
        // the exact upload and time because upload IDs need not arrive in timestamp order.
        private fun modernReceipts(stores: List<ResearchStore>, policies: String, deviceColumn: String): String {
            val records = stores.filterNot {
                it.table == ChroniclePostgresTables.UPLOAD_BUFFER.name || it.table == "android_sensor_data"
            }.joinToString(" OR ") { store ->
                """
                EXISTS (
                    SELECT FROM (
                        SELECT upload_id FROM public.${recordTable(store.table)}
                        WHERE stream_id = s.stream_id AND upload_id BETWEEN recent.lo AND recent.hi
                          AND ${store.acceptedRows}
                        ORDER BY record_id DESC OFFSET 0
                    ) stored
                    JOIN LATERAL (
                        SELECT device_id, received_at FROM public.uploads WHERE upload_id = stored.upload_id OFFSET 0
                    ) u ON u.device_id = d.device_id
                    WHERE u.received_at BETWEEN now() - policy.grace AND now()
                )
                """.trimIndent()
            }
            // Sensor removal rebuilds the watermark. It need not have an upload row.
            val sensors = if (stores.none { it.table == "android_sensor_data" }) "" else """
                UNION
                SELECT s.study_id::text, s.participant_id
                FROM public.stream_status st JOIN public.streams s USING (stream_id)
                JOIN public.sources src USING (source_id)
                JOIN policy USING (study_id)
                WHERE src.is_sensor AND st.last_stored_at BETWEEN now() - policy.grace AND now()
            """
            return """
                WITH policy(study_id, grace) AS (VALUES $policies)
                SELECT DISTINCT d.study_id::text AS study_id, d.participant_id$deviceColumn
                FROM public.devices d JOIN policy USING (study_id)
                CROSS JOIN LATERAL (
                    SELECT min(upload_id) AS lo, max(upload_id) AS hi FROM public.uploads
                    WHERE device_id = d.device_id AND received_at BETWEEN now() - policy.grace AND now()
                    HAVING count(*) > 0
                ) recent
                JOIN public.streams s ON s.device_id = d.device_id
                WHERE $records
                $sensors
            """.trimIndent()
        }

        /** An old capture received recently counts as an upload. iOS receipts retain their device scope. */
        internal fun recentResearchUploadsSql(
            platform: SourceDeviceType,
            settings: Map<UUID, Map<StudySettingType, StudySetting>>,
            androidAppUsageOnly: Boolean = false,
            modern: Boolean = false,
        ): String {
            val deviceColumn = if (platform == SourceDeviceType.Ios) ", random_device_id" else ""
            val stores = if (androidAppUsageOnly) ANDROID_APP_USAGE_STORES else RESEARCH_STORES.getValue(platform)
            // The V17 layout stores none of the separated types (their uploads are refused there).
            if (modern) {
                val policies = settings.keys.joinToString { "('$it'::uuid, ${receiptInterval(it, settings)})" }
                return modernReceipts(stores, policies, deviceColumn)
            }
            val windows = settings.keys.joinToString(" OR ") { studyId ->
                "(study_id = '$studyId' AND uploaded_at BETWEEN now() - ${receiptInterval(studyId, settings)} AND now())"
            }
            val stages = stores.filter { it.table !in DataDownloadService.PG19_ONLY_TABLES }
            return stages.joinToString(" UNION ") { store ->
                """
                SELECT DISTINCT study_id::text AS study_id, participant_id$deviceColumn
                FROM ${store.table}
                WHERE ${store.acceptedRows} AND ($windows)
                """.trimIndent()
            }
        }

        private fun receiptInterval(studyId: UUID, settings: Map<UUID, Map<StudySettingType, StudySetting>>): String {
            val window = getDurationPolicy(studyId, settings)
            return "'${window.years} years ${window.months} months ${window.days} days'::interval"
        }

        public fun getDurationPolicy(
            studyId: UUID,
            enabledStudiesSettings: Map<UUID, Map<StudySettingType, StudySetting>>,
        ): StudyDuration {
            return (enabledStudiesSettings
                .getValue(studyId)
                .getValue(StudySettingType.Notifications) as StudyNotificationSettings).noDataUploaded
        }
    }

    override fun getComplianceCounts(studyIds: Collection<UUID>): Map<UUID, Int> = alerts.counts(studyIds)

    override fun getParticipantAlerts(studyId: UUID, limit: Int, offset: Int): ParticipantAlertPage? =
        alerts.page(studyId, limit, offset)

    override fun acknowledgeParticipantAlert(studyId: UUID, alertId: UUID, researcherId: String): Boolean =
        alerts.acknowledge(studyId, alertId, researcherId)

    override fun clearParticipantAlert(studyId: UUID, alertId: UUID): Boolean = alerts.clear(studyId, alertId)

    override fun getUploadRefusals(studyId: UUID): UploadRefusalSummary = alerts.uploadRefusals(studyId, releaseVersion)

    override fun getStudyCompliancePage(studyId: UUID, limit: Int, offset: Int): com.openlattice.chronicle.study.StudyCompliancePage {
        val safeLimit = com.openlattice.chronicle.util.PaginationDefaults.clampLimit(limit)
        val safeOffset = com.openlattice.chronicle.util.PaginationDefaults.clampOffset(offset)
        val settings = getVisibleStudySettings(listOf(studyId))
        if (settings.isEmpty()) return com.openlattice.chronicle.study.StudyCompliancePage(emptyMap(), null)
        val candidates = getActiveStudyParticipants(settings, safeLimit + 1, safeOffset)
        val participantIds = candidates.map { it.participantId }.toSortedSet()
        val selected = participantIds.take(safeLimit).toSet()
        val page = candidates.filter { it.participantId in selected }
        return com.openlattice.chronicle.study.StudyCompliancePage(
            complianceViolations(settings, page),
            if (participantIds.size > safeLimit) safeOffset.toLong() + safeLimit else null,
        )
    }

    override fun getNonCompliantStudies(studies: Collection<UUID>): Map<UUID, Map<String, List<ComplianceViolation>>> {
        return if (studies.isEmpty()) mapOf() else getNonCompliantParticipantsByStudy(studies)

    }

    override fun getAllNonCompliantStudies(): Map<UUID, Map<String, List<ComplianceViolation>>> {
        return getNonCompliantParticipantsByStudy(emptyList())
    }

    private fun getNonCompliantParticipantsByStudy(studies: Collection<UUID>): Map<UUID, Map<String, List<ComplianceViolation>>> {
        logger.info("Getting non-compliant participants for the following studies: $studies")
        //Studies being empty in this function means that it will return all studies.
        val enabledStudiesSettings = getVisibleStudySettings(studies)
        if (enabledStudiesSettings.isEmpty()) {
            logger.info("No partcipants without data uploads in the specified timeframes.")
            return mapOf()
        }

        return alerts.refresh(enabledStudiesSettings)
            ?: complianceViolations(enabledStudiesSettings, getActiveStudyParticipants(enabledStudiesSettings))
    }

    private fun complianceViolations(
        settings: Map<UUID, Map<StudySettingType, StudySetting>>,
        activeParticipants: List<ParticipantSource>,
    ): Map<UUID, Map<String, List<ComplianceViolation>>> {
        val ready = activeParticipants.filter { it.graceElapsed }.groupBy { it.platform }
        val (androidUsage, androidOther) = ready[SourceDeviceType.Android].orEmpty().partition { source ->
            val collection = settings.getValue(source.studyId)[StudySettingType.DataCollection] as? CollectionSettings
            AndroidCollectionSource.USAGE_EVENTS in collection?.android?.effectiveRequiredSources().orEmpty()
        }
        val missing = missingReceipts(ready[SourceDeviceType.Ios].orEmpty(), settings) +
            missingReceipts(androidUsage, settings, androidAppUsageOnly = true) +
            missingReceipts(androidOther, settings) +
            ready[SourceDeviceType.None].orEmpty().map {
                it to ComplianceViolation(ViolationReason.NOT_ENROLLED, "No device is enrolled for this participant.")
            }
        return missing.groupBy { it.first.studyId }.mapValues { (_, entries) ->
            entries.groupBy({ it.first.participantId }, { it.second })
        }
    }

    private fun missingReceipts(
        sources: List<ParticipantSource>,
        settings: Map<UUID, Map<StudySettingType, StudySetting>>,
        androidAppUsageOnly: Boolean = false,
    ): List<Pair<ParticipantSource, ComplianceViolation>> {
        val platform = sources.firstOrNull()?.platform ?: return emptyList()
        val studyIds = sources.map { it.studyId }.toSet()
        val participants = sources.map { it.participantId }.toSet()
        val policies = settings.filterKeys { it in studyIds }
        fun receiptQuery(modern: Boolean): String {
            val sql = recentResearchUploadsSql(platform, policies, androidAppUsageOnly, modern)
            return "SELECT * FROM ($sql) receipts WHERE participant_id = ANY(?)"
        }
        val recent = BasePostgresIterable(
            StreamingReadTransaction(
                storageResolver.getEventStorageWithFlavor(), receiptQuery(false), 1024,
                modernSql = receiptQuery(true),
            ) { statement -> statement.setArray(1, PostgresArrays.createTextArray(statement.connection, participants)) }
        ) { rows ->
            ReceiptScope(
                UUID.fromString(rows.getString("study_id")),
                rows.getString("participant_id"),
                if (platform == SourceDeviceType.Ios) rows.getObject("random_device_id", UUID::class.java) else null,
            )
        }.toSet()
        return sources.distinctBy { it.receiptScope() }.filter { it.receiptScope() !in recent }.map { source ->
            val stream = when {
                platform == SourceDeviceType.Ios -> "Screen Time for iOS device ${source.deviceId}"
                androidAppUsageOnly -> "Android app usage"
                else -> "Android research data"
            }
            val window = getDurationPolicy(source.studyId, settings)
            source to ComplianceViolation(
                ViolationReason.NO_RECENT_DATA_UPLOADED,
                "$stream has no server receipt within the last ${window.years} years ${window.months} months ${window.days} days.",
            )
        }
    }

    private fun ParticipantSource.receiptScope(): ReceiptScope =
        ReceiptScope(studyId, participantId, deviceId.takeIf { platform == SourceDeviceType.Ios })

    private fun getActiveStudyParticipants(
        settings: Map<UUID, Map<StudySettingType, StudySetting>>, limit: Int = Int.MAX_VALUE, offset: Int = 0,
    ): List<ParticipantSource> = BasePostgresIterable(
        StreamingReadTransaction(
            storageResolver.getPlatformStorage(), activeParticipantSourcesSql(settings), 1024,
            modernSql = activeParticipantSourcesSql(settings, modern = true),
        ) {
            it.setInt(1, limit)
            it.setInt(2, offset)
        }
    ) { rows ->
        ParticipantSource(
            rows.getObject(STUDY_ID.name, UUID::class.java),
            rows.getString(PARTICIPANT_ID.name),
            SourceDeviceType.valueOf(rows.getString("device_type")),
            rows.getObject("random_device_id", UUID::class.java),
            rows.getBoolean("grace_elapsed"),
        )
    }.toList()

    /**
     * The read-only study map loads a study on a key read, not on a query: a study created after startup is missing
     * from `values(...)` until something reads its key. Read the keys (every study id from the database when
     * [studyIds] is empty) so new studies are judged too.
     */
    private fun getVisibleStudySettings(studyIds: Collection<UUID>): Map<UUID, Map<StudySettingType, StudySetting>> {
        val ids = studyIds.ifEmpty {
            storageResolver.getPlatformStorage().connection.use { connection ->
                connection.prepareStatement(StudyService.LOAD_STUDY_IDS).use { statement ->
                    statement.executeQuery().use { rows ->
                        buildSet { while (rows.next()) add(rows.getObject(STUDY_ID.name, UUID::class.java)) }
                    }
                }
            }
        }
        return quarantineAwareStudies.getAll(ids).associateBy({ it.id }, {
            collectionSettingsForFeatures(it.settings, it.modules.keys.map { feature -> feature.name }.toSet()) +
                (StudySettingType.Notifications to
                (it.settings[StudySettingType.Notifications] ?: StudyNotificationSettings("", it.title)))
        })
    }


}
