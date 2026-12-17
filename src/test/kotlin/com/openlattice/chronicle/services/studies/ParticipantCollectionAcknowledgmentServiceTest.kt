package com.openlattice.chronicle.services.studies

import com.openlattice.chronicle.collection.AndroidFlavour
import com.openlattice.chronicle.collection.AndroidCollectionAcknowledgment
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.ScopedLogCapture
import com.openlattice.chronicle.collection.CollectionAcknowledgmentEntry
import com.openlattice.chronicle.collection.ConsentTrigger
import com.openlattice.chronicle.collection.CollectionPlatform
import com.openlattice.chronicle.collection.CollectionSource
import com.openlattice.chronicle.collection.IosBuild
import com.openlattice.chronicle.collection.IosCollectionAcknowledgment
import com.openlattice.chronicle.collection.IosCollectionSource
import com.openlattice.chronicle.storage.MobileCoverage
import com.openlattice.chronicle.storage.StorageResolver
import com.zaxxer.hikari.HikariDataSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.web.context.request.RequestContextHolder
import org.springframework.web.context.request.ServletRequestAttributes
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.Statement
import java.time.OffsetDateTime
import java.util.UUID

class ParticipantCollectionAcknowledgmentServiceTest {
    private val studyId = UUID.randomUUID()
    private val participantId = "participant-1"
    private val sourceRandomDeviceId = "device-1"
    private val randomDeviceId = com.openlattice.chronicle.util.RandomDeviceIdUtils.deriveRandomDeviceId(
        studyId,
        participantId,
        sourceRandomDeviceId,
    )
    private val accessCodeId = UUID.randomUUID()
    private val apiKeyId = UUID.randomUUID()
    private val digest = "a".repeat(64)
    private val policyVersion = "consent-2026-08-17"

    @Test
    fun `enrollment decision persists only after exact authoritative evidence and module partition`() {
        val fixture = fixture(authority())
        val acknowledgment = enrollmentAcknowledgment()

        val entry = fixture.service.recordAcknowledgment(
            studyId,
            participantId,
            sourceRandomDeviceId,
            apiKeyId,
            acknowledgment,
        )

        verify(fixture.statement).setString(5, "[\"android_battery\"]")
        verify(fixture.statement).setString(10, "[\"android_usage_events\"]")
        verify(fixture.statement).setString(11, "[\"android_sensor_accelerometer\"]")
        verify(fixture.statement).setInt(9, 7)
        verify(fixture.statement).setString(13, policyVersion)
        verify(fixture.statement).setString(14, digest)
        verify(fixture.statement).setLong(15, 1L)
        verify(fixture.statement).setString(16, "android")
        verify(fixture.statement).setString(17, "research")
        verify(fixture.statement).setObject(18, accessCodeId)
        verify(fixture.statement).setObject(19, apiKeyId)
        assertEquals(listOf(7), fixture.loadedSettingsVersions)
        assertEquals(acknowledgment.unavailableSources, entry.unavailableSources)
        assertEquals(7, entry.settingsVersion)
        assertEquals(policyVersion, entry.disclosureVersion)
        assertEquals(digest, entry.manifestDigest)
    }

    @Test
    fun `recording log fingerprints acknowledgment and study identifiers`() {
        val capture = ScopedLogCapture(ParticipantCollectionAcknowledgmentService::class.java, pattern = "%m")
        val captured = capture.messages

        val entry = try {
            fixture(authority()).service.recordAcknowledgment(
                studyId,
                participantId,
                sourceRandomDeviceId,
                apiKeyId,
                enrollmentAcknowledgment(),
            )
        } finally {
            capture.close()
        }

        val log = captured.joinToString("\n")
        assertTrue("acknowledgment fingerprint missing from log: $log", log.contains("acknowledgment:"))
        assertTrue("study fingerprint missing from log: $log", log.contains("study:"))
        assertFalse("raw acknowledgment ID leaked into log: $log", log.contains(entry.id.toString()))
        assertFalse("raw study ID leaked into log: $log", log.contains(studyId.toString()))
    }

