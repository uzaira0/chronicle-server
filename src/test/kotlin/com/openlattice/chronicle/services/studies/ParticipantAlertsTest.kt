package com.openlattice.chronicle.services.studies

import com.openlattice.chronicle.collection.AndroidCollectionSection
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.collection.AndroidSourceSetting
import com.openlattice.chronicle.collection.CollectionCadence
import com.openlattice.chronicle.collection.CollectionSettings
import com.openlattice.chronicle.collection.IosCollectionSection
import com.openlattice.chronicle.notifications.StudyNotificationSettings
import com.openlattice.chronicle.study.StudyDuration
import com.openlattice.chronicle.study.StudySettingType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import java.sql.ResultSet
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

class ParticipantAlertsTest {
    private val date = LocalDate.parse("2024-03-31")
    private val policy = StudyNotificationSettings("lab", "study", noDataUploaded = StudyDuration(days = 0))
    private val collection = CollectionSettings(
        AndroidCollectionSection(mapOf(
            AndroidCollectionSource.BATTERY to AndroidSourceSetting(true, collectionCadence = CollectionCadence(3600)),
            AndroidCollectionSource.SENSOR_ACCELEROMETER to AndroidSourceSetting(true),
            AndroidCollectionSource.SENSOR_STEP_COUNTER to AndroidSourceSetting(true),
            AndroidCollectionSource.USAGE_EVENTS_ACTIVITY_CLASS to AndroidSourceSetting(true),
            AndroidCollectionSource.DEVICE_LIFECYCLE to AndroidSourceSetting(false),
        )),
        IosCollectionSection(),
    )

    private fun windows(settings: StudyNotificationSettings) = ParticipantAlerts.windows(
        mapOf(StudySettingType.Notifications to settings, StudySettingType.DataCollection to collection), date,
    )

    @Test fun sourceWindowsRespectCadenceAndConfiguredThresholds() {
        val values = windows(policy.copy(gapFactor = 4, lowVolumePercent = 30, clockSkewSeconds = 500))
        assertEquals(14_400L, values.getValue("android_battery"))
        assertEquals(24L, values.getValue("expected_android_battery"))
        assertEquals(1_200L, values.getValue("android_sensor_accelerometer"))
        assertEquals(288L, values.getValue("expected_android_sensor_accelerometer"))
        assertEquals(30L, values.getValue("volume_percent"))
        assertEquals(500L, values.getValue("clock_skew_seconds"))
        assertFalse("expected_android_sensor_step_counter" in values)
        assertFalse("cadence_android_sensor_step_counter" in values)
        assertFalse("expected_android_usage_events" in values)
        assertFalse("android_usage_events_activity_class" in values)
        assertFalse("android_device_lifecycle" in values)
        assertFalse("android_upload_diagnostics" in values)
        assertFalse("android_sensor_availability" in values)
    }

    @Test fun longCadenceCannotOverflowOrSuppressOtherSources() {
        val slow = AndroidSourceSetting(true, collectionCadence = CollectionCadence(Long.MAX_VALUE))
        val custom = collection.copy(android = AndroidCollectionSection(mapOf(AndroidCollectionSource.BATTERY to slow)))
        val values = ParticipantAlerts.windows(
            mapOf(StudySettingType.Notifications to policy, StudySettingType.DataCollection to custom), date,
        )
        assertEquals(Long.MAX_VALUE, values.getValue("android_battery"))
        assertFalse("expected_android_battery" in values)
        assertEquals(2700L, values.getValue("android_usage_events"))
    }

    @Test fun calendarMonthFloorUsesLeapDayAndPreservesGraceForMissingDevices() {
        val values = windows(policy.copy(noDataUploaded = StudyDuration(months = 1)))
        assertEquals(31L * 86_400L, values.getValue("android_battery"))
        assertEquals(values.getValue("android_battery"), values.getValue("NOT_ENROLLED"))
    }

