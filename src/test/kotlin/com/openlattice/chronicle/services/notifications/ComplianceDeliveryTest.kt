package com.openlattice.chronicle.services.notifications

import com.geekbeast.mappers.mappers.ObjectMappers
import com.geekbeast.rhizome.jobs.JobStatus
import com.openlattice.chronicle.authorization.Principal
import com.openlattice.chronicle.authorization.PrincipalType
import com.openlattice.chronicle.notifications.DeliveryType
import com.openlattice.chronicle.notifications.NotificationType
import com.openlattice.chronicle.services.jobs.ChronicleJob
import com.openlattice.chronicle.services.twilio.TwilioService
import java.sql.Connection
import java.sql.DatabaseMetaData
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.Statement
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever

class ComplianceDeliveryTest {
    private val db = mock<Connection>()
    private val study = UUID.randomUUID()
    private val alert = UUID.randomUUID()
    private val notice = Notification(
        UUID.randomUUID(), study, "participant", status = "queued", messageId = "",
        notificationType = NotificationType.PASSIVE_DATA_COLLECTION_COMPLIANCE,
        deliveryType = DeliveryType.SMS, body = "Review compliance", destination = "+15555550100",
    )

    init {
        val metadata = mock<DatabaseMetaData>()
        whenever(db.metaData).thenReturn(metadata)
        whenever(metadata.databaseMajorVersion).thenReturn(19)
        val probe = mock<Statement>()
        whenever(db.createStatement()).thenReturn(probe)
        val catalog = mock<ResultSet>()
        whenever(catalog.next()).thenReturn(true)
        whenever(catalog.getBoolean(1)).thenReturn(true)
        whenever(catalog.getBoolean(3)).thenReturn(true)
        val history = mock<ResultSet>()
        whenever(history.next()).thenReturn(true)
        whenever(history.getInt(1)).thenReturn(1)
        whenever(history.getInt(4)).thenReturn(1)
        whenever(probe.executeQuery(any())).thenAnswer {
            if ("to_regclass" in it.getArgument<String>(0)) catalog else history
        }
    }

    private fun eligible(id: UUID?, destination: String = notice.destination) {
        val query = mock<PreparedStatement>()
        val rows = mock<ResultSet>()
        whenever(rows.next()).thenReturn(id != null, false)
        whenever(rows.getString(1)).thenReturn(notice.participantId)
        whenever(rows.getObject(2, UUID::class.java)).thenReturn(id)
        whenever(rows.getString(3)).thenReturn(" , $destination ")
        whenever(query.executeQuery()).thenReturn(rows)
        whenever(db.prepareStatement(any())).thenReturn(query)
    }

    @Test fun removedBeforeEnqueue() {
        eligible(null)
        assertTrue(ComplianceDelivery.bind(db, study, listOf(notice)).isEmpty())
        eligible(alert, "+15555550101")
        assertTrue(ComplianceDelivery.bind(db, study, listOf(notice)).isEmpty())
    }

    @Test fun clearedOrReopenedAfterQueueCancelsBeforeSms() {
        eligible(alert)
        val bound = ComplianceDelivery.bind(db, study, listOf(notice)).single()
        val mapper = ObjectMappers.newJsonMapper()
        val jobNotice = mapper.readValue(mapper.writeValueAsString(bound), Notification::class.java)
        assertEquals(setOf(alert), jobNotice.complianceAlertIds)
        eligible(alert)
        assertTrue(ComplianceDelivery.maySend(db, jobNotice))
        eligible(UUID.randomUUID())
        assertFalse(ComplianceDelivery.maySend(db, jobNotice))
        eligible(alert, "+15555550101")
        assertFalse(ComplianceDelivery.maySend(db, jobNotice))
        eligible(null)
        val twilio = mock<TwilioService>()
        val job = ChronicleJob(
            securablePrincipalId = UUID.randomUUID(), principal = Principal(PrincipalType.USER, "test"),
            definition = jobNotice,
        )
        assertTrue(NotificationJobRunner(twilio).run(db, job).isEmpty())
        assertEquals(JobStatus.CANCELED, job.status)
        verifyNoInteractions(twilio)
    }
}
