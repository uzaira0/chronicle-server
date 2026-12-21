package com.openlattice.chronicle.services.enrollment

import com.openlattice.chronicle.generated.EnrollmentAttemptContracts
import com.openlattice.chronicle.services.studies.CollectionUploadRequest
import com.openlattice.chronicle.services.studies.StudyLimitsService
import com.openlattice.chronicle.services.studies.requireWritable
import com.openlattice.chronicle.services.upload.StorageIngest
import com.openlattice.chronicle.storage.StorageLayout
import com.openlattice.chronicle.storage.MobileCoverage
import com.openlattice.chronicle.storage.withTransaction
import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.databind.ObjectMapper
import com.geekbeast.controllers.exceptions.ResourceNotFoundException
import com.geekbeast.mappers.mappers.ObjectMappers
import com.geekbeast.postgres.streams.BasePostgresIterable
import com.geekbeast.postgres.streams.PreparedStatementHolderSupplier
import com.openlattice.chronicle.data.HardStop
import com.openlattice.chronicle.data.MobileParticipationStatus
import com.openlattice.chronicle.data.ParticipationStatus
import com.openlattice.chronicle.data.PurgeCutoff
import com.openlattice.chronicle.generated.ParticipantProcessingContracts
import com.openlattice.chronicle.ids.HazelcastIdGenerationService
import com.openlattice.chronicle.observability.ChronicleMetrics
import com.openlattice.chronicle.participants.Participant
import com.openlattice.chronicle.postgres.ResultSetAdapters
import com.openlattice.chronicle.services.candidates.CandidateManager
import com.openlattice.chronicle.sources.AndroidDevice
import com.openlattice.chronicle.i18n.Messages
import com.openlattice.chronicle.storage.ParticipantHistoryRepository
import com.openlattice.chronicle.sources.IOSDevice
import com.openlattice.chronicle.sources.SourceDevice
import com.openlattice.chronicle.sources.SourceDeviceType
import com.openlattice.chronicle.storage.ChroniclePostgresTables.Companion.DEVICES
import com.openlattice.chronicle.storage.ChroniclePostgresTables.Companion.ORGANIZATION_STUDIES
import com.openlattice.chronicle.storage.ChroniclePostgresTables.Companion.STUDIES
import com.openlattice.chronicle.storage.ChroniclePostgresTables.Companion.STUDY_PARTICIPANTS
import com.openlattice.chronicle.storage.ChroniclePostgresTables.Companion.STUDY_PARTICIPANTS_WITH_WITHDRAWALS
import com.openlattice.chronicle.storage.DeletionStudyFence
import com.openlattice.chronicle.storage.ParticipantCollectionGate
import com.openlattice.chronicle.storage.ParticipantErasureFence
import com.openlattice.chronicle.storage.PostgresColumns.Companion.CANDIDATE_ID
import com.openlattice.chronicle.storage.PostgresColumns.Companion.RANDOM_DEVICE_ID
import com.openlattice.chronicle.storage.PostgresColumns.Companion.DEVICE_TOKEN
import com.openlattice.chronicle.storage.PostgresColumns.Companion.ORGANIZATION_ID
import com.openlattice.chronicle.storage.PostgresColumns.Companion.PARTICIPANT_ID
import com.openlattice.chronicle.storage.PostgresColumns.Companion.PARTICIPATION_STATUS
import com.openlattice.chronicle.storage.PostgresColumns.Companion.STUDY_ID
import com.openlattice.chronicle.storage.StorageResolver
import com.openlattice.chronicle.storage.rls.RLSConnectionCustomizer
import com.openlattice.chronicle.study.StudyLifecycleStatus
import com.openlattice.chronicle.util.LogSanitizer
import com.openlattice.chronicle.util.SqlFailures
import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.security.access.AccessDeniedException
import org.springframework.stereotype.Service
import org.springframework.web.server.ResponseStatusException
import java.sql.Connection
import java.sql.ResultSet
import java.sql.SQLException
import java.time.OffsetDateTime
import java.util.*

