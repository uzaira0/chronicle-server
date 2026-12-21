package com.openlattice.chronicle.services.enrollment

import com.openlattice.chronicle.collection.IosCollectionSection
import com.openlattice.chronicle.collection.IosCollectionSource
import com.openlattice.chronicle.collection.AndroidCollectionSection
import com.openlattice.chronicle.collection.AndroidCollectionSettings
import com.openlattice.chronicle.collection.CollectionPlatform
import com.openlattice.chronicle.collection.CollectionSettings
import com.openlattice.chronicle.collection.AndroidSourceSetting
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.geekbeast.mappers.mappers.ObjectMappers
import com.openlattice.chronicle.android.AndroidSensorSetting
import com.openlattice.chronicle.android.AndroidSensorType
import com.openlattice.chronicle.collection.CollectionCadence
import com.openlattice.chronicle.collection.HealthConnectRecordType
import com.openlattice.chronicle.services.participantaccess.EnrollmentAccessCodeScope
import com.openlattice.chronicle.services.participantaccess.EnrollmentAttemptBinding
import com.openlattice.chronicle.services.participantaccess.ParticipantFormAccessService
import com.openlattice.chronicle.services.studies.StudyService
import com.openlattice.chronicle.collection.IosSourceSetting
import com.openlattice.chronicle.study.CollectionModeSetting
import com.openlattice.chronicle.study.CollectionPreset
import com.openlattice.chronicle.study.SilenceFormSetting
import com.openlattice.chronicle.study.EnrollmentManifest
import com.openlattice.chronicle.study.Study
import com.openlattice.chronicle.study.StudyParticipantPolicy
import com.openlattice.chronicle.study.StudySettingType
import com.openlattice.chronicle.study.StudySettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.kotlin.any
import org.mockito.kotlin.eq
import java.time.OffsetDateTime
import java.sql.Connection
import java.util.LinkedHashMap
import java.util.UUID
import com.openlattice.chronicle.sources.AndroidDevice
import org.springframework.web.server.ResponseStatusException

class EnrollmentManifestServiceTest {
    private val studyService = Mockito.mock(StudyService::class.java)
    private val accessService = Mockito.mock(ParticipantFormAccessService::class.java)
    private val studyId = UUID.fromString("00000000-0000-0000-0000-000000000123")
    private val participantId = "participant-1"
    private val accessCode = "a".repeat(64)
    private val issuedAt = OffsetDateTime.parse("2026-08-17T12:00:00Z")
    private val expiresAt = OffsetDateTime.parse("2026-08-24T12:00:00Z")
    private val policy = StudyParticipantPolicy(
        responsibleInstitution = "Example Research Institute",
        serverOperator = "Example Research Institute",
        researchContact = "research@example.org",
        purpose = "Understand mobility patterns",
        expectedDuration = "30 days",
        procedures = "Run Chronicle in the background",
        foreseeableRisks = "Battery use and privacy risk",
        expectedBenefits = "No direct benefit",
        dataUseAndSharing = "De-identified research analysis",
        retentionAndDeletion = "Delete after five years",
        privacyPolicyUrl = "https://research.example.org/privacy",
        withdrawalUrl = "https://research.example.org/withdraw",
        consentDocumentUrl = "https://research.example.org/consent",
        version = "2026-08-17",
        effectiveAt = OffsetDateTime.parse("2026-08-17T00:00:00Z"),
    )
    private val collectionSettings = CollectionSettings(android = AndroidCollectionSection(linkedMapOf(
            AndroidCollectionSource.BATTERY to AndroidSourceSetting(enabled = true),
            AndroidCollectionSource.USAGE_EVENTS to AndroidSourceSetting(enabled = false),
        )), ios = IosCollectionSection(), settingsVersion = 7)
    private val scope = EnrollmentAccessCodeScope(
        accessCodeId = UUID.fromString("00000000-0000-0000-0000-000000000456"),
        studyId = studyId,
        participantId = participantId,
        issuedAt = issuedAt,
        expiresAt = expiresAt,
    )
    private val attemptId = UUID.fromString("00000000-0000-0000-0000-000000000789").toString()
    private val sourceRandomDeviceId = "android-installation-1"
    private val sourceDevice = AndroidDevice(
        device = "pixel",
        model = "Pixel 9",
        codename = "tokay",
        brand = "google",
        osVersion = "16",
        sdkVersion = "36",
        product = "tokay",
    )
    private val proposedKey = "ck_01234567_0123456789ABCDEFGHIJKLMNOPQRSTUV" // gitleaks:allow -- deterministic test credential