    @Test
    fun `enrollment rejects every client evidence mismatch before insert`() {
        val mismatches = listOf(
            enrollmentAcknowledgment().copy(settingsVersion = 8),
            enrollmentAcknowledgment().copy(disclosureVersion = "other"),
            enrollmentAcknowledgment().copy(manifestDigest = "b".repeat(64)),
            enrollmentAcknowledgment().copy(
                acknowledgedSources = setOf(AndroidCollectionSource.USAGE_EVENTS),
                declinedSources = setOf(AndroidCollectionSource.BATTERY),
            ),
            enrollmentAcknowledgment().copy(
                acknowledgedSources = setOf(AndroidCollectionSource.BATTERY),
                declinedSources = emptySet(),
                unavailableSources = emptySet(),
            ),
        )

        mismatches.forEach { acknowledgment ->
            val fixture = fixture(authority())
            assertThrows(CollectionAcknowledgmentRejectedException::class.java) {
                fixture.service.recordAcknowledgment(studyId, participantId, sourceRandomDeviceId, apiKeyId, acknowledgment)
            }
            verify(fixture.statement, never()).executeUpdate()
        }
    }

    @Test
    fun `acknowledgment without authoritative evidence can never be accepted`() {
        listOf(
            enrollmentAcknowledgment().copy(settingsVersion = null),
            enrollmentAcknowledgment().copy(disclosureVersion = null, manifestDigest = null),
        ).forEach { acknowledgment ->
            val fixture = fixture(authority())
            assertThrows(CollectionAcknowledgmentRejectedException::class.java) {
                fixture.service.recordAcknowledgment(studyId, participantId, sourceRandomDeviceId, apiKeyId, acknowledgment)
            }
            verify(fixture.statement, never()).executeUpdate()
        }
    }

    @Test
    fun `study or enrollment state failures stay request level so the phone keeps the acknowledgment`() {
        val fixture = fixture(authority(), loadFailure = IllegalArgumentException("Study participant policy is unavailable"))
        val failure = assertThrows(IllegalArgumentException::class.java) {
            fixture.service.recordAcknowledgment(studyId, participantId, sourceRandomDeviceId, apiKeyId, enrollmentAcknowledgment())
        }
        assertFalse(failure is CollectionAcknowledgmentRejectedException)
    }

    @Test
    fun `exact enrollment acknowledgment retry returns the durable receipt without another insert`() {
        val acknowledgment = enrollmentAcknowledgment()
        val existing = CollectionAcknowledgmentEntry(
            id = UUID.randomUUID(),
            studyId = studyId,
            participantId = participantId,
            sourceRandomDeviceId = sourceRandomDeviceId,
            platform = acknowledgment.platform,
            build = acknowledgment.buildName,
            acknowledgedSources = acknowledgment.acknowledgedSources,
            acknowledgedAt = acknowledgment.acknowledgedAt,
            declinedSources = acknowledgment.declinedSources,
            unavailableSources = acknowledgment.unavailableSources,
            trigger = acknowledgment.trigger,
            recordedAt = OffsetDateTime.parse("2026-08-17T12:00:01Z"),
            appVersion = acknowledgment.appVersion,
            settingsVersion = acknowledgment.settingsVersion,
            disclosureVersion = acknowledgment.disclosureVersion,
            manifestDigest = acknowledgment.manifestDigest,
        )
        val fixture = fixture(authority(), existing)

        val mark = Mockito.mock(ResultSet::class.java)
        Mockito.`when`(mark.next()).thenReturn(true)
        Mockito.`when`(mark.getBoolean(1)).thenReturn(true)
        Mockito.`when`(mark.getString("system_identifier")).thenReturn("1234")
        Mockito.`when`(mark.getString("timeline")).thenReturn("1")
        Mockito.`when`(mark.getString("current_lsn")).thenReturn("0/ABC")
        Mockito.`when`(fixture.context.executeQuery(Mockito.anyString())).thenReturn(mark)
        val request = MockHttpServletRequest()
        RequestContextHolder.setRequestAttributes(ServletRequestAttributes(request))
        val replay = try {
            fixture.service.recordAcknowledgment(studyId, participantId, sourceRandomDeviceId, apiKeyId, acknowledgment)
        } finally {
            RequestContextHolder.resetRequestAttributes()
        }
        Mockito.inOrder(fixture.connection, fixture.context).apply {
            verify(fixture.connection).commit()
            verify(fixture.context).executeQuery("SELECT * FROM public.chronicle_coverage()")
        }
        assertEquals("0/ABC", (request.getAttribute(MobileCoverage.attribute) as MobileCoverage).accepted)
        assertEquals(existing, replay)
        verify(fixture.statement, never()).executeUpdate()
    }

