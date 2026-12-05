package com.openlattice.chronicle.controllers

import com.openlattice.chronicle.collection.AndroidCollectionSection
import com.openlattice.chronicle.collection.CollectionSettings
import com.openlattice.chronicle.collection.IosCollectionSection
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.ChronicleServerTests
import com.openlattice.chronicle.study.Study
import com.openlattice.chronicle.services.studies.CollectionSettingsRepository
import com.openlattice.chronicle.storage.StorageResolver
import com.openlattice.chronicle.storage.rls.RLSConnectionCustomizer.withAdminContext
import com.openlattice.chronicle.study.StudyFeature
import com.openlattice.chronicle.study.StudySettingType
import com.openlattice.chronicle.study.StudyUpdate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CollectionFeatureToggleIntegrationTest : ChronicleServerTests() {
    @Test
    fun `settings patch before feature activation preserves choices and issues effective revisions`() {
        val api = clientUser1.studyApi
        val id = api.createStudy(Study(title = "Collection toggle", contact = "research@example.org"))
        val initial = api.getStudySetting(id, StudySettingType.DataCollection) as CollectionSettings
        val defaults = CollectionSettings.defaults()
        val choices = defaults.copy(android = AndroidCollectionSection(
            defaults.android.effectiveSources().mapValues { (source, setting) ->
                setting.copy(enabled = source in setOf(AndroidCollectionSource.USAGE_EVENTS,
                    AndroidCollectionSource.BATTERY, AndroidCollectionSource.UPLOAD_DIAGNOSTICS))
            }), ios = IosCollectionSection(defaults.ios.effectiveSources()))
        api.updateStudySettings(id, StudySettingType.DataCollection, choices)
        val off = api.getStudySetting(id, StudySettingType.DataCollection) as CollectionSettings
        assertEquals(setOf(AndroidCollectionSource.UPLOAD_DIAGNOSTICS), off.android.effectiveEnabledSources())
        val features = mapOf(StudyFeature.CHRONICLE_DATA_COLLECTION to emptyMap<String, Any>())
        api.updateStudy(id, StudyUpdate(modules = features))
        val on = api.getStudySetting(id, StudySettingType.DataCollection) as CollectionSettings
        assertEquals(choices.android.sources, on.withoutConsentEpochs().android.sources)
        assertTrue(on.settingsVersion > off.settingsVersion)
        assertTrue(off.settingsVersion >= initial.settingsVersion)
        api.updateStudy(id, StudyUpdate(modules = emptyMap()))
        val stopped = api.getStudySetting(id, StudySettingType.DataCollection) as CollectionSettings
        assertEquals(setOf(AndroidCollectionSource.UPLOAD_DIAGNOSTICS), stopped.android.effectiveEnabledSources())
        assertEquals(on.settingsVersion + 1, stopped.settingsVersion)
        assertEquals(choices.android.sources, api.getStudy(id).settings.collection().android.sources)
        api.updateStudy(id, StudyUpdate(modules = features))
        val resumed = api.getStudySetting(id, StudySettingType.DataCollection) as CollectionSettings
        assertEquals(choices.android.sources, resumed.withoutConsentEpochs().android.sources)
        assertEquals(stopped.settingsVersion + 1, resumed.settingsVersion)
        assertEquals(resumed.withoutConsentEpochs(), api.getStudySettings(id)[StudySettingType.DataCollection])
        testServer.context.getBean(StorageResolver::class.java).getPlatformStorage().connection.use { connection ->
            withAdminContext(connection) {
                val revisions = CollectionSettingsRepository(connection)
                assertEquals(stopped.withoutConsentEpochs(), revisions.issued(id, stopped.settingsVersion))
                assertEquals(on.withoutConsentEpochs(), revisions.issued(id, on.settingsVersion))
                assertEquals(resumed.withoutConsentEpochs(), revisions.latest(id))
                assertEquals(stopped.withoutConsentEpochs(), revisions.through(id, resumed.settingsVersion)
                    .single { it.settingsVersion == stopped.settingsVersion })
            }
        }
    }
}
