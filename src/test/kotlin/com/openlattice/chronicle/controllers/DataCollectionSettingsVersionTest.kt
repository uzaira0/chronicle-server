package com.openlattice.chronicle.controllers

import com.openlattice.chronicle.collection.IosCollectionSection
import com.openlattice.chronicle.collection.IosCollectionSource
import com.openlattice.chronicle.collection.IosSourceSetting
import com.openlattice.chronicle.collection.AndroidCollectionSection
import com.openlattice.chronicle.collection.CollectionSettings
import com.openlattice.chronicle.collection.AndroidSourceSetting
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.services.studies.collectionSettingsForFeatures
import com.openlattice.chronicle.services.studies.stampDataCollectionSettingsVersion
import com.openlattice.chronicle.services.studies.stampInitialDataCollectionSettings
import com.openlattice.chronicle.services.studies.mergeAndStampDataCollectionSettingsVersionLocked
import com.openlattice.chronicle.services.studies.mergeStudySetting
import com.openlattice.chronicle.services.studies.validateClientSupportedCollectionPolicy

import com.fasterxml.jackson.core.JsonProcessingException
import com.openlattice.chronicle.survey.SurveySettings
import com.geekbeast.mappers.mappers.ObjectMappers
import com.openlattice.chronicle.collection.CollectionCadence
import com.openlattice.chronicle.collection.HealthConnectRecordType
import com.openlattice.chronicle.study.StudySettingType
import com.openlattice.chronicle.study.StudyFeature
import com.openlattice.chronicle.study.Study
import com.openlattice.chronicle.study.StudySettings
import com.openlattice.chronicle.study.StudyUpdate
import com.openlattice.chronicle.study.StudyWithdrawalSetting
import com.openlattice.chronicle.study.WithdrawalMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.util.UUID

class DataCollectionSettingsVersionTest {
    private val collectionFeatures = setOf(StudyFeature.CHRONICLE_DATA_COLLECTION.name)

    @Test fun `revision stamping requires explicit prior and requested features`() {
        assertTrue(::stampDataCollectionSettingsVersion.parameters.none { it.isOptional })
    }

    @Test fun withdrawalDefaultsToRetentionAndRejectsInvalidSettings() {
        assertEquals(StudyWithdrawalSetting(WithdrawalMode.KEEP_PRIOR_DATA),
            Study(title = "withdrawal policy", contact = "research@example.org").settings[StudySettingType.Withdrawal])
        assertThrows(IllegalArgumentException::class.java) {
            mergeStudySetting(StudySettings(), StudySettingType.Withdrawal, SurveySettings())
        }
        assertThrows(JsonProcessingException::class.java) {
            ObjectMappers.getJsonMapper().readValue(
                """{"Withdrawal":{"@class":"com.openlattice.chronicle.study.StudyWithdrawalSetting","mode":"UNKNOWN_MODE"}}""",
                StudySettings::class.java,
            )
        }
    }

    @Test
    fun `operational modules cannot require an unavailable consent decision`() {
        val androidSettings = AndroidCollectionSource.activeSources.filterNot { it.consentGated }.map { source ->
            source to CollectionSettings(android = AndroidCollectionSection(mapOf(
                source to AndroidSourceSetting(enabled = true, required = true),
            )), ios = IosCollectionSection())
        }
        val iosSettings = IosCollectionSource.activeSources.filterNot { it.consentGated }.map { source ->
            source to CollectionSettings(android = AndroidCollectionSection(), ios = IosCollectionSection(mapOf(
                source to IosSourceSetting(enabled = true, required = true),
            )))
        }
        assertTrue(androidSettings.isNotEmpty())
        (androidSettings + iosSettings).forEach { (source, settings) ->
            val failure = assertThrows("${source.id} must not demand unsupported consent", IllegalArgumentException::class.java) {
                validateClientSupportedCollectionPolicy(settings)
            }
            assertTrue(failure.message.orEmpty(),
                failure.message.orEmpty().contains("${source.id} cannot be required: this source has no per-source consent decision"))
        }
        validateClientSupportedCollectionPolicy(CollectionSettings(android = AndroidCollectionSection(mapOf(
            AndroidCollectionSource.BATTERY to AndroidSourceSetting(enabled = true, required = true),
        )), ios = IosCollectionSection()))
    }