    @Test
    fun `changed enrollment retry is rejected instead of contradicting the durable receipt`() {
        val acknowledgment = enrollmentAcknowledgment()
        val existing = CollectionAcknowledgmentEntry(
            studyId = studyId,
            participantId = participantId,
            sourceRandomDeviceId = sourceRandomDeviceId,
            platform = acknowledgment.platform,
            build = acknowledgment.buildName,
            acknowledgedSources = acknowledgment.acknowledgedSources,
            acknowledgedAt = acknowledgment.acknowledgedAt,
            declinedSources = acknowledgment.declinedSources,
            unavailableSources = acknowledgment.unavailableSources,
            trigger = acknowledgment.trigger,
            appVersion = acknowledgment.appVersion,
            settingsVersion = acknowledgment.settingsVersion,
            disclosureVersion = acknowledgment.disclosureVersion,
            manifestDigest = acknowledgment.manifestDigest,
        )
        val fixture = fixture(authority(), existing)
        val changed = acknowledgment.copy(
            acknowledgedSources = setOf(AndroidCollectionSource.USAGE_EVENTS),
            declinedSources = setOf(AndroidCollectionSource.BATTERY),
        )

        assertThrows(CollectionAcknowledgmentRejectedException::class.java) {
            fixture.service.recordAcknowledgment(studyId, participantId, sourceRandomDeviceId, apiKeyId, changed)
        }
        verify(fixture.statement, never()).executeUpdate()
    }

    @Test
    fun `delayed reconsent accepts its server issued historical revision after latest advances`() {
        val historicalAuthority = authority().copy(
            latestSettingsVersion = 9,
            decisionEnabledSources = setOf(AndroidCollectionSource.BATTERY),
            decisionRequiredSources = emptySet(),
        )
        val delayed = enrollmentAcknowledgment().copy(
            acknowledgedSources = setOf(AndroidCollectionSource.BATTERY),
            declinedSources = emptySet(),
            unavailableSources = emptySet(),
            trigger = ConsentTrigger.SETTINGS_CHANGE,
            settingsVersion = 7,
        )
        val fixture = fixture(historicalAuthority)

        val entry = fixture.service.recordAcknowledgment(
            studyId, participantId, sourceRandomDeviceId, apiKeyId, delayed,
        )

        assertEquals(7, entry.settingsVersion)
    }

    @Test
    fun `later decision ahead of server state stays queued and succeeds when the server catches up`() {
        val futureAuthority = authority().copy(
            latestSettingsVersion = 9,
            decisionSettingsVersion = 10,
            decisionEnabledSources = setOf(AndroidCollectionSource.BATTERY),
            decisionRequiredSources = emptySet(),
        )
        val acknowledgment = enrollmentAcknowledgment().copy(
            acknowledgedSources = setOf(AndroidCollectionSource.BATTERY),
            declinedSources = emptySet(),
            unavailableSources = emptySet(),
            trigger = ConsentTrigger.SETTINGS_CHANGE,
            settingsVersion = 10,
        )
        val fixture = fixture(futureAuthority)

        val failure = assertThrows(IllegalArgumentException::class.java) {
            fixture.service.recordAcknowledgment(
                studyId, participantId, sourceRandomDeviceId, apiKeyId, acknowledgment,
            )
        }
        assertFalse(failure is CollectionAcknowledgmentRejectedException)
        verify(fixture.statement, never()).executeUpdate()

        val recovered = fixture(futureAuthority.copy(latestSettingsVersion = 10))
        val entry = recovered.service.recordAcknowledgment(
            studyId, participantId, sourceRandomDeviceId, apiKeyId, acknowledgment,
        )
        assertEquals(acknowledgment.settingsVersion, entry.settingsVersion)
    }