    @Test
    fun withdrawalModeIsBoundIntoTheCanonicalManifestDigest() {
        val service = serviceWithStudy(collectionSettings)
        val keepStudy = study(collectionSettings, withdrawalMode = com.openlattice.chronicle.study.WithdrawalMode.KEEP_PRIOR_DATA)
        Mockito.`when`(studyService.getStudy(studyId)).thenReturn(keepStudy)
        val preview = service.getPreview(studyId, participantId, accessCode, CollectionPlatform.android)
        assertEquals(com.openlattice.chronicle.study.WithdrawalMode.KEEP_PRIOR_DATA, preview.manifest.withdrawalMode)
        val original = manifest(collectionSettings)
        val keep = original.copy(withdrawalMode = com.openlattice.chronicle.study.WithdrawalMode.KEEP_PRIOR_DATA)
        assertFalse(EnrollmentManifestDigest.compute(original) == EnrollmentManifestDigest.compute(keep))
        assertEquals(EnrollmentManifestDigest.compute(keep), EnrollmentManifestDigest.compute(keep.copy()))
    }

    @Test
    fun `preview returns authoritative study policy and current collection settings without consuming code`() {
        val service = serviceWithStudy(collectionSettings)

        val preview = service.getPreview(studyId, participantId, accessCode, CollectionPlatform.android)

        assertEquals("https://research.example.org", preview.manifest.serverOrigin)
        assertEquals(studyId, preview.manifest.studyId)
        assertEquals(participantId, preview.manifest.participantId)
        assertEquals(policy, preview.manifest.participantPolicy)
        assertEquals(AndroidCollectionSource.activeSources, preview.manifest.collectionSettings.sources.keys)
        assertEquals(collectionSettings.settingsVersion, preview.manifest.settingsVersion)
        assertEquals(issuedAt, preview.manifest.issuedAt)
        assertEquals(expiresAt, preview.manifest.expiresAt)
        assertTrue(preview.manifestDigest.matches(Regex("^[0-9a-f]{64}$")))
    }

    @Test
    fun enrollmentBindsOriginalChronicleAndSilenceHoursForBothPlatforms() {
        val required = setOf(AndroidCollectionSource.USAGE_EVENTS, AndroidCollectionSource.USER_IDENTIFICATION)
        val settings = collectionSettings.copy(
            android = AndroidCollectionSection(AndroidCollectionSource.activeSources.associateWith {
                AndroidSourceSetting(enabled = it in required, required = it in required)
            }),
            ios = IosCollectionSection(IosCollectionSource.activeSources.associateWith { IosSourceSetting(enabled = false) }),
        )
        val service = serviceWithStudy(settings)
        val old = service.getPreview(studyId, participantId, accessCode, CollectionPlatform.android)
        assertFalse(old.manifest.collectionSettings.originalChronicle)
        assertEquals(null, old.manifest.collectionSettings.silentAfterHours)
        val base = study(settings)
        val original = Study(
            studyId = studyId, title = base.title, description = base.description, contact = base.contact, modules = base.modules,
            settings = StudySettings(base.settings + mapOf(
                StudySettingType.CollectionMode to CollectionModeSetting(CollectionPreset.ORIGINAL_CHRONICLE),
                StudySettingType.SilenceForm to SilenceFormSetting(silentAfterHours = 12),
            )),
        )
        Mockito.`when`(studyService.getStudy(studyId)).thenReturn(original)
        for (platform in listOf(CollectionPlatform.android, CollectionPlatform.ios)) {
            val preview = service.getPreview(studyId, participantId, accessCode, platform)
            val projected = preview.manifest.collectionSettings
            assertEquals(settings.effectiveSources(platform), projected.sources)
            assertTrue(projected.originalChronicle)
            assertEquals(12, projected.silentAfterHours)
        }
        assertEquals(EnrollmentAuthorization.STUDY_CHANGED, authorize(service, old.manifestDigest))
    }