    @Test
    fun `new study without collection policy receives server issued initial default`() {
        val study = Study(title = "initial policy", contact = "research@example.org",
            modules = mapOf(StudyFeature.CHRONICLE_DATA_COLLECTION to emptyMap<String, Any>()))

        val stamped = stampInitialDataCollectionSettings(study)

        assertEquals(
            CollectionSettings.defaults(),
            stamped.settings[StudySettingType.DataCollection],
        )
    }



    private val baseSetting = CollectionSettings(android = AndroidCollectionSection(mapOf(
            AndroidCollectionSource.BATTERY to AndroidSourceSetting(enabled = true),
        )), ios = IosCollectionSection(), settingsVersion = 4)

    @Test fun testPolicyChangeIncrementsServerRevisionAndIgnoresClientRevision() {
        val changed = baseSetting.copy(
            android = AndroidCollectionSection(mapOf(AndroidCollectionSource.BATTERY to AndroidSourceSetting(enabled = false))),
            settingsVersion = 99,
        )

        val stamped = stampDataCollectionSettingsVersion(
            settings(baseSetting), update(changed),
            priorFeatures = collectionFeatures,
            requestedFeatures = collectionFeatures,
        )

        assertEquals(5, dataCollection(stamped).settingsVersion)
    }

    @Test fun testIdenticalPolicyPreservesServerRevision() {
        val stamped = stampDataCollectionSettingsVersion(
            settings(baseSetting),
            update(baseSetting.copy(settingsVersion = 99)),
            priorFeatures = collectionFeatures,
            requestedFeatures = collectionFeatures,
        )

        assertEquals(4, dataCollection(stamped).settingsVersion)
    }

    @Test fun `writing back the read form of a sparse policy is not a change`() {
        // GET settings/type/DataCollection answers the complete effective map; the stored map is sparse.
        val readForm = collectionSettingsForFeatures(settings(baseSetting), collectionFeatures)
            .getValue(StudySettingType.DataCollection) as CollectionSettings

        val stamped = stampDataCollectionSettingsVersion(
            settings(baseSetting), update(readForm),
            priorFeatures = collectionFeatures,
            requestedFeatures = collectionFeatures,
        )

        assertEquals(baseSetting, dataCollection(stamped))
    }

    @Test fun testUnchangedPolicyKeepsStoredSetOrder() {
        fun withRecordTypes(vararg types: HealthConnectRecordType) = baseSetting.copy(
            android = AndroidCollectionSection(mapOf(
                AndroidCollectionSource.HEALTH_CONNECT to AndroidSourceSetting(
                    enabled = true,
                    healthConnectRecordTypes = linkedSetOf(*types),
                ),
            )),
        )
        val mapper = ObjectMappers.getJsonMapper()
        val stored = mapper.writeValueAsString(
            settings(withRecordTypes(HealthConnectRecordType.SLEEP, HealthConnectRecordType.STEPS)),
        )
        val prior = mapper.readValue(stored, StudySettings::class.java)
        val reordered = withRecordTypes(HealthConnectRecordType.STEPS, HealthConnectRecordType.SLEEP)

        val stamped = stampDataCollectionSettingsVersion(
            prior, update(reordered.copy(settingsVersion = 99)),
            priorFeatures = collectionFeatures,
            requestedFeatures = collectionFeatures,
        )

        // jsonb array equality is ordered: the revision trigger refuses any other order.
        assertEquals(
            mapper.readTree(stored).get("DataCollection"),
            mapper.readTree(mapper.writeValueAsString(stamped.settings)).get("DataCollection"),
        )
    }

    @Test fun testFirstDataCollectionSettingStartsAtInitialRevision() {
        val stamped = stampDataCollectionSettingsVersion(
            null, update(baseSetting.copy(settingsVersion = 99)),
            priorFeatures = collectionFeatures,
            requestedFeatures = collectionFeatures,
        )

        assertEquals(CollectionSettings.INITIAL_SETTINGS_VERSION, dataCollection(stamped).settingsVersion)
    }

