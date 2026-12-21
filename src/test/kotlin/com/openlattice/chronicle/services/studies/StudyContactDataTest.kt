package com.openlattice.chronicle.services.studies

import com.openlattice.chronicle.notifications.StudyNotificationSettings
import com.openlattice.chronicle.study.CollectionModeSetting
import com.openlattice.chronicle.study.CollectionPreset
import com.openlattice.chronicle.study.StudyDuration
import com.openlattice.chronicle.study.StudySettingType
import com.openlattice.chronicle.study.StudySettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class StudyContactDataTest {
    private val clean = StudyNotificationSettings(
        "Lab", "Study", noDataUploaded = StudyDuration(days = 7), gapFactor = 4, lowVolumePercent = 23, clockSkewSeconds = 300,
    )
    private val original = CollectionModeSetting(CollectionPreset.ORIGINAL_CHRONICLE)

    private fun settings(notifications: StudyNotificationSettings) = StudySettings(
        mapOf(StudySettingType.Notifications to notifications, StudySettingType.CollectionMode to original),
    )

    @Test
    fun cleanSettingsAreReused() {
        val stored = settings(clean)
        assertSame(stored, withoutContactData(stored))
    }

    @Test
    fun eachLegacyContactFieldIsStrippedWithoutChangingThresholdsOrCollectionMode() {
        for (legacy in listOf(
            clean.copy(notifyResearchers = true),
            clean.copy(notifyOnEnrollment = true),
            clean.copy(researcherPhoneNumbers = "555-0100"),
            clean.copy(researcherPhoneNumbers = " "),
        )) {
            val stored = settings(legacy)
            val sanitized = withoutContactData(stored)
            assertEquals(clean, sanitized[StudySettingType.Notifications])
            assertEquals(original, sanitized.collectionMode())
            assertEquals(legacy, stored[StudySettingType.Notifications])
        }
    }
}
