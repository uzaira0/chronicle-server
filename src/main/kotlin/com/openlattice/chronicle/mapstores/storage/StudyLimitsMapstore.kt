package com.openlattice.chronicle.mapstores.storage

import com.openlattice.chronicle.storage.StorageLayout
import com.openlattice.chronicle.storage.prepareStudyStatement
import com.geekbeast.mappers.mappers.ObjectMappers
import com.geekbeast.postgres.mapstores.AbstractBasePostgresMapstore
import com.openlattice.chronicle.hazelcast.HazelcastMap
import com.openlattice.chronicle.postgres.ResultSetAdapters
import com.openlattice.chronicle.storage.ChroniclePostgresTables.Companion.STUDY_LIMITS
import com.openlattice.chronicle.storage.PostgresColumns.Companion.STUDY_ID
import com.openlattice.chronicle.study.StudyLimits
import com.hazelcast.config.MapStoreConfig
import com.zaxxer.hikari.HikariDataSource
import org.springframework.stereotype.Component
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.util.*

/**
 *
 * @author Matthew Tamayo-Rios &lt;matthew@openlattice.com&gt;
 */
@Component
public open class StudyLimitsMapstore(hds: HikariDataSource) :
    AbstractBasePostgresMapstore<UUID, StudyLimits>(HazelcastMap.STUDY_LIMITS, STUDY_LIMITS, hds) {
    private val mapper = ObjectMappers.newJsonMapper()

    override fun getMapStoreConfig(): MapStoreConfig {
        return super.getMapStoreConfig()
            .setInitialLoadMode(MapStoreConfig.InitialLoadMode.LAZY)
    }
    override fun prepareInsert(connection: Connection): PreparedStatement = connection.prepareStudyStatement(insertQuery)

    override fun prepareSelectByKey(connection: Connection): PreparedStatement =
        if (StorageLayout.isModern(connection)) connection.prepareStatement(
            "SELECT *, study_ends_at AS study_ends, data_expires_at AS data_expires FROM study_limits WHERE study_id = ?",
        ) else super.prepareSelectByKey(connection)

    override fun bind(ps: PreparedStatement, key: UUID, value: StudyLimits) {
        val index = bind(ps, key, 1)
        ps.setObject(index, value.studyDuration?.let(mapper::writeValueAsString))
        ps.setObject(index + 1, mapper.writeValueAsString(value.dataRetentionDuration))
        ps.setObject(index + 2, value.studyEnds)
        ps.setObject(index + 3, value.studyDataExpires)
        ps.setObject(index + 4, value.participantLimit)
    }

    override fun mapToKey(rs: ResultSet): UUID = rs.getObject(STUDY_ID.name, UUID::class.java)

    override fun bind(ps: PreparedStatement, key: UUID, offset: Int): Int {
        ps.setObject(1, key)
        return 2
    }

    override fun mapToValue(rs: ResultSet): StudyLimits = ResultSetAdapters.studyLimits( rs )

    override fun generateTestKey(): UUID = UUID.randomUUID()


    override fun generateTestValue(): StudyLimits = StudyLimits()

}