    @Test fun testAuthoritativeRevisionReadsCurrentSettingsUnderStudyRowLock() {
        val connection = mock<Connection>()
        val statement = mock<PreparedStatement>()
        val resultSet = mock<ResultSet>()
        val studyId = UUID.randomUUID()
        whenever(connection.prepareStatement("SELECT settings FROM studies WHERE study_id = ? FOR UPDATE"))
            .thenReturn(statement)
        whenever(statement.executeQuery()).thenReturn(resultSet)
        whenever(resultSet.next()).thenReturn(true)
        whenever(resultSet.getString("settings"))
            .thenReturn(ObjectMappers.getJsonMapper().writeValueAsString(settings(baseSetting)))
        val featureStatement = mock<PreparedStatement>()
        val featureRows = mock<ResultSet>()
        whenever(connection.prepareStatement("SELECT modules FROM studies WHERE study_id = ? FOR UPDATE"))
            .thenReturn(featureStatement)
        whenever(featureStatement.executeQuery()).thenReturn(featureRows)
        whenever(featureRows.next()).thenReturn(true)
        whenever(featureRows.getString("modules")).thenReturn("{\"CHRONICLE_DATA_COLLECTION\":{}}")
        val changed = baseSetting.copy(
            android = AndroidCollectionSection(mapOf(AndroidCollectionSource.BATTERY to AndroidSourceSetting(enabled = false))),
            settingsVersion = 99,
        )

        val locked = mergeAndStampDataCollectionSettingsVersionLocked(connection, studyId, update(changed))

        assertEquals(5, dataCollection(locked.stampedStudy).settingsVersion)
        verify(statement).setObject(1, studyId)
    }





    @Test fun testPerTypeDeltaMergesIntoLockedAuthoritativeSettingsWithoutRevertingDataCollection() {
        val authoritative = settings(
            baseSetting.copy(
                android = AndroidCollectionSection(mapOf(
                    AndroidCollectionSource.USAGE_EVENTS to AndroidSourceSetting(enabled = true),
                )),
                settingsVersion = 5,
            ),
        )
        val sensorDelta = SurveySettings(appUsageThresholdInSeconds = 42)

        val merged = mergeStudySetting(authoritative, StudySettingType.Survey, sensorDelta)

        assertEquals(authoritative[StudySettingType.DataCollection], merged[StudySettingType.DataCollection])
        assertEquals(sensorDelta, merged[StudySettingType.Survey])
    }

    @Test
    fun testEnabledHealthConnectRequiresAnExplicitRecordTypeScope() {
        assertThrows(IllegalArgumentException::class.java) {
            validateClientSupportedCollectionPolicy(
                CollectionSettings(android = AndroidCollectionSection(mapOf(
                        AndroidCollectionSource.HEALTH_CONNECT to AndroidSourceSetting(enabled = true),
                    )), ios = IosCollectionSection()),
            )
        }
    }

    @Test fun testEnabledHealthConnectAcceptsAnExplicitRecordTypeScope() {
        val scoped = CollectionSettings(android = AndroidCollectionSection(mapOf(
                AndroidCollectionSource.HEALTH_CONNECT to AndroidSourceSetting(
                    enabled = true,
                    healthConnectRecordTypes = setOf(
                        HealthConnectRecordType.STEPS,
                        HealthConnectRecordType.SLEEP,
                    ),
                ),
            )), ios = IosCollectionSection())

        val stamped = stampDataCollectionSettingsVersion(
            null, update(scoped),
            priorFeatures = collectionFeatures,
            requestedFeatures = collectionFeatures,
        )

        assertEquals(
            setOf(HealthConnectRecordType.STEPS, HealthConnectRecordType.SLEEP),
            dataCollection(stamped).android.sources.getValue(AndroidCollectionSource.HEALTH_CONNECT)
                .healthConnectRecordTypes,
        )
    }

    @Test
    fun testNonHealthConnectModuleRejectsHealthConnectRecordTypes() {
        assertThrows(IllegalArgumentException::class.java) {
            validateClientSupportedCollectionPolicy(
                CollectionSettings(android = AndroidCollectionSection(mapOf(
                        AndroidCollectionSource.BATTERY to AndroidSourceSetting(
                            enabled = true,
                            healthConnectRecordTypes = setOf(HealthConnectRecordType.STEPS),
                        ),
                    )), ios = IosCollectionSection()),
            )
        }
    }