    @Test
    fun `later decision must retain the immutable enrollment disclosure`() {
        val acknowledgment = enrollmentAcknowledgment().copy(
            trigger = ConsentTrigger.PARTICIPANT_TOGGLE,
            disclosureVersion = "unissued-disclosure",
        )
        val fixture = fixture(authority())

        assertThrows(CollectionAcknowledgmentRejectedException::class.java) {
            fixture.service.recordAcknowledgment(
                studyId, participantId, sourceRandomDeviceId, apiKeyId, acknowledgment,
            )
        }
        verify(fixture.statement, never()).executeUpdate()
    }

    @Test
    fun `later decision cannot cite a server revision older than this device enrollment`() {
        val preEnrollmentAuthority = authority().copy(
            latestSettingsVersion = 9,
            decisionSettingsVersion = 6,
            decisionEnabledSources = setOf(AndroidCollectionSource.BATTERY),
            decisionRequiredSources = emptySet(),
        )
        val acknowledgment = enrollmentAcknowledgment().copy(
            acknowledgedSources = setOf(AndroidCollectionSource.BATTERY),
            declinedSources = emptySet(),
            unavailableSources = emptySet(),
            trigger = ConsentTrigger.SETTINGS_CHANGE,
            settingsVersion = 6,
        )
        val fixture = fixture(preEnrollmentAuthority)

        assertThrows(CollectionAcknowledgmentRejectedException::class.java) {
            fixture.service.recordAcknowledgment(
                studyId, participantId, sourceRandomDeviceId, apiKeyId, acknowledgment,
            )
        }
        verify(fixture.statement, never()).executeUpdate()
    }

    @Test
    fun `settings change may decline a newly required module as halted consent evidence`() {
        val requiredAuthority = authority().copy(
            latestSettingsVersion = 9,
            decisionSettingsVersion = 9,
            decisionEnabledSources = setOf(AndroidCollectionSource.BATTERY),
            decisionRequiredSources = setOf(AndroidCollectionSource.BATTERY),
        )
        val declined = enrollmentAcknowledgment().copy(
            acknowledgedSources = emptySet(),
            declinedSources = setOf(AndroidCollectionSource.BATTERY),
            unavailableSources = emptySet(),
            trigger = ConsentTrigger.SETTINGS_CHANGE,
            settingsVersion = 9,
        )

        val settingsFixture = fixture(requiredAuthority)
        val halted = settingsFixture.service.recordAcknowledgment(
            studyId, participantId, sourceRandomDeviceId, apiKeyId, declined,
        )
        assertEquals(ConsentTrigger.SETTINGS_CHANGE, halted.trigger)

        val withdrawalFixture = fixture(requiredAuthority)
        val entry = withdrawalFixture.service.recordAcknowledgment(
            studyId,
            participantId,
            sourceRandomDeviceId,
            apiKeyId,
            declined.copy(trigger = ConsentTrigger.WITHDRAWAL),
        )
        assertEquals(ConsentTrigger.WITHDRAWAL, entry.trigger)
    }

    @Test
    fun `participant toggle cannot silently decline a required module without the halt flow`() {
        val requiredAuthority = authority().copy(
            latestSettingsVersion = 9,
            decisionSettingsVersion = 9,
            decisionEnabledSources = setOf(AndroidCollectionSource.BATTERY),
            decisionRequiredSources = setOf(AndroidCollectionSource.BATTERY),
        )
        val inconsistent = enrollmentAcknowledgment().copy(
            acknowledgedSources = emptySet(),
            declinedSources = setOf(AndroidCollectionSource.BATTERY),
            unavailableSources = emptySet(),
            trigger = ConsentTrigger.PARTICIPANT_TOGGLE,
            settingsVersion = 9,
        )
        val fixture = fixture(requiredAuthority)

        assertThrows(CollectionAcknowledgmentRejectedException::class.java) {
            fixture.service.recordAcknowledgment(
                studyId, participantId, sourceRandomDeviceId, apiKeyId, inconsistent,
            )
        }
        verify(fixture.statement, never()).executeUpdate()
    }

