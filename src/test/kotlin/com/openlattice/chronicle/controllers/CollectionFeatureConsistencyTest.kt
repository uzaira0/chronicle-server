package com.openlattice.chronicle.controllers

import com.openlattice.chronicle.collection.AndroidSourceSetting
import com.openlattice.chronicle.collection.IosCollectionSection
import com.openlattice.chronicle.collection.AndroidCollectionSection
import com.openlattice.chronicle.collection.CollectionSettings
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.services.studies.stampInitialDataCollectionSettings
import com.openlattice.chronicle.services.studies.mergeAndStampDataCollectionSettingsVersionLocked

import com.openlattice.chronicle.services.studies.collectionSettingsForFeatures
import com.openlattice.chronicle.study.Study
import com.openlattice.chronicle.study.StudySettings
import com.openlattice.chronicle.study.StudySettingType
import com.openlattice.chronicle.study.StudyFeature
import com.openlattice.chronicle.study.StudyUpdate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.util.UUID
import com.geekbeast.mappers.mappers.ObjectMappers

class CollectionFeatureConsistencyTest {
    @Test fun sparseSettingsBecomeCompleteWhileFeatureOffStopsEffectiveDefaults() {
        val sparse = CollectionSettings(android = AndroidCollectionSection(mapOf(
            AndroidCollectionSource.USAGE_EVENTS to AndroidSourceSetting.defaultFor(AndroidCollectionSource.USAGE_EVENTS).withEnabled(true),
        )), ios = IosCollectionSection())
        val settings = StudySettings(mapOf(StudySettingType.DataCollection to sparse))
        val active = collectionSettingsForFeatures(settings, setOf(StudyFeature.CHRONICLE_DATA_COLLECTION.name))[
            StudySettingType.DataCollection] as CollectionSettings
        assertEquals(AndroidCollectionSource.activeSources, active.android.sources.keys)
        assertEquals(sparse.android.sources.getValue(AndroidCollectionSource.USAGE_EVENTS),
            active.android.sources.getValue(AndroidCollectionSource.USAGE_EVENTS))
        assertTrue(active.android.effectiveSources().getValue(AndroidCollectionSource.DEVICE_LIFECYCLE).enabled)
        val stopped = collectionSettingsForFeatures(settings, emptySet())[StudySettingType.DataCollection] as CollectionSettings
        assertFalse(stopped.android.sources.getValue(AndroidCollectionSource.DEVICE_LIFECYCLE).enabled)
    }

    @Test fun featureOffRetainsChoicesOnCreateAndOnLockedPartialUpdates() {
        val settings = StudySettings(mapOf(StudySettingType.DataCollection to CollectionSettings.defaults()))
        val initial = stampInitialDataCollectionSettings(Study(title = "No collection", contact = "research@example.org", settings = settings))
        assertEquals(settings, initial.settings)
        val connection: Connection = mock(); val statement: PreparedStatement = mock(); val rows: ResultSet = mock()
        whenever(connection.prepareStatement(any())).thenReturn(statement)
        whenever(statement.executeQuery()).thenReturn(rows); whenever(rows.next()).thenReturn(true)
        whenever(rows.getString("settings")).thenReturn(ObjectMappers.getJsonMapper().writeValueAsString(settings))
        whenever(rows.getString("modules")).thenReturn("{\"CHRONICLE_DATA_COLLECTION\":{}}")
        val stopped = mergeAndStampDataCollectionSettingsVersionLocked(connection, UUID.randomUUID(), StudyUpdate(modules = emptyMap()))
        assertEquals(settings.collection().android.sources, stopped.stampedStudy.settings!!.collection().android.sources)
        assertEquals(2, (stopped.stampedStudy.settings!![StudySettingType.DataCollection] as CollectionSettings).settingsVersion)
        // With the feature on, the read is the stored choices made complete: every active source at its effective setting.
        val active = collectionSettingsForFeatures(settings, setOf(StudyFeature.CHRONICLE_DATA_COLLECTION.name)).collection()
        assertEquals(settings.collection().android.effectiveSources(), active.android.sources)
        assertEquals(settings.collection().ios.effectiveSources(), active.ios.sources)
    }
}
