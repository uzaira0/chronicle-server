package com.openlattice.chronicle.services.studies

import com.openlattice.chronicle.collection.IosCollectionSection
import com.openlattice.chronicle.collection.AndroidCollectionSection
import com.openlattice.chronicle.collection.CollectionSettings
import com.openlattice.chronicle.collection.AndroidSourceSetting
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.collection.HealthConnectRecordType
import org.junit.Assert.assertEquals
import org.junit.Test

class HealthUploadAuthorizationTest {
    @Test fun queuedFamiliesRemainBoundToTheirAuthorizingRevisionAcrossScopeChanges() {
        val module = AndroidCollectionSource.HEALTH_CONNECT
        HealthConnectRecordType.entries.forEach { family ->
            val oldPolicy = AndroidSourceSetting(enabled = true, healthConnectRecordTypes = setOf(family))
            val old = CollectionSettings(android = AndroidCollectionSection(mapOf(module to oldPolicy)), ios = IosCollectionSection(),
                settingsVersion = 1)
            val latest = old.copy(settingsVersion = old.settingsVersion + 1, android = AndroidCollectionSection(mapOf(module to
                oldPolicy.copy(healthConnectRecordTypes = HealthConnectRecordType.entries.toSet() - family))))
            val decisions = mapOf(module to IssuedCollectionDecision(IssuedCollectionDecisionState.ACCEPTED, old.settingsVersion))
            val authorization = collectionUploadAuthorization(old, listOf(old, latest),
                setOf(com.openlattice.chronicle.collection.CollectionPlatform.android), decisions, setOf(module))
            assertEquals(setOf(module), authorization.acceptedSources)
            assertEquals(oldPolicy.healthConnectRecordTypes, authorization.healthConnectRecordTypes)
        }
    }
}