    /**
     * A re-consent must cite the settings revision the server issued for that decision. Citing a later revision that
     * did not change collection (here 9, while the decision was issued at 8) is permanently refused, never stored.
     */
    @Test
    fun `re-consent citing a revision other than the issued decision revision is refused`() {
        val fixture = fixture(authority().copy(
            latestSettingsVersion = 9,
            decisionSettingsVersion = 8,
            decisionRequiredSources = emptySet(),
        ))
        val reconsent = enrollmentAcknowledgment().copy(
            acknowledgedSources = setOf(AndroidCollectionSource.BATTERY),
            declinedSources = emptySet(),
            unavailableSources = emptySet(),
            trigger = ConsentTrigger.SETTINGS_CHANGE,
            settingsVersion = 9,
        )

        val refused = assertThrows(CollectionAcknowledgmentRejectedException::class.java) {
            fixture.service.recordAcknowledgment(studyId, participantId, sourceRandomDeviceId, apiKeyId, reconsent)
        }

        assertEquals("settingsVersion does not match the server-issued decision revision", refused.message)
        verify(fixture.statement, never()).executeUpdate()
    }

    // An Android build collects battery on every device, so no decision may call it unavailable: the acknowledgment cannot
    // be read at all, on either path, including a body whose repeated JSON key rewrote the field during decoding.
    @Test
    fun `an android acknowledgment cannot call a source its build always collects unavailable`() {
        val post = enrollmentAcknowledgment().copy(
            acknowledgedSources = emptySet(),
            trigger = ConsentTrigger.SETTINGS_CHANGE,
            settingsVersion = 9,
        )
        for (acknowledgment in listOf(enrollmentAcknowledgment().copy(acknowledgedSources = emptySet()), post)) {
            val refused = assertThrows(IllegalArgumentException::class.java) {
                acknowledgment.copy(unavailableSources = setOf(AndroidCollectionSource.BATTERY, AndroidCollectionSource.SENSOR_ACCELEROMETER))
            }
            assertEquals("The research build collects android_battery on every device; it cannot be unavailable", refused.message)
            // A repeated key sets the field after the constructor ran; the service checks the build again.
            val smuggled = decodeWithRepeatedUnavailableKey(acknowledgment)
            assertEquals(setOf(AndroidCollectionSource.BATTERY, AndroidCollectionSource.SENSOR_ACCELEROMETER), smuggled.unavailableSources)
            val fixture = fixture(authority())
            val rejected = assertThrows(CollectionAcknowledgmentRejectedException::class.java) {
                fixture.service.recordAcknowledgment(studyId, participantId, sourceRandomDeviceId, apiKeyId, smuggled)
            }
            assertEquals("The research build collects android_battery on every device; it cannot be unavailable", rejected.message)
            verify(fixture.statement, never()).executeUpdate()
        }
    }