    // An iPhone reviews the iOS projection and its enrollment binds the iOS decisions; the Android manifest's digest
    // is a different study state for it, so it cannot enroll an iPhone.
    @Test
    fun `an iphone reviews and binds the iOS projection only`() {
        val service = serviceWithStudy(collectionSettings)
        val ios = service.getPreview(studyId, participantId, accessCode, CollectionPlatform.ios)
        val android = service.getPreview(studyId, participantId, accessCode, CollectionPlatform.android)
        assertEquals(CollectionPlatform.ios, ios.manifest.collectionSettings.platform)
        assertEquals(IosCollectionSource.activeSources, ios.manifest.collectionSettings.sources.keys)
        assertFalse(ios.manifestDigest == android.manifestDigest)

        val iphone = com.openlattice.chronicle.sources.IOSDevice("iOS", "iPhone16,1", "iPhone", "18.1")
        fun attempt(digest: String) = service.authorizeEnrollmentAttempt(
            studyId, participantId, accessCode, digest, attemptId, sourceRandomDeviceId, iphone, proposedKey,
        )
        assertEquals(EnrollmentAuthorization.STUDY_CHANGED, attempt(android.manifestDigest))
        val binding = org.mockito.kotlin.argumentCaptor<EnrollmentAttemptBinding>()
        Mockito.`when`(accessService.authorizeEnrollmentAttempt(eq(accessCode), eq(studyId), eq(participantId), binding.capture(), any()))
            .thenAnswer { invocation ->
                invocation.getArgument<(Connection, EnrollmentAccessCodeScope) -> Boolean>(4)(Mockito.mock(Connection::class.java), scope)
            }
        assertEquals(EnrollmentAuthorization.AUTHORIZED, attempt(ios.manifestDigest))
        assertEquals(collectionSettings.ios.effectiveEnabledSources(), binding.firstValue.enrollmentEnabledSources)
        assertEquals(collectionSettings.ios.effectiveRequiredSources(), binding.firstValue.enrollmentRequiredSources)
    }

    @Test
    fun featureOffManifestDisablesStoredCollectorsBeforeEnrollment() {
        val service = serviceWithStudy(collectionSettings, collectionEnabled = false)
        val preview = service.getPreview(studyId, participantId, accessCode, CollectionPlatform.android)

        assertEquals(setOf(AndroidCollectionSource.UPLOAD_DIAGNOSTICS), preview.manifest.collectionSettings.sources.filterValues { it.enabled }.keys)
        assertEquals(collectionSettings.settingsVersion, preview.manifest.settingsVersion)
        assertEquals(EnrollmentAuthorization.AUTHORIZED, authorize(service, preview.manifestDigest))
    }

    @Test
    fun `preview rejects a signed collection policy the Play client cannot enforce`() {
        // A field a source does not accept never reaches a device (the projection drops it); a jittered cadence does.
        val unsupportedSettings = CollectionSettings(android = AndroidCollectionSection(mapOf(
                AndroidCollectionSource.BATTERY to AndroidSourceSetting(
                    enabled = true,
                    collectionCadence = CollectionCadence(intervalSeconds = 600, jitterSeconds = 30),
                ),
            )), ios = IosCollectionSection())
        val service = serviceWithStudy(unsupportedSettings)

        val error = assertThrows(IllegalArgumentException::class.java) {
            service.getPreview(studyId, participantId, accessCode, CollectionPlatform.android)
        }

        assertTrue(error.message.orEmpty().contains("android_battery.collectionCadence.jitterSeconds is not supported"))
    }

    @Test
    fun `preview fails closed when the study has no participant policy`() {
        val incompleteStudy = Study(
            studyId = studyId,
            title = "Mobility Study",
        modules = mapOf(com.openlattice.chronicle.study.StudyFeature.CHRONICLE_DATA_COLLECTION to emptyMap<String, Any>()),
            description = "Study description",
            contact = "research@example.org",
            settings = StudySettings(
                mapOf(StudySettingType.DataCollection to collectionSettings),
            ),
        )
        Mockito.`when`(accessService.resolveEnrollmentAccessCode(accessCode, studyId, participantId)).thenReturn(scope)
        Mockito.`when`(studyService.getStudy(studyId)).thenReturn(incompleteStudy)
        val service = EnrollmentManifestService(studyService, accessService, "https://research.example.org")

        val exception = assertThrows(ResponseStatusException::class.java) {
            service.getPreview(studyId, participantId, accessCode, CollectionPlatform.android)
        }

        assertEquals(409, exception.statusCode.value())
    }

