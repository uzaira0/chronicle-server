package com.openlattice.chronicle.services.notifications

import com.openlattice.chronicle.notifications.NotificationType
import com.openlattice.chronicle.storage.StorageLayout
import java.sql.Connection
import java.util.UUID

/** Read from the dispatch transaction, never from the hourly scan or the cached study. */
internal object ComplianceDelivery {
    private const val CURRENT = """
        SELECT a.participant_id, a.alert_id, s.settings #>> '{Notifications,researcherPhoneNumbers}'
        FROM public.chronicle_notifiable_alerts a JOIN public.studies s USING (study_id)
        WHERE a.study_id = ? AND s.settings #> '{Notifications,notifyResearchers}' = 'true'::jsonb
    """

    fun bind(connection: Connection, study: UUID, notifications: List<Notification>): List<Notification> {
        val compliance = NotificationType.PASSIVE_DATA_COLLECTION_COMPLIANCE
        if (notifications.none { it.notificationType == compliance } || !StorageLayout.isModern(connection)) {
            return notifications
        }
        val eligible = current(connection, study, null)
        return notifications.mapNotNull { notice ->
            if (notice.notificationType != compliance) notice else {
                val alerts = eligible[notice.participantId to notice.destination]
                alerts?.let { notice.copy(complianceAlertIds = it) }
            }
        }
    }

    fun maySend(connection: Connection, notice: Notification): Boolean {
        if (notice.notificationType != NotificationType.PASSIVE_DATA_COLLECTION_COMPLIANCE) return true
        if (!StorageLayout.isModern(connection)) return notice.complianceAlertIds.isEmpty()
        if (notice.complianceAlertIds.isEmpty()) return false
        val eligible = current(connection, notice.studyId, notice.participantId)
        // A reopened warning is a new decision. It cannot revive an already canceled message.
        return eligible[notice.participantId to notice.destination]?.any { it in notice.complianceAlertIds } == true
    }

    private fun current(
        connection: Connection,
        study: UUID,
        participant: String?,
    ): Map<Pair<String, String>, Set<UUID>> {
        val sql = if (participant == null) CURRENT else "$CURRENT AND a.participant_id = ?"
        return connection.prepareStatement(sql).use { query ->
            query.setObject(1, study)
            if (participant != null) query.setString(2, participant)
            val result = mutableMapOf<Pair<String, String>, MutableSet<UUID>>()
            query.executeQuery().use { rows ->
                while (rows.next()) {
                    val phones = rows.getString(3)?.split(',') ?: continue
                    val alert = rows.getObject(2, UUID::class.java)
                    val participantId = rows.getString(1)
                    for (phone in phones.map(String::trim).filter(String::isNotEmpty)) {
                        result.getOrPut(participantId to phone) { mutableSetOf() }.add(alert)
                    }
                }
            }
            result
        }
    }
}