    @Test
    fun `an iphone cannot enroll with a required research build source unavailable but can when it is optional`() {
        val enabled = setOf<CollectionSource>(IosCollectionSource.SCREEN_TIME, IosCollectionSource.BATTERY,
            IosCollectionSource.MOTION_ACTIVITY)
        val required = setOf<CollectionSource>(IosCollectionSource.SCREEN_TIME, IosCollectionSource.BATTERY)
        val iphone = authority().copy(
            enrollmentEnabledSources = enabled,
            enrollmentRequiredSources = required,
            decisionEnabledSources = enabled,
            decisionRequiredSources = required,
            devicePlatform = CollectionPlatform.ios,
        )
        val acknowledgment = IosCollectionAcknowledgment(
            build = IosBuild.app_store,
            acknowledgedSources = setOf(IosCollectionSource.SCREEN_TIME),
            unavailableSources = setOf(IosCollectionSource.BATTERY, IosCollectionSource.MOTION_ACTIVITY),
            acknowledgedAt = OffsetDateTime.parse("2026-08-17T12:00:00Z"),
            trigger = ConsentTrigger.ENROLLMENT,
            appVersion = "1.0.0",
            settingsVersion = 7,
            disclosureVersion = policyVersion,
            manifestDigest = digest,
        )

        val requiredFixture = fixture(iphone)
        val unavailable = assertThrows(CollectionAcknowledgmentRejectedException::class.java) {
            requiredFixture.service.recordAcknowledgment(studyId, participantId, sourceRandomDeviceId, apiKeyId, acknowledgment)
        }
        assertEquals(
            "Required source(s) ios_battery cannot be collected on this device; it cannot enroll in this study",
            unavailable.message,
        )
        verify(requiredFixture.statement, never()).executeUpdate()

        val optional = iphone.copy(
            enrollmentRequiredSources = setOf(IosCollectionSource.SCREEN_TIME),
            decisionRequiredSources = setOf(IosCollectionSource.SCREEN_TIME),
        )
        val entry = fixture(optional).service.recordAcknowledgment(
            studyId, participantId, sourceRandomDeviceId, apiKeyId, acknowledgment,
        )

        assertEquals(CollectionPlatform.ios, entry.platform)
        assertEquals(IosBuild.app_store.name, entry.build)
        assertEquals(setOf(IosCollectionSource.SCREEN_TIME), entry.acknowledgedSources)
        assertEquals(setOf(IosCollectionSource.BATTERY, IosCollectionSource.MOTION_ACTIVITY), entry.unavailableSources)

        val withheld = acknowledgment.copy(
            acknowledgedSources = emptySet(),
            declinedSources = setOf(IosCollectionSource.SCREEN_TIME),
        )
        val refused = assertThrows(CollectionAcknowledgmentRejectedException::class.java) {
            fixture(optional).service.recordAcknowledgment(studyId, participantId, sourceRandomDeviceId, apiKeyId, withheld)
        }
        assertEquals("Every required source must be accepted at enrollment", refused.message)

        val android = assertThrows(CollectionAcknowledgmentRejectedException::class.java) {
            fixture(iphone).service.recordAcknowledgment(
                studyId, participantId, sourceRandomDeviceId, apiKeyId, enrollmentAcknowledgment(),
            )
        }
        assertEquals("A ios device cannot report android collection decisions", android.message)
    }

    @Test
    fun `enrollment refuses required unavailable sources on both platforms and accepts them as optional`() {
        val android = enrollmentAcknowledgment().copy(
            flavour = AndroidFlavour.open,
            declinedSources = emptySet(),
            unavailableSources = setOf(AndroidCollectionSource.HEALTH_CONNECT),
        )
        val ios = IosCollectionAcknowledgment(
            build = IosBuild.app_store,
            acknowledgedSources = setOf(IosCollectionSource.SCREEN_TIME),
            unavailableSources = setOf(IosCollectionSource.BATTERY),
            acknowledgedAt = android.acknowledgedAt,
            trigger = ConsentTrigger.ENROLLMENT,
            appVersion = android.appVersion,
            settingsVersion = android.settingsVersion,
            disclosureVersion = android.disclosureVersion,
            manifestDigest = android.manifestDigest,
        )
        val cases = listOf(
            android,
            android.copy(unavailableSources = setOf(AndroidCollectionSource.SENSOR_ACCELEROMETER)),
            ios,
            ios.copy(build = IosBuild.research, unavailableSources = setOf(IosCollectionSource.MOTION_ACTIVITY)),
        )
        for (acknowledgment in cases) {
            val sources = acknowledgment.acknowledgedSources + acknowledgment.unavailableSources
            val required = authority().copy(
                enrollmentEnabledSources = sources,
                enrollmentRequiredSources = sources,
                decisionEnabledSources = sources,
                decisionRequiredSources = sources,
                devicePlatform = acknowledgment.platform,
            )
            val requiredFixture = fixture(required)
            val refused = assertThrows(CollectionAcknowledgmentRejectedException::class.java) {
                requiredFixture.service.recordAcknowledgment(
                    studyId, participantId, sourceRandomDeviceId, apiKeyId, acknowledgment,
                )
            }
            assertTrue(refused.message.orEmpty().contains(acknowledgment.unavailableSources.single().id))
            verify(requiredFixture.statement, never()).executeUpdate()

            val optionalFixture = fixture(required.copy(
                enrollmentRequiredSources = acknowledgment.acknowledgedSources,
                decisionRequiredSources = acknowledgment.acknowledgedSources,
            ))
            val entry = optionalFixture.service.recordAcknowledgment(
                studyId, participantId, sourceRandomDeviceId, apiKeyId, acknowledgment,
            )
            verify(optionalFixture.statement).executeUpdate()
            assertEquals(acknowledgment.unavailableSources, entry.unavailableSources)
        }
    }

