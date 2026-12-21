package com.openlattice.chronicle.services.studies

import com.openlattice.chronicle.storage.prepareStudyStatement
import com.geekbeast.mappers.mappers.ObjectMappers
import com.geekbeast.postgres.PostgresArrays
import com.hazelcast.core.HazelcastInstance
import com.openlattice.chronicle.hazelcast.HazelcastMap
import com.openlattice.chronicle.postgres.ResultSetAdapters
import com.openlattice.chronicle.storage.ChroniclePostgresTables
import com.openlattice.chronicle.storage.ChroniclePostgresTables.Companion.STUDIES
import com.openlattice.chronicle.storage.ChroniclePostgresTables.Companion.STUDY_LIMITS
import com.openlattice.chronicle.storage.PostgresColumns.Companion.DATA_EXPIRES
import com.openlattice.chronicle.storage.PostgresColumns.Companion.STUDY_ENDS
import com.openlattice.chronicle.storage.PostgresColumns.Companion.STUDY_ID
import com.openlattice.chronicle.storage.StorageResolver
import com.openlattice.chronicle.storage.PinnedPlatformConnection
import com.openlattice.chronicle.study.StudyLifecycleStatus
import com.openlattice.chronicle.study.StudyLimits
import com.openlattice.chronicle.i18n.Messages
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException
import java.sql.Connection
import java.time.OffsetDateTime
import java.util.*

/**
 *
 * @author Matthew Tamayo-Rios &lt;matthew@openlattice.com&gt;
 */