    @Test
    fun testRejectsEverySignedPolicyKnobThePlayBuildDoesNotEnforce() {
        val unsupported = listOf(
            AndroidSourceSetting(
                enabled = true,
                collectionCadence = CollectionCadence(intervalSeconds = 60),
            ),
        )

        unsupported.forEach { moduleSetting ->
            val error = assertThrows(IllegalArgumentException::class.java) {
                stampDataCollectionSettingsVersion(
                    null,
                    update(
                        CollectionSettings(android = AndroidCollectionSection(mapOf(AndroidCollectionSource.USAGE_EVENTS to moduleSetting)),
                            ios = IosCollectionSection()),
                    ),
                    priorFeatures = collectionFeatures,
                    requestedFeatures = collectionFeatures,
                )
            }
            assertTrue(error.message.orEmpty(), error.message.orEmpty().contains(
                "android section, android_usage_events: collectionCadence is not a setting of this source",
            ))
        }
    }

    @Test
    fun testAllowsSupportedPullIntervalsWithoutJitter() {
        val supportedModules = setOf(
            AndroidCollectionSource.CONNECTIVITY,
            AndroidCollectionSource.DEVICE_SETTINGS,
            AndroidCollectionSource.APP_NETWORK_USAGE,
            AndroidCollectionSource.HEALTH_CONNECT,
            AndroidCollectionSource.BATTERY,
        )

        supportedModules.forEach { moduleId ->
            val setting = CollectionSettings(android = AndroidCollectionSection(mapOf(
                    moduleId to AndroidSourceSetting(
                        enabled = true,
                        collectionCadence = CollectionCadence(intervalSeconds = 60, jitterSeconds = 0),
                        // Only android_health_connect accepts record types; another source naming them is refused.
                        healthConnectRecordTypes = if (moduleId == AndroidCollectionSource.HEALTH_CONNECT) {
                            setOf(HealthConnectRecordType.STEPS)
                        } else {
                            null
                        },
                    ),
                )), ios = IosCollectionSection())

            val stamped = stampDataCollectionSettingsVersion(
                null, update(setting),
                priorFeatures = collectionFeatures,
                requestedFeatures = collectionFeatures,
            )

            assertEquals(
                60L,
                checkNotNull(dataCollection(stamped).android.sources.getValue(moduleId).collectionCadence).intervalSeconds,
            )
        }
    }

    @Test
    fun testRejectsJitterEvenForSupportedPullModules() {
        assertThrows(IllegalArgumentException::class.java) {
            validateClientSupportedCollectionPolicy(
                CollectionSettings(android = AndroidCollectionSection(mapOf(
                        AndroidCollectionSource.DEVICE_SETTINGS to AndroidSourceSetting(
                            enabled = true,
                            collectionCadence = CollectionCadence(intervalSeconds = 60, jitterSeconds = 5),
                        ),
                    )), ios = IosCollectionSection()),
            )
        }
    }

    private fun settings(setting: CollectionSettings): StudySettings =
        StudySettings(mapOf(StudySettingType.DataCollection to setting))

    @Test
    fun `disabling upload telemetry is rejected because the Play client refuses to enroll without it`() {
        val error = assertThrows(IllegalArgumentException::class.java) {
            validateClientSupportedCollectionPolicy(
                CollectionSettings(
                    android = AndroidCollectionSection(mapOf(AndroidCollectionSource.UPLOAD_DIAGNOSTICS to AndroidSourceSetting(enabled = false))),
                    ios = IosCollectionSection(),
                ),
            )
        }
        assertTrue(error.message.orEmpty(), error.message.orEmpty().contains("android_upload_diagnostics cannot be disabled"))
    }

    private fun update(setting: CollectionSettings): StudyUpdate = StudyUpdate(settings = settings(setting))

    private fun dataCollection(update: StudyUpdate): CollectionSettings =
        update.settings?.get(StudySettingType.DataCollection) as CollectionSettings
}