    @Test fun pageNeverSplitsSourcesAndKeepsLastContactSeparateFromLastData() {
        val rows = mock<ResultSet>()
        val time = OffsetDateTime.parse("2026-11-01T10:00:00Z")
        val one = UUID.randomUUID()
        val two = UUID.randomUUID()
        whenever(rows.next()).thenReturn(true, true, true, false)
        whenever(rows.getString("participant_id")).thenReturn("alice", "alice", "bob")
        whenever(rows.getObject("alert_id", UUID::class.java)).thenReturn(one, two)
        whenever(rows.getString("kind")).thenReturn("NO_DATA")
        whenever(rows.getString("source")).thenReturn("android_battery", "android_usage_events")
        for (field in listOf("first_seen_at", "last_seen_at", "last_contact_at")) {
            whenever(rows.getObject(field, OffsetDateTime::class.java)).thenReturn(time)
        }
        val page = ParticipantAlerts.readPage(rows, 1, 100)
        assertEquals(101L, page.nextOffset)
        val participant = page.participants.single()
        assertEquals("alice", participant.participantId)
        assertEquals(listOf(one, two), participant.alerts.map { it.alertId })
        assertEquals("2026-11-01T10:00:00Z", participant.lastContactAt)
        assertNull(participant.lastDataAt)
    }

    @Test fun participantWithoutAnOpenAlertStillAppears() {
        val rows = mock<ResultSet>()
        whenever(rows.next()).thenReturn(true, false)
        whenever(rows.getString("participant_id")).thenReturn("bob")
        val page = ParticipantAlerts.readPage(rows, 1, 0)
        assertNull(page.nextOffset)
        assertEquals(0, page.participants.single().alerts.size)
    }

    @Test fun consentEvidenceIncludesRequiredNonStreamAndRejectsMissingLatestRevision() {
        val battery = AndroidCollectionSource.BATTERY
        fun revision(version: Int, enabled: Boolean) = collection.copy(
            settingsVersion = version,
            android = AndroidCollectionSection(mapOf(
                battery to AndroidSourceSetting(enabled),
                AndroidCollectionSource.USER_IDENTIFICATION to AndroidSourceSetting(enabled = true, required = true),
            )),
        )
        val first = revision(1, true)
        val disabled = revision(2, false)
        val latest = revision(3, true)
        val times = mapOf(1 to 40L, 2 to 60L, 3 to 90L)
        val result = ParticipantAlerts.consentWindows(latest, listOf(first, disabled, latest), times)
        assertEquals(3L, result.getValue("epoch_android_battery"))
        assertEquals(90L, result.getValue("policy_since_android_battery"))
        assertEquals(1L, result.getValue("required_android_user_identification"))
        assertEquals(40L, result.getValue("policy_since_android_user_identification"))
        assertEquals(1L, result.getValue("first_contiguous_version"))
        val gap = ParticipantAlerts.consentWindows(latest, listOf(first, latest), times)
        assertEquals(3L, gap.getValue("first_contiguous_version"))
        assertEquals(emptyMap<String, Long>(), ParticipantAlerts.consentWindows(latest, listOf(first, disabled), times))
    }

    @Test fun detailProjectionPreservesCountsAndDiagnosticBoundsWithoutInternalFields() {
        val row = ParticipantAlerts.details("""[{"day":"2026-01-01","total":9007199254740993,
            "reason":"expired","device_id":"private","first":"2026-01-01T20:00:00+01:00"}]""").single()
        assertEquals("9007199254740993", row.total)
        assertEquals("2026-01-01T19:00:00Z", row.first)
        assertFalse(row.toString().contains("private"))
        val quality = ParticipantAlerts.details("""{"observed":12,"threshold":20,"reason":"private"}""").single()
        assertEquals("20", quality.threshold)
        assertEquals("12", quality.observed)
        assertNull(quality.reason)
    }
}