public open class StudyLimitsService(
    private val storageResolver: StorageResolver,
    hazelcast: HazelcastInstance
) : StudyLimitsManager {
    internal companion object {
        private val mapper = ObjectMappers.newJsonMapper()

        private val STUDY_LIMITS_COLS = STUDY_LIMITS.columns.joinToString(",") { it.name }
        /**
         * 1. STUDY_ID
         * 2. STUDY_DURATION
         * 3. DATA_RETENTION
         * 4. STUDY_ENDS
         * 5. STUDY_DATA_EXPIRES
         * 6. PARTICIPANT_LIMIT
         */
        private val INSERT_STUDY_LIMITS = """
            INSERT INTO ${STUDY_LIMITS.name}($STUDY_LIMITS_COLS) VALUES(?,?::jsonb,?::jsonb,?,?,?)
        """.trimIndent()
        private val UPSERT_STUDY_LIMITS = INSERT_STUDY_LIMITS + " ON CONFLICT (${STUDY_ID.name}) DO UPDATE SET " +
            STUDY_LIMITS.columns.drop(1).joinToString(",") { "${it.name} = EXCLUDED.${it.name}" }
        private val ACTIVE_STUDY_END = """
            SELECT GREATEST(?::timestamptz, clock_timestamp())
            FROM ${STUDIES.name} study LEFT JOIN ${STUDY_LIMITS.name} old USING (${STUDY_ID.name})
            WHERE study.${STUDY_ID.name} = ?
              AND study.lifecycle_status = '${StudyLifecycleStatus.ACTIVE.name}'
              AND old.${STUDY_ENDS.name} IS DISTINCT FROM ?::timestamptz
        """.trimIndent()

        // A NULL end (no end set by the researcher) never compares <= now(), so open-ended studies run on.
        private val STUDIES_EXCEEDING_DURATION_LIMIT = """
            SELECT ${STUDY_ID.name} FROM ${STUDIES.name} INNER JOIN ${STUDY_LIMITS.name} USING (${STUDY_ID.name})
            WHERE least(${STUDY_ENDS.name}, ${DATA_EXPIRES.name}) <= now()
        """.trimIndent()
        private val STUDIES_EXCEEDING_RETENTION_LIMIT = """
            SELECT ${STUDY_ID.name} FROM ${STUDIES.name} INNER JOIN ${STUDY_LIMITS.name} USING (${STUDY_ID.name})
            WHERE ${DATA_EXPIRES.name} <= now()
        """.trimIndent()
        /** Participants holding a device enrollment: what the participant limit counts (EnrollmentService). */
        private val ENROLLED_PARTICIPANTS_SQL = """
            SELECT count(DISTINCT device.participant_id)
            FROM devices device JOIN study_participants participant USING (study_id, participant_id)
            WHERE device.study_id = ? AND participant.participation_status IN ('ENROLLED', 'PAUSED', 'COLLECTION_COMPLETED')
              AND device.participant_id IS DISTINCT FROM ?
        """.trimIndent()

        internal fun enrolledParticipants(connection: Connection, studyId: UUID, excluding: String? = null): Long =
            connection.prepareStatement(ENROLLED_PARTICIPANTS_SQL).use { ps ->
                ps.setObject(1, studyId)
                ps.setString(2, excluding)
                ps.executeQuery().use { rows -> rows.next(); rows.getLong(1) }
            }

        private val COUNT_STUDY_PARTICIPANTS_SQL = """
            SELECT ${STUDY_ID.name}, count(*) FROM ${ChroniclePostgresTables.STUDY_PARTICIPANTS.name} WHERE ${STUDY_ID.name} = ANY(?)
            GROUP BY ${STUDY_ID.name}
        """.trimIndent()
    }

    private val studyLimits = HazelcastMap.STUDY_LIMITS.getMap(hazelcast)

    override fun initializeStudyLimits(connection: Connection, studyId: UUID, studyLimits: StudyLimits): Unit =
        store(connection, studyId, studyLimits, INSERT_STUDY_LIMITS)

    private fun store(connection: Connection, studyId: UUID, studyLimits: StudyLimits, sql: String) {
        connection.prepareStudyStatement(sql).use { ps ->
            ps.setObject(1, studyId)
            ps.setString(2, studyLimits.studyDuration?.let(mapper::writeValueAsString))
            ps.setString(3, mapper.writeValueAsString(studyLimits.dataRetentionDuration))
            ps.setObject(4, studyLimits.studyEnds)
            ps.setObject(5, studyLimits.studyDataExpires)
            ps.setObject(6, studyLimits.participantLimit)
            ps.executeUpdate()
        }
    }

    override fun setStudyLimits(connection: Connection, studyId: UUID, studyLimits: StudyLimits) {
        // Lock the study before its limits, even when clearing a cap without If-Match. Enrollment and
        // reactivation hold a shared study lock while waiting for the limits row.
        loadLockedStudySettings(connection, studyId)
        studyLimits.participantLimit?.let { limit ->
            if (limit < enrolledParticipants(connection, studyId)) {
                throw ResponseStatusException(HttpStatus.CONFLICT, Messages.get("error.study.participantLimitBelowEnrolled"))
            }
        }
        // A newly chosen past end stops collection now. Previously authorized queue history stays in force.
        val end = studyLimits.studyEnds?.let { requested ->
            endForActiveStudyEdit(connection, studyId, requested)
        }
        store(connection, studyId, studyLimits.copy(studyEnds = end), UPSERT_STUDY_LIMITS)
        PinnedPlatformConnection.afterCommit(storageResolver.getPlatformStorage(), StudyLimitsService::class.java to studyId) {
            this.studyLimits.evict(studyId)
        }
    }

    private fun endForActiveStudyEdit(connection: Connection, studyId: UUID, requested: OffsetDateTime): OffsetDateTime {
        return connection.prepareStudyStatement(ACTIVE_STUDY_END).use { statement ->
            statement.setObject(1, requested)
            statement.setObject(2, studyId)
            statement.setObject(3, requested)
            statement.executeQuery().use { if (it.next()) it.getObject(1, OffsetDateTime::class.java) else requested }
        }
    }

    override fun getStudyLimits(studyId: UUID): StudyLimits {
        return studyLimits.getValue(studyId)
    }

    override fun getStudiesExceedingDurationLimit(): Set<UUID> = expiredStudies(STUDIES_EXCEEDING_DURATION_LIMIT)

    override fun getStudiesExcceedingDataRetentionPeriod(): Set<UUID> = expiredStudies(STUDIES_EXCEEDING_RETENTION_LIMIT)

    private fun expiredStudies(sql: String): Set<UUID> = storageResolver.getPlatformStorage().connection.use { connection ->
        connection.prepareStudyStatement(sql).use { statement ->
            statement.executeQuery().use { rows ->
                buildSet { while (rows.next()) add(ResultSetAdapters.studyId(rows)) }
            }
        }
    }

    override fun countStudyParticipants(studyId: UUID): Long {
        val hds = storageResolver.getPlatformStorage()
        return hds.connection.use { connection ->
            countStudyParticipants(connection, setOf(studyId))[studyId] ?: 0L
        }
    }

    override fun countStudyParticipants(studyIds: Set<UUID>): Map<UUID, Long> {
        val hds = storageResolver.getPlatformStorage()
        return hds.connection.use { connection ->
            countStudyParticipants(connection, studyIds)
        }
    }

    override fun countStudyParticipants(connection: Connection, studyIds: Set<UUID>): Map<UUID, Long> {
        val studyCounts = mutableMapOf<UUID, Long>()
        connection.prepareStatement(COUNT_STUDY_PARTICIPANTS_SQL).use { ps ->
            ps.setArray(1, PostgresArrays.createUuidArray(connection, studyIds))
            ps.executeQuery().use { rs ->
                while (rs.next()) {
                    studyCounts[ResultSetAdapters.studyId(rs)] = ResultSetAdapters.count(rs)
                }
            }
        }
        return studyCounts
    }
}

internal fun studyHasExpired(connection: Connection, studyId: UUID): Boolean = elapsedStudyEnd(connection, studyId) != null

/**
 * The study end or the data retention end, whichever passed first; collection stops at either. Call after locking the
 * study row, so a concurrent settings edit cannot change the deadline.
 */
internal fun elapsedStudyEnd(connection: Connection, studyId: UUID): OffsetDateTime? = connection.prepareStudyStatement(
    "SELECT least(${STUDY_ENDS.name}, ${DATA_EXPIRES.name}) FROM ${STUDY_LIMITS.name} " +
        "WHERE ${STUDY_ID.name} = ? AND least(${STUDY_ENDS.name}, ${DATA_EXPIRES.name}) <= now()",
).use { statement ->
    statement.setObject(1, studyId)
    statement.executeQuery().use { rows -> if (rows.next()) rows.getObject(1, OffsetDateTime::class.java) else null }
}