    @Test
    fun `public preview rejects settings without a versioned collection revision`() {
        val studyWithRawAudioField = Study(
            studyId = studyId,
            title = "Legacy sensor study",
            contact = "research@example.org",
            settings = StudySettings(
                mapOf(
                    StudySettingType.ParticipantPolicy to policy,
                ),
            ),
        )
        Mockito.`when`(accessService.resolveEnrollmentAccessCode(accessCode, studyId, participantId)).thenReturn(scope)
        Mockito.`when`(studyService.getStudy(studyId)).thenReturn(studyWithRawAudioField)
        val service = EnrollmentManifestService(studyService, accessService, "https://research.example.org")

        val exception = assertThrows(ResponseStatusException::class.java) {
            service.getPreview(studyId, participantId, accessCode, CollectionPlatform.android)
        }

        assertEquals(409, exception.statusCode.value())
        assertTrue(exception.reason.orEmpty().contains("versioned DataCollection"))
    }

    @Test
    fun `canonical digest is stable when module insertion order changes`() {
        val first = manifest(collectionSettings)
        val reversedModules = LinkedHashMap<AndroidCollectionSource, AndroidSourceSetting>().apply {
            collectionSettings.android.sources.entries.reversed().forEach { (moduleId, setting) -> put(moduleId, setting) }
        }
        val second = manifest(collectionSettings.copy(android = AndroidCollectionSection(reversedModules)))

        assertEquals(EnrollmentManifestDigest.compute(first), EnrollmentManifestDigest.compute(second))
    }

    @Test
    fun `canonical digest is stable when health record set insertion order changes`() {
        val firstSettings = CollectionSettings(android = AndroidCollectionSection(mapOf(
                AndroidCollectionSource.HEALTH_CONNECT to AndroidSourceSetting(
                    enabled = true,
                    healthConnectRecordTypes = linkedSetOf(
                        HealthConnectRecordType.STEPS,
                        HealthConnectRecordType.DISTANCE,
                    ),
                ),
            )), ios = IosCollectionSection())
        val secondSettings = firstSettings.copy(
            android = AndroidCollectionSection(mapOf(
                AndroidCollectionSource.HEALTH_CONNECT to firstSettings.android.sources.getValue(AndroidCollectionSource.HEALTH_CONNECT)
                    .copy(
                        healthConnectRecordTypes = linkedSetOf(
                            HealthConnectRecordType.DISTANCE,
                            HealthConnectRecordType.STEPS,
                        ),
                    ),
            )),
        )

        assertEquals(
            EnrollmentManifestDigest.compute(manifest(firstSettings)),
            EnrollmentManifestDigest.compute(manifest(secondSettings)),
        )
    }

    @Test
    fun `canonical digest is stable for nested sensor sets and omits removed capture policy fields`() {
        val firstSettings = CollectionSettings(android = AndroidCollectionSection(linkedMapOf(
                AndroidCollectionSource.SENSOR_ACCELEROMETER to AndroidSourceSetting(
                    enabled = true,
                    sensorPolicy = AndroidSensorSetting(
                        sensors = linkedSetOf(AndroidSensorType.accelerometer, AndroidSensorType.gyroscope),
                    ),
                ),
                AndroidCollectionSource.AUDIO_CONTENT to AndroidSourceSetting(
                    enabled = true,
                ),
            )), ios = IosCollectionSection())
        val secondSettings = firstSettings.copy(
            android = AndroidCollectionSection(linkedMapOf(
                AndroidCollectionSource.AUDIO_CONTENT to firstSettings.android.sources.getValue(AndroidCollectionSource.AUDIO_CONTENT),
                AndroidCollectionSource.SENSOR_ACCELEROMETER to
                    firstSettings.android.sources.getValue(AndroidCollectionSource.SENSOR_ACCELEROMETER).copy(
                        sensorPolicy = AndroidSensorSetting(
                            sensors = linkedSetOf(AndroidSensorType.gyroscope, AndroidSensorType.accelerometer),
                        ),
                    ),
            )),
        )

        assertEquals(
            EnrollmentManifestDigest.compute(manifest(firstSettings)),
            EnrollmentManifestDigest.compute(manifest(secondSettings)),
        )

        val publishedManifest = ObjectMappers.getJsonMapper().writeValueAsString(manifest(firstSettings))
        listOf(
            "audioCapturePolicy",
            "captureWindowSeconds",
            "captureIntervalSeconds",
            "maxDailyCaptureMinutes",
            "gateOnForegroundMedia",
            "excludedAppPackages",
        ).forEach { removedRawAudioField ->
            assertFalse(publishedManifest.contains(removedRawAudioField))
        }
    }