    @Test
    fun `required unavailable refusal lists sorted ids before checking required acceptance`() {
        val unavailable = linkedSetOf(AndroidCollectionSource.SENSOR_GYROSCOPE, AndroidCollectionSource.SENSOR_ACCELEROMETER)
        val required = unavailable + AndroidCollectionSource.BATTERY
        val acknowledgment = enrollmentAcknowledgment().copy(
            acknowledgedSources = emptySet(),
            declinedSources = setOf(AndroidCollectionSource.BATTERY),
            unavailableSources = unavailable,
        )
        val fixture = fixture(authority().copy(enrollmentEnabledSources = required, enrollmentRequiredSources = required))

        val refused = assertThrows(CollectionAcknowledgmentRejectedException::class.java) {
            fixture.service.recordAcknowledgment(studyId, participantId, sourceRandomDeviceId, apiKeyId, acknowledgment)
        }

        assertEquals(
            "Required source(s) android_sensor_accelerometer, android_sensor_gyroscope cannot be collected on this " +
                "device; it cannot enroll in this study",
            refused.message,
        )
        verify(fixture.statement, never()).executeUpdate()
    }

    @Test
    fun `settings change still accepts a required source reported unavailable after enrollment`() {
        val acknowledgment = enrollmentAcknowledgment().copy(trigger = ConsentTrigger.SETTINGS_CHANGE)
        val required = authority().copy(
            decisionRequiredSources = setOf(AndroidCollectionSource.BATTERY, AndroidCollectionSource.SENSOR_ACCELEROMETER),
        )
        val fixture = fixture(required)

        val entry = fixture.service.recordAcknowledgment(
            studyId, participantId, sourceRandomDeviceId, apiKeyId, acknowledgment,
        )

        verify(fixture.statement).executeUpdate()
        assertEquals(ConsentTrigger.SETTINGS_CHANGE, entry.trigger)
        assertEquals(acknowledgment.unavailableSources, entry.unavailableSources)
    }

    private fun decodeWithRepeatedUnavailableKey(acknowledgment: AndroidCollectionAcknowledgment): AndroidCollectionAcknowledgment {
        // Any mapper that tolerates repeated keys; the production mapper refuses them (JacksonSecurityConfigTest).
        val mapper = com.openlattice.chronicle.configuration.JacksonSecurityConfig().secureObjectMapper().copy()
            .configure(com.fasterxml.jackson.core.JsonParser.Feature.STRICT_DUPLICATE_DETECTION, false)
        val body = mapper.writeValueAsString(acknowledgment).removeSuffix("}") +
            ",\"unavailableSources\":[\"android_battery\",\"android_sensor_accelerometer\"]}"
        return mapper.readValue(body, AndroidCollectionAcknowledgment::class.java)
    }

    private fun enrollmentAcknowledgment() = AndroidCollectionAcknowledgment(flavour = AndroidFlavour.research, 
        acknowledgedSources = setOf(AndroidCollectionSource.BATTERY),
        acknowledgedAt = OffsetDateTime.parse("2026-08-17T12:00:00Z"),
        declinedSources = setOf(AndroidCollectionSource.USAGE_EVENTS),
        unavailableSources = setOf(AndroidCollectionSource.SENSOR_ACCELEROMETER),
        trigger = ConsentTrigger.ENROLLMENT,
        appVersion = "1.0.0",
        settingsVersion = 7,
        disclosureVersion = policyVersion,
        manifestDigest = digest,
    )

