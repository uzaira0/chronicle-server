package com.openlattice.chronicle.storage

import com.openlattice.chronicle.android.AndroidDeviceSensorAvailability
import com.openlattice.chronicle.android.AndroidSensorType
import com.openlattice.chronicle.android.InteractionPointerCaptureCapability
import com.openlattice.chronicle.android.StudySensorAvailability
import java.sql.Connection
import java.sql.ResultSet
import java.time.OffsetDateTime
import java.util.UUID

/** Reads and writes the latest sensor availability report, one row per study participant device. */
internal class AndroidSensorAvailabilityRepository(private val connection: Connection) {
    private companion object {
        private val UPSERT = """
            INSERT INTO android_device_sensor_availability
                (study_id, participant_id, random_device_id, available_sensors,
                 interaction_pointer_capture_capability, reported_at)
            VALUES (?, ?, ?::uuid, ?, ?, now())
            ON CONFLICT (study_id, participant_id, random_device_id)
            DO UPDATE SET
                available_sensors = EXCLUDED.available_sensors,
                interaction_pointer_capture_capability = EXCLUDED.interaction_pointer_capture_capability,
                reported_at = EXCLUDED.reported_at
        """.trimIndent()

        private val LIST_FOR_STUDY = """
            SELECT participant_id, random_device_id, available_sensors,
                   interaction_pointer_capture_capability, reported_at
            FROM android_device_sensor_availability
            WHERE study_id = ?
        """.trimIndent()
    }

    private fun sql(query: String): String = if (StorageLayout.isModern(connection)) {
        query.replace("android_device_sensor_availability", "android_device_capabilities")
    } else query

    fun upsert(studyId: UUID, participantId: String, randomDeviceId: UUID, availability: AndroidDeviceSensorAvailability): Int =
        connection.prepareStatement(sql(UPSERT)).use { ps ->
            ps.setObject(1, studyId)
            ps.setString(2, participantId)
            ps.setString(3, randomDeviceId.toString())
            ps.setArray(4, connection.createArrayOf("text", availability.availableSensors.map { it.name }.toTypedArray()))
            ps.setString(5, availability.interactionPointerCaptureCapability?.name)
            ps.executeUpdate()
        }

    /** Every stored name was written from the enum, so an unknown name fails the read instead of vanishing. */
    fun listForStudy(studyId: UUID): List<StudySensorAvailability> =
        connection.prepareStatement(sql(LIST_FOR_STUDY)).use { ps ->
            ps.setObject(1, studyId)
            ps.executeQuery().use { rs -> buildList { while (rs.next()) add(read(rs)) } }
        }

    private fun read(rs: ResultSet) = StudySensorAvailability(
        participantId = rs.getString("participant_id"),
        randomDeviceId = rs.getString("random_device_id"),
        availableSensors = rs.sensorTypes("available_sensors"),
        interactionPointerCaptureCapability = rs.getString("interaction_pointer_capture_capability")
            ?.let(InteractionPointerCaptureCapability::valueOf),
        reportedAt = rs.getObject("reported_at", OffsetDateTime::class.java),
    )

    private fun ResultSet.sensorTypes(column: String): Set<AndroidSensorType> =
        (getArray(column)?.array as? Array<*>).orEmpty().mapTo(mutableSetOf()) { AndroidSensorType.valueOf(it.toString()) }
}