    /** A QR code that was cancelled, expired or never issued shows the participant an invalid-credential error. */
    @Test
    fun `preview of an unknown or spent enrollment code is unauthorized`() {
        val service = serviceWithStudy(collectionSettings)
        val error = assertThrows(ResponseStatusException::class.java) {
            service.getPreview(studyId, participantId, "b".repeat(64), CollectionPlatform.android)
        }
        assertEquals(401, error.statusCode.value())
        assertEquals("Invalid enrollment credential", error.reason)
    }

    @Test
    fun `configured public origin rejects an out of range port`() {
        listOf(0, 70_000).forEach { port ->
            assertThrows(IllegalArgumentException::class.java) {
                EnrollmentManifestService(studyService, accessService, "https://research.example.org:$port")
            }
        }
    }

    @Test
    fun `final enrollment rejects a stale digest without binding the invitation`() {
        val service = serviceWithStudy(collectionSettings)

        assertEquals(EnrollmentAuthorization.STUDY_CHANGED, authorize(service, "0".repeat(64)))

        verify(accessService, never()).authorizeEnrollmentAttempt(
            eq(accessCode),
            eq(studyId),
            eq(participantId),
            any(),
            any(),
        )
    }

    @Test
    fun `final enrollment binds code only after current manifest digest matches`() {
        val service = serviceWithStudy(collectionSettings)
        val digest = service.getPreview(studyId, participantId, accessCode, CollectionPlatform.android).manifestDigest

        assertEquals(EnrollmentAuthorization.AUTHORIZED, authorize(service, digest))

        verify(accessService).authorizeEnrollmentAttempt(
            eq(accessCode),
            eq(studyId),
            eq(participantId),
            any(),
            any(),
        )
    }

    @Test
    fun `final enrollment binds the canonical request and proposed credential hashes`() {
        val service = serviceWithStudy(collectionSettings)
        val digest = service.getPreview(studyId, participantId, accessCode, CollectionPlatform.android).manifestDigest
        val binding = org.mockito.kotlin.argumentCaptor<EnrollmentAttemptBinding>()
        Mockito.`when`(
            accessService.authorizeEnrollmentAttempt(
                eq(accessCode),
                eq(studyId),
                eq(participantId),
                binding.capture(),
                any(),
            ),
        ).thenAnswer { invocation ->
            val predicate = invocation.getArgument<(Connection, EnrollmentAccessCodeScope) -> Boolean>(4)
            predicate(Mockito.mock(Connection::class.java), scope)
        }

        assertEquals(
            EnrollmentAuthorization.AUTHORIZED,
            service.authorizeEnrollmentAttempt(
                studyId,
                participantId,
                accessCode,
                digest,
                attemptId,
                sourceRandomDeviceId,
                sourceDevice,
                proposedKey,
            ),
        )

        assertEquals(UUID.fromString(attemptId), binding.firstValue.attemptId)
        assertEquals(studyId, binding.firstValue.studyId)
        assertEquals(participantId, binding.firstValue.participantId)
        assertEquals(digest, binding.firstValue.manifestDigest)
        assertTrue(binding.firstValue.sourceDeviceHash.matches(Regex("^[0-9a-f]{64}$")))
        assertTrue(binding.firstValue.requestHash.matches(Regex("^[0-9a-f]{64}$")))
        assertTrue(binding.firstValue.proposedApiKeyHash.matches(Regex("^[0-9a-f]{64}$")))
        assertFalse(binding.firstValue.proposedApiKeyHash.contains(proposedKey))
        assertEquals(collectionSettings.settingsVersion, binding.firstValue.enrollmentSettingsVersion)
        assertEquals(policy.version, binding.firstValue.enrollmentDisclosureVersion)
        assertEquals(collectionSettings.android.effectiveEnabledSources(), binding.firstValue.enrollmentEnabledSources)
        assertEquals(
            collectionSettings.android.effectiveSources().filterValues { it.enabled && it.required }.keys,
            binding.firstValue.enrollmentRequiredSources,
        )
    }

    @Test
    fun `malformed attempt or proposed credential is rejected before storage`() {
        val service = serviceWithStudy(collectionSettings)
        val sourceDevice = Mockito.mock(com.openlattice.chronicle.sources.SourceDevice::class.java)

        assertEquals(
            EnrollmentAuthorization.REFUSED,
            service.authorizeEnrollmentAttempt(
                studyId, participantId, accessCode, "b".repeat(64), "not-a-uuid",
                "source", sourceDevice, "ck_short",
            ),
        )
        verify(accessService, never()).authorizeEnrollmentAttempt(
            eq(accessCode), eq(studyId), eq(participantId), any(), any(),
        )
    }