    private fun authority() = CollectionAcknowledgmentAuthority(
        accessCodeId = accessCodeId,
        apiKeyId = apiKeyId,
        enrollmentManifestDigest = digest,
        enrollmentSettingsVersion = 7,
        enrollmentDisclosureVersion = policyVersion,
        enrollmentEnabledSources = setOf(
            AndroidCollectionSource.BATTERY,
            AndroidCollectionSource.USAGE_EVENTS,
            AndroidCollectionSource.SENSOR_ACCELEROMETER,
        ),
        enrollmentRequiredSources = setOf(AndroidCollectionSource.BATTERY),
        latestSettingsVersion = 7,
        immutableDisclosureVersion = policyVersion,
        decisionSettingsVersion = 7,
        decisionEnabledSources = setOf(
            AndroidCollectionSource.BATTERY,
            AndroidCollectionSource.USAGE_EVENTS,
            AndroidCollectionSource.SENSOR_ACCELEROMETER,
        ),
        decisionRequiredSources = setOf(AndroidCollectionSource.BATTERY),
        devicePlatform = CollectionPlatform.android,
    )

    private fun fixture(
        authority: CollectionAcknowledgmentAuthority,
        existingEnrollment: CollectionAcknowledgmentEntry? = null,
        loadFailure: Exception? = null,
    ): Fixture {
        val storageResolver = Mockito.mock(StorageResolver::class.java)
        val dataSource = Mockito.mock(HikariDataSource::class.java)
        val connection = Mockito.mock(Connection::class.java)
        val metadata = Mockito.mock(java.sql.DatabaseMetaData::class.java)
        Mockito.`when`(connection.metaData).thenReturn(metadata)
        Mockito.`when`(metadata.databaseMajorVersion).thenReturn(18)
        val statement = Mockito.mock(PreparedStatement::class.java)
        val contextStatement = Mockito.mock(Statement::class.java)
        Mockito.`when`(storageResolver.getPlatformStorage()).thenReturn(dataSource)
        Mockito.`when`(dataSource.connection).thenReturn(connection)
        var autoCommit = true
        Mockito.doAnswer { autoCommit = it.getArgument(0); null }.`when`(connection).autoCommit = Mockito.anyBoolean()
        Mockito.`when`(connection.autoCommit).thenAnswer { autoCommit }
        Mockito.`when`(connection.createStatement()).thenReturn(contextStatement)
        Mockito.`when`(connection.prepareStatement(Mockito.anyString())).thenReturn(statement)
        Mockito.`when`(statement.executeUpdate()).thenReturn(1)
        // An iOS-style decision without a sequence takes the next one from the database.
        val loadedSettingsVersions = mutableListOf<Int>()
        val nextSeq = Mockito.mock(ResultSet::class.java)
        Mockito.`when`(nextSeq.next()).thenReturn(true)
        Mockito.`when`(nextSeq.getLong(1)).thenReturn(1L)
        Mockito.`when`(statement.executeQuery()).thenReturn(nextSeq)
        val service = ParticipantCollectionAcknowledgmentService(
            storageResolver = storageResolver,
            authorityLoader = {
                    _, loadedStudy, loadedParticipant, loadedDevice, loadedApiKey, loadedSettingsVersion ->
                loadFailure?.let { throw it }
                require(loadedStudy == studyId)
                require(loadedParticipant == participantId)
                require(loadedDevice == randomDeviceId)
                require(loadedApiKey == apiKeyId)
                loadedSettingsVersions += loadedSettingsVersion
                authority
            },
            enrollmentReplayLoader = { _, loadedAccessCodeId, loadedApiKeyId ->
                require(loadedAccessCodeId == accessCodeId)
                require(loadedApiKeyId == apiKeyId)
                existingEnrollment
            },
        )
        return Fixture(service, statement, loadedSettingsVersions, connection, contextStatement)
    }

    private data class Fixture(
        val service: ParticipantCollectionAcknowledgmentService,
        val statement: PreparedStatement,
        val loadedSettingsVersions: List<Int>,
        val connection: Connection,
        val context: Statement,
    )
}