/**
 * @author alfoncenzioka &lt;alfonce@openlattice.com&gt;
 * @author Matthew Tamayo-Rios &lt;matthew@openlattice.com&gt;
 */
@Suppress("DEPRECATION")
@Service
public open class EnrollmentService(
    private val storageResolver: StorageResolver,
    // reason: DI-injected dependency retained as part of the service's Spring bean wiring
    @Suppress("UnusedPrivateProperty")
    private val idGenerationService: HazelcastIdGenerationService,
    private val candidateManager: CandidateManager,
) : EnrollmentManager {

    public companion object {
        private val logger = LoggerFactory.getLogger(EnrollmentService::class.java)
        private const val UNIQUE_VIOLATION_SQL_STATE = "23505"
        private val DEVICES_COLS = DEVICES.columns.joinToString(",") { it.name }
        private const val DISABLED_PUSH_DEVICE_TOKEN = ""
        // Keep push tokens out of stored device metadata.
        public abstract class AndroidDeviceStorageMixIn {
            @get:JsonIgnore public abstract val fcmRegistrationToken: String
        }

        public abstract class IOSDeviceStorageMixIn {
            @get:JsonIgnore public abstract val apnDeviceToken: String
        }

        private val storageMapper: ObjectMapper = ObjectMappers.newJsonMapper().apply {
            addMixIn(AndroidDevice::class.java, AndroidDeviceStorageMixIn::class.java)
            addMixIn(IOSDevice::class.java, IOSDeviceStorageMixIn::class.java)
        }

        public fun serializeForStorage(sourceDevice: SourceDevice): String {
            return storageMapper.writeValueAsString(sourceDevice)
        }

        /**
         * 1. study id
         * 2. random device id
         * 3. participant id
         * 4. device type
         * 5. source device (jsonb)
         * 6. deprecated push device token; intentionally stored blank because this deployment
         *    does not use Firebase/APN push identifiers.
         */
        internal fun insertDeviceSql(modern: Boolean) = """
            INSERT INTO ${DEVICES.name} ($DEVICES_COLS${if (modern) ", model, os_version" else ""})
            VALUES (?,?,?,?,?::jsonb,?${if (modern) ",?,?" else ""})
            ON CONFLICT (${STUDY_ID.name}, ${RANDOM_DEVICE_ID.name}) DO UPDATE SET ${DEVICE_TOKEN.name} = EXCLUDED.${DEVICE_TOKEN.name}
            RETURNING ${RANDOM_DEVICE_ID.name}${if (modern) ", OLD.random_device_id IS NULL" else ""}
        """

        /**
         * 1. study id
         * 2. participant id
         * 3. random device id
         */
        private val COUNT_RANDOM_DEVICE_ID = """
            SELECT count(*) FROM ${DEVICES.name}
                WHERE ${STUDY_ID.name} = ? AND ${PARTICIPANT_ID.name} = ? AND ${RANDOM_DEVICE_ID.name} = ?
        """.trimIndent()


        internal val PARTICIPANT_LIMIT_SQL = """
            SELECT participant_limit FROM study_limits
            WHERE study_id = ? AND participant_limit IS NOT NULL FOR UPDATE
        """.trimIndent()

        /** The caller holds a shared study lock so that even a previously unlimited study cannot change under us. */
        internal fun requireParticipantLimit(connection: Connection, studyId: UUID, participantId: String, restoring: Boolean = false) {
            val limit = connection.prepareStatement(PARTICIPANT_LIMIT_SQL).use { ps ->
                ps.setObject(1, studyId)
                ps.executeQuery().use { rows ->
                    if (!rows.next()) return
                    (rows.getObject(1) as? Number)?.toInt() ?: return
                }
            }
            // Read again after the lock wait. Count every other device holder so retries cannot use a second place.
            if (StudyLimitsService.enrolledParticipants(connection, studyId, excluding = participantId) < limit) return
            // A status change without a device does not use a place until a phone actually enrolls.
            if (restoring && !hasDevice(connection, studyId, participantId)) return
            throw EnrollmentAttemptEndedException(
                HttpStatus.CONFLICT, Messages.get("error.enrollment.participantLimitReached"),
                EnrollmentAttemptContracts.PARTICIPANT_LIMIT_REACHED_CODE,
            )
        }

        private fun hasDevice(connection: Connection, studyId: UUID, participantId: String): Boolean =
            connection.prepareStatement("SELECT 1 FROM ${DEVICES.name} WHERE study_id = ? AND participant_id = ?").use { ps ->
                ps.setObject(1, studyId)
                ps.setString(2, participantId)
                ps.executeQuery().use { it.next() }
            }

        private val COUNT_STUDY_PARTICIPANTS = """
            SELECT count(*) FROM ${STUDY_PARTICIPANTS.name} WHERE ${STUDY_ID.name} = ? AND ${PARTICIPANT_ID.name} = ?
        """.trimIndent()

        /**
         * 1. study id
         * 2. participant id
         * 3. candidate id
         * 4. participation status
         */
        private val INSERT_PARTICIPANT = """
            INSERT INTO ${STUDY_PARTICIPANTS.name} (${STUDY_ID.name},${PARTICIPANT_ID.name},${CANDIDATE_ID.name},${PARTICIPATION_STATUS.name}) VALUES (?,?,?,?)
        """.trimIndent()

        /**
         * 1. study id
         * 2. participant id
         */
        private val GET_PARTICIPANT = """
            SELECT * FROM $STUDY_PARTICIPANTS_WITH_WITHDRAWALS WHERE ${STUDY_ID.name} = ? AND ${PARTICIPANT_ID.name} = ?
        """.trimIndent()

        /**
         * 1. study id
         * 2. participant id
         */
        private val GET_PARTICIPATION_STATUS = """
            SELECT ${PARTICIPATION_STATUS.name} FROM ${STUDY_PARTICIPANTS.name} WHERE ${STUDY_ID.name} = ? AND ${PARTICIPANT_ID.name} = ?
        """.trimIndent()

        /**
         * 1. study id, 2. participant id, 3. study id, 4. participant id.
         * A participant or study erasure that is quarantined, held, failed, erasing or completed
         * reads as erased; a collected-data purge does not. The hard stop columns come from the same row.
         */
        private val GET_DEVICE_PARTICIPATION_STATUS = """
            SELECT chronicle_has_participant_erasure(?::uuid, ?::text) AS erased, clock_timestamp() AS server_time,
                   participant.${PARTICIPATION_STATUS.name}, participant.hard_stop_generation, participant.hard_stopped_at
            FROM (SELECT 1) one LEFT JOIN LATERAL (
                SELECT CASE WHEN participant.processing_blocked_at IS NOT NULL
                                  AND participant.${PARTICIPATION_STATUS.name} IN (
                                      '${ParticipationStatus.ENROLLED.name}', '${ParticipationStatus.PAUSED.name}',
                                      '${ParticipationStatus.COLLECTION_COMPLETED.name}')
                            THEN '${ParticipationStatus.PAUSED.name}'
                            WHEN (study.lifecycle_status <> '${StudyLifecycleStatus.ACTIVE.name}' OR least(limits.study_ends, limits.data_expires) <= now())
                                  AND participant.${PARTICIPATION_STATUS.name} = '${ParticipationStatus.ENROLLED.name}'
                            THEN '${ParticipationStatus.PAUSED.name}' ELSE participant.${PARTICIPATION_STATUS.name}
                       END AS ${PARTICIPATION_STATUS.name},
                       participant.hard_stop_generation, participant.hard_stopped_at
                FROM ${STUDY_PARTICIPANTS.name} participant
                JOIN ${STUDIES.name} study USING (${STUDY_ID.name})
                LEFT JOIN study_limits limits ON limits.study_id = study.study_id
                WHERE participant.${STUDY_ID.name} = ? AND participant.${PARTICIPANT_ID.name} = ?
            ) participant ON true
        """.trimIndent()

        /**
         * 1. study id
         */
        private val GET_STUDY_PARTICIPANTS = """
            SELECT * FROM $STUDY_PARTICIPANTS_WITH_WITHDRAWALS WHERE ${STUDY_ID.name} = ?
        """.trimIndent()

        /**
         * 1. study id
         */
        private val COUNT_STUDY = """
            SELECT count(*) FROM ${STUDIES.name} WHERE ${STUDY_ID.name} = ?
        """.trimIndent()

        /**
         * 1. study id
         */
        private val GET_ORGANIZATION_ID_FOR_STUDY = """
            SELECT ${ORGANIZATION_ID.name} FROM ${ORGANIZATION_STUDIES.name} WHERE ${STUDY_ID.name} = ? LIMIT 1
        """.trimIndent()

    }

    override fun registerDevice(
        studyId: UUID,
        participantId: String,
        randomDeviceId: UUID,
        sourceDevice: SourceDevice,
    ): UUID {
        val participantRef = LogSanitizer.stableFingerprint(participantId, "participant")
        logger.info(
            "attempting to register data source - studyId = {}, participantRef = {}, dataSourceId = {}",
            studyId,
            participantRef,
            randomDeviceId
        )

        val knownParticipant = storageResolver.getPlatformStorage().connection.use { connection ->
            ParticipantErasureFence.requireReusable(connection, studyId, participantId)
            isKnownParticipant(connection, studyId, participantId)
        }

        if (!knownParticipant) {
            logger.error(
                "unknown participant, unable to register datasource - studyId = {}, participantRef = {}, dataSourceId = {}",
                studyId,
                participantRef,
                randomDeviceId
            )
            throw AccessDeniedException("unknown participant, unable to register datasource")
        }


        val resolvedRandomDeviceId = when (sourceDevice) {
            is AndroidDevice -> registerDeviceOrGetId(
                studyId,
                participantId,
                SourceDeviceType.Android,
                randomDeviceId,
                sourceDevice,
            )

            is IOSDevice -> registerDeviceOrGetId(
                studyId,
                participantId,
                SourceDeviceType.Ios,
                randomDeviceId,
                sourceDevice,
            )

            else -> throw UnsupportedOperationException("${sourceDevice.javaClass.name} is not a supported datasource.")
        }

        // Shared self-host monitoring needs the aggregate rate, never a study identifier.
        ChronicleMetrics.enrollmentTotal.inc()

        return resolvedRandomDeviceId
    }

    private fun registerDeviceOrGetId(
        studyId: UUID,
        participantId: String,
        deviceType: SourceDeviceType,
        randomDeviceId: UUID,
        sourceDevice: SourceDevice,
    ): UUID {
        val hds = storageResolver.getPlatformStorage()
        val strippedDeviceJson = serializeForStorage(sourceDevice)
        return hds.connection.use { connection ->
            connection.withTransaction {
                DeletionStudyFence.shared(connection, studyId)
                ParticipantErasureFence.requireReusable(connection, studyId, participantId)
                ParticipantCollectionGate(connection).requireActive(studyId)
                requireParticipantLimit(connection, studyId, participantId)
                val modern = StorageLayout.isModern(connection)
                val (result, inserted) = connection.prepareStatement(insertDeviceSql(modern)).use { ps ->
                    ps.setObject(1, studyId)
                    ps.setObject(2, randomDeviceId)
                    ps.setString(3, participantId)
                    ps.setString(4, deviceType.name)
                    ps.setString(5, strippedDeviceJson)
                    ps.setString(6, DISABLED_PUSH_DEVICE_TOKEN)
                    if (modern) {
                        val (model, version) = when (sourceDevice) {
                            is IOSDevice -> sourceDevice.model to sourceDevice.version
                            is AndroidDevice -> sourceDevice.model to sourceDevice.osVersion
                            else -> error("Unsupported device")
                        }
                        ps.setString(7, model)
                        ps.setString(8, version)
                    }
                    ps.executeQuery().use { rs ->
                        check(rs.next()) { "INSERT RETURNING produced no result" }
                        rs.getObject(RANDOM_DEVICE_ID.name, UUID::class.java) to (modern && rs.getBoolean(2))
                    }
                }
                val sharedDevice = when (sourceDevice) {
                    is AndroidDevice -> sourceDevice.sharedDevice
                    is IOSDevice -> sourceDevice.sharedDevice
                    else -> null
                }
                if (modern && inserted && sharedDevice != null) {
                    ParticipantHistoryRepository(connection).recordSharedDevice(
                        studyId, participantId, result, deviceType, sharedDevice, OffsetDateTime.now(),
                    )
                }
                if (modern && sourceDevice is IOSDevice) {
                    val request = CollectionUploadRequest(studyId, participantId, result, null, null)
                    StorageIngest.fromHttp(connection, request).receipt(15, 1, 1, if (inserted) 1 else 0)
                }
                connection.commit()
                result
            }
        }
    }

    override fun registerParticipant(
        connection: Connection,
        studyId: UUID,
        participantId: String,
        candidateId: UUID,
        participationStatus: ParticipationStatus,
    ) {
        participationStatus.requireWritable()
        DeletionStudyFence.shared(connection, studyId)
        ParticipantErasureFence.requireReusable(connection, studyId, participantId)
        ParticipantCollectionGate(connection).requireActive(studyId)
        connection.prepareStatement(INSERT_PARTICIPANT).use { ps ->
            ps.setObject(1, studyId)
            ps.setString(2, participantId)
            ps.setObject(3, candidateId)
            ps.setString(4, participationStatus.name)
            try {
                ps.executeUpdate()
            } catch (exception: SQLException) {
                if (exception.sqlState == UNIQUE_VIOLATION_SQL_STATE) {
                    throw ParticipantAlreadyRegisteredException(SqlFailures.sanitize(exception))
                }
                throw SqlFailures.sanitize(exception)
            }
        }
    }

    override fun isKnownDatasource(
        studyId: UUID,
        participantId: String,
        randomDeviceId: UUID,
    ): Boolean {
        val hds = storageResolver.getPlatformStorage()

        return hds.connection.use { connection ->
            connection.prepareStatement(COUNT_RANDOM_DEVICE_ID).use { ps ->
                ps.setObject(1, studyId)
                ps.setString(2, participantId)
                ps.setObject(3, randomDeviceId)
                ps.executeQuery().use { rs ->
                    check(rs.next()) { "No count returned for study=$studyId, participant=$participantId, randomDeviceId=$randomDeviceId" }
                    ResultSetAdapters.count(rs) > 0 //could also check equal to one, but unique index exists in db
                }
            }
        }
    }

    override fun isKnownParticipant(studyId: UUID, participantId: String): Boolean {
        val hds = storageResolver.getPlatformStorage()

        return hds.connection.use { connection ->
            isKnownParticipant(connection, studyId, participantId)
        }
    }

    private fun isKnownParticipant(connection: Connection, studyId: UUID, participantId: String): Boolean {
        return connection.prepareStatement(COUNT_STUDY_PARTICIPANTS).use { ps ->
            ps.setObject(1, studyId)
            ps.setString(2, participantId)
            ps.executeQuery().use { rs ->
                check(rs.next()) { "No count returned for study=$studyId, participant=$participantId" }
                ResultSetAdapters.count(rs) > 0 //could also check equal to one, but unique index exists in db
            }
        }
    }

    override fun getParticipant(studyId: UUID, participantId: String): Participant {
        val hds = storageResolver.getPlatformStorage()

        val participant = hds.connection.use { connection ->
            connection.prepareStatement(GET_PARTICIPANT).use { ps ->
                ps.setObject(1, studyId)
                ps.setString(2, participantId)
                ps.executeQuery().use { rs ->
                    check(rs.next()) { "No row returned for study=$studyId, participant=$participantId" }
                    ResultSetAdapters.participant(rs)
                }
            }
        }
        return participant.copy(candidate = candidateManager.getCandidate(requireNotNull(participant.candidate.id)))
    }

    override fun getParticipationStatus(
        studyId: UUID,
        participantId: String,
    ): ParticipationStatus {
        logger.info(
            "getting participation status - studyId = {}, participantRef = {}",
            studyId,
            LogSanitizer.stableFingerprint(participantId, "participant"),
        )

        val hds = storageResolver.getPlatformStorage()

        return hds.connection.use { connection ->
            connection.prepareStatement(GET_PARTICIPATION_STATUS).use { ps ->
                ps.setObject(1, studyId)
                ps.setString(2, participantId)
                ps.executeQuery().use {
                    check(it.next()) { "No row returned for study=$studyId, participant=$participantId" }
                    ResultSetAdapters.participantStatus(it)
                }
            }
        }
    }

    /**
     * Reads past the deletion-quarantine RLS policy (the MobileWithdrawalIntentBinder pattern): a
     * collected-data purge hides the row but keeps the enrollment, so the phone must keep collecting.
     */
    override fun getDeviceParticipationStatus(studyId: UUID, participantId: String): ParticipationStatus =
        readDeviceStatus(studyId, participantId, keyId = null).participationStatus

    /** Closed capture windows and their database clock reference. */
    override fun getDeviceCollectionStatus(studyId: UUID, participantId: String, keyId: UUID): MobileParticipationStatus =
        readDeviceStatus(studyId, participantId, keyId)

    private fun readDeviceStatus(studyId: UUID, participantId: String, keyId: UUID?): MobileParticipationStatus =
        storageResolver.getPlatformStorage().connection.use { connection ->
            val ownsTransaction = connection.autoCommit
            connection.withTransaction(ownsTransaction = ownsTransaction, rollbackOnSuccess = true) {
                // One snapshot for the status and its capture windows: a pause or resume committing between the two
                // reads must not publish a status with the other state's windows.
                if (ownsTransaction) connection.createStatement().use {
                    it.execute("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ, READ ONLY")
                }
                RLSConnectionCustomizer.withWithdrawalEnrollmentContext(connection) {
                    val modern = StorageLayout.isModern(connection)
                    val query = if (modern) {
                        GET_DEVICE_PARTICIPATION_STATUS.replace("limits.study_ends", "limits.study_ends_at")
                            .replace("limits.data_expires", "limits.data_expires_at")
                    } else GET_DEVICE_PARTICIPATION_STATUS
                    connection.prepareStatement(query).use { ps ->
                        ps.setObject(1, studyId)
                        ps.setString(2, participantId)
                        ps.setObject(3, studyId)
                        ps.setString(4, participantId)
                        ps.executeQuery().use {
                            check(it.next()) { "Device participation status returned no result" }
                            mobileStatus(it, connection, studyId, participantId, keyId, modern)
                        }
                    }
                }
            }.also {
                if (ownsTransaction && keyId != null && it.participationStatus != ParticipationStatus.ERASED) {
                    MobileCoverage.capture(connection, upload = false)
                }
            }
        }

    private fun mobileStatus(
        row: ResultSet, connection: Connection, studyId: UUID, participantId: String, keyId: UUID?, modern: Boolean,
    ): MobileParticipationStatus {
        val status = when {
            row.getBoolean("erased") -> ParticipationStatus.ERASED
            row.getString(PARTICIPATION_STATUS.name) == null ->
                error("No row returned for study=$studyId, participant=$participantId")
            else -> ResultSetAdapters.participantStatus(row)
        }
        val serverTime = row.getObject("server_time", OffsetDateTime::class.java)
        val published = keyId != null && status != ParticipationStatus.ERASED
        return MobileParticipationStatus(status, serverTime,
            if (published) ParticipantCollectionGate(connection).captureWindows(studyId, participantId)
            else emptyList(),
            row.getObject("hard_stopped_at", OffsetDateTime::class.java)?.takeIf { published }
                ?.let { at -> HardStop(row.getLong("hard_stop_generation"), at) },
            iosUserIdentificationClockReversal = true.takeIf { published },
            purgeCutoff = if (published && modern) {
                currentPurgeCutoff(connection, studyId, participantId, keyId)
            } else null)
    }

    override fun getStudyParticipants(studyId: UUID): Set<Participant> {
        val hds = storageResolver.getPlatformStorage()
        return BasePostgresIterable(
            PreparedStatementHolderSupplier(hds, GET_STUDY_PARTICIPANTS) { ps ->
                ps.setObject(1, studyId)
            }
        ) { ResultSetAdapters.participant(it) }.toSet()
    }

    override fun studyExists(studyId: UUID): Boolean {
        val hds = storageResolver.getPlatformStorage()
        return hds.connection.use { connection ->
            connection.prepareStatement(COUNT_STUDY).use { ps ->
                ps.setObject(1, studyId)
                ps.executeQuery().use { rs ->
                    check(rs.next()) { "No count returned for study=$studyId" }
                    ResultSetAdapters.count(rs) > 0
                }
            }
        }
    }

    // reason: nesting is the inherent connection.use/prepareStatement.use/executeQuery.use JDBC
    // resource scaffolding around the single-row lookup
    @Suppress("NestedBlockDepth")
    override fun getOrganizationIdForStudy(studyId: UUID): UUID {
        val hds = storageResolver.getPlatformStorage()
        return hds.connection.use { connection ->
            connection.prepareStatement(GET_ORGANIZATION_ID_FOR_STUDY).use { ps ->
                ps.setObject(1, studyId)
                ps.executeQuery().use { rs ->
                    if (rs.next()) {
                        rs.getObject(ORGANIZATION_ID.name, UUID::class.java)
                    } else {
                        throw ResourceNotFoundException("Unable to find organization for study=$studyId")
                    }
                }
            }
        }
    }

}