    // The phone used to learn the result only at its next five-second retry after a 503 (19 Dec: 10-15 s per enrollment).
    @Test
    fun `enrollment answers once the consent copy is durable instead of returning 503`() {
        serviceWithStudy(collectionSettings)
        var calls = 0
        Mockito.`when`(accessService.authorizeEnrollmentAttempt(eq(accessCode), eq(studyId), eq(participantId), any(), any()))
            .thenAnswer { invocation ->
                if (++calls < 3) throw com.openlattice.chronicle.storage.ConsentCopyPending()
                invocation.getArgument<(Connection, EnrollmentAccessCodeScope) -> Boolean>(4)(Mockito.mock(Connection::class.java), scope)
            }
        val pauses = mutableListOf<java.time.Duration>()
        val service = EnrollmentManifestService(studyService, accessService, "https://research.example.org",
            com.openlattice.chronicle.storage.ConsentCopyWait(pause = { pauses += it })) { _, _ -> study(collectionSettings) }
        val digest = service.getPreview(studyId, participantId, accessCode, CollectionPlatform.android).manifestDigest

        assertEquals(EnrollmentAuthorization.AUTHORIZED, authorize(service, digest))
        assertEquals(3, calls)
        assertEquals(listOf(java.time.Duration.ofMillis(200), java.time.Duration.ofMillis(200)), pauses)
    }

    private fun serviceWithStudy(settings: CollectionSettings, collectionEnabled: Boolean = true): EnrollmentManifestService {
        val currentStudy = study(settings, collectionEnabled)
        Mockito.`when`(accessService.resolveEnrollmentAccessCode(accessCode, studyId, participantId)).thenReturn(scope)
        Mockito.`when`(
            accessService.resolveEnrollmentAccessCodeForRequest(accessCode, studyId, participantId),
        ).thenReturn(scope)
        Mockito.`when`(studyService.getStudy(studyId)).thenReturn(currentStudy)
        Mockito.`when`(
            accessService.authorizeEnrollmentAttempt(
                eq(accessCode),
                eq(studyId),
                eq(participantId),
                any(),
                any(),
            ),
        ).thenAnswer { invocation ->
            val predicate = invocation.getArgument<(Connection, EnrollmentAccessCodeScope) -> Boolean>(4)
            predicate(Mockito.mock(Connection::class.java), scope)
        }
        return EnrollmentManifestService(
            studyService,
            accessService,
            "https://research.example.org",
        ) { _, _ -> currentStudy }
    }

    private fun authorize(service: EnrollmentManifestService, digest: String): EnrollmentAuthorization =
        service.authorizeEnrollmentAttempt(
            studyId,
            participantId,
            accessCode,
            digest,
            attemptId,
            sourceRandomDeviceId,
            sourceDevice,
            proposedKey,
        )

    private fun study(settings: CollectionSettings, collectionEnabled: Boolean = true,
                      withdrawalMode: com.openlattice.chronicle.study.WithdrawalMode = com.openlattice.chronicle.study.WithdrawalMode.ERASE): Study =
                          Study(
        studyId = studyId,
        title = "Mobility Study",
        modules = if (collectionEnabled) mapOf(com.openlattice.chronicle.study.StudyFeature.CHRONICLE_DATA_COLLECTION to emptyMap<String, Any>(
            )) else emptyMap(),
        description = "Study description",
        contact = "research@example.org",
        settings = StudySettings(
            mapOf(
                StudySettingType.ParticipantPolicy to policy,
                StudySettingType.Withdrawal to com.openlattice.chronicle.study.StudyWithdrawalSetting(mode = withdrawalMode),
                StudySettingType.DataCollection to settings,
            ),
        ),
    )

    private fun manifest(settings: CollectionSettings): EnrollmentManifest = EnrollmentManifest(
        serverOrigin = "https://research.example.org",
        studyId = studyId,
        participantId = participantId,
        studyTitle = "Mobility Study",
        studyDescription = "Study description",
        participantPolicy = policy,
        // The map as given, in its insertion order: the digest, not the projection, must make the order irrelevant.
        collectionSettings = AndroidCollectionSettings(settings.version, settings.settingsVersion, settings.android.sources),
        settingsVersion = settings.settingsVersion,
        issuedAt = issuedAt,
        expiresAt = expiresAt,
    )
}