/**
 * A registration of a participant ID the study already has. The dashboard acts on the code, so a duplicate is never
 * mistaken for another refusal; the sanitized database failure stays the cause, out of the response body.
 */
public class ParticipantAlreadyRegisteredException(cause: Throwable) :
    ResponseStatusException(HttpStatus.CONFLICT, "Participant is already registered for this study", cause) {
    public val code: String = ParticipantProcessingContracts.PARTICIPANT_ALREADY_REGISTERED_CODE
}

/** Recheck the credential in the same snapshot as participation and capture windows. */
internal fun currentPurgeCutoff(
    connection: Connection, studyId: UUID, participantId: String, keyId: UUID,
): PurgeCutoff? = connection.prepareStatement(
    """
    SELECT cutoff.erasure_operation_id, cutoff.cutoff_at
    FROM participant_purge_cutoffs cutoff
    JOIN api_keys credential ON credential.study_id = cutoff.study_id
     AND cutoff.participant_block_token = chronicle_participant_block_token(credential.study_id, credential.participant_id)
    WHERE credential.study_id = ? AND credential.participant_id = ? AND credential.key_id = ?
      AND credential.random_device_id IS NOT NULL AND NOT credential.is_revoked AND credential.expires_at > now()
      AND public.chronicle_purge_durable(cutoff.erasure_operation_id, cutoff.study_id,
                                         cutoff.participant_block_token, cutoff.cutoff_at)
    """.trimIndent(),
).use { statement ->
    statement.setObject(1, studyId)
    statement.setString(2, participantId)
    statement.setObject(3, keyId)
    statement.executeQuery().use { rows ->
        if (rows.next()) PurgeCutoff(rows.getObject(1, UUID::class.java), rows.getObject(2, OffsetDateTime::class.java))
        else null
    }
}
