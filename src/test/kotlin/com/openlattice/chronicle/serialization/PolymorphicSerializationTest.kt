package com.openlattice.chronicle.serialization

import com.openlattice.chronicle.collection.IosCollectionSection
import com.openlattice.chronicle.collection.AndroidCollectionSection
import com.openlattice.chronicle.collection.CollectionSettings
import com.openlattice.chronicle.collection.AndroidSourceSetting
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.collection.IosCollectionSource
import org.junit.Assert.assertThrows

import com.fasterxml.jackson.databind.JsonMappingException
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.geekbeast.mappers.mappers.ObjectMappers
import com.openlattice.chronicle.android.AndroidSensorSetting
import com.openlattice.chronicle.android.AndroidSensorType
import com.openlattice.chronicle.android.ChronicleData
import com.openlattice.chronicle.android.ChronicleUsageEvent
import com.openlattice.chronicle.android.ChronicleSample
import com.openlattice.chronicle.notifications.StudyNotificationSettings
import com.openlattice.chronicle.sources.AndroidDevice
import com.openlattice.chronicle.sources.IOSDevice
import com.openlattice.chronicle.sources.SourceDevice
import com.openlattice.chronicle.study.StudySetting
import com.openlattice.chronicle.study.StudySettingType
import com.openlattice.chronicle.study.StudySettings
import com.openlattice.chronicle.survey.SurveySettings
import com.openlattice.chronicle.timeusediary.TimeUseDiarySettings
import com.openlattice.chronicle.util.tests.TestDataFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.OffsetDateTime
import java.time.ZoneOffset

/**
 * Tests focused on polymorphic deserialization -- the most dangerous Jackson pattern.
 * These verify that JsonTypeInfo annotations work correctly for all subtype hierarchies.
 */
class PolymorphicSerializationTest {
    private val mapper: ObjectMapper = ObjectMappers.getJsonMapper()

    // ======================== StudySetting hierarchy ========================

    

    @Test
    fun testSurveySettingsAsStudySettingRoundTrip() {
        val original: StudySetting = SurveySettings(appUsageThresholdInSeconds = 600, deviceUsageThresholdInSeconds = 900)
        val json = mapper.writeValueAsString(original)
        assertTrue("Must include class marker", json.contains("SurveySettings"))
        val deserialized: StudySetting = mapper.readValue(json)
        assertTrue(deserialized is SurveySettings)
        assertEquals(600, (deserialized as SurveySettings).appUsageThresholdInSeconds)
    }

    @Test
    fun testTimeUseDiarySettingsAsStudySettingRoundTrip() {
        val original: StudySetting = TimeUseDiarySettings(language = "es", enableChangesForSherbrookeUniversity = true)
        val json = mapper.writeValueAsString(original)
        assertTrue("Must include class marker", json.contains("TimeUseDiarySettings"))
        val deserialized: StudySetting = mapper.readValue(json)
        assertTrue(deserialized is TimeUseDiarySettings)
        assertEquals("es", (deserialized as TimeUseDiarySettings).language)
    }

    @Test
    fun testStudyNotificationSettingsAsStudySettingRoundTrip() {
        val original: StudySetting = StudyNotificationSettings(
            labFriendlyName = "Neuro Lab",
            studyFriendlyName = "Sleep Study",
            notifyResearchers = true,
            gapFactor = 4, lowVolumePercent = 35, clockSkewSeconds = 300,
        )
        val json = mapper.writeValueAsString(original)
        assertTrue("Must include class marker", json.contains("StudyNotificationSettings"))
        val deserialized: StudySetting = mapper.readValue(json)
        assertTrue(deserialized is StudyNotificationSettings)
        assertEquals(original, deserialized)
        assertEquals("Neuro Lab", (deserialized as StudyNotificationSettings).labFriendlyName)
    }

    

    

    // ======= CollectionSettings (generalized DataCollection) =======

    @Test
    fun testAndroidDataCollectionSettingAsStudySettingRoundTrip() {
        val original: StudySetting = CollectionSettings(android = AndroidCollectionSection(mapOf(
                AndroidCollectionSource.USAGE_EVENTS to AndroidSourceSetting.defaultFor(AndroidCollectionSource.USAGE_EVENTS),
                AndroidCollectionSource.SENSOR_ACCELEROMETER to AndroidSourceSetting(
                    enabled = true,
                    sensorPolicy = AndroidSensorSetting(sensors = setOf(AndroidSensorType.accelerometer)),
                ),
            )), ios = IosCollectionSection())
        val json = mapper.writeValueAsString(original)
        assertTrue("Must include class marker", json.contains("CollectionSettings"))
        val deserialized: StudySetting = mapper.readValue(json)
        assertTrue(deserialized is CollectionSettings)
        val setting = deserialized as CollectionSettings
        assertEquals(2, setting.android.sources.size)
        assertEquals(CollectionSettings.CURRENT_VERSION, setting.version)
        assertTrue(setting.android.sources.getValue(AndroidCollectionSource.SENSOR_ACCELEROMETER).enabled)
        assertEquals(
            setOf(AndroidSensorType.accelerometer),
            setting.android.sources.getValue(AndroidCollectionSource.SENSOR_ACCELEROMETER).sensorPolicy?.sensors,
        )
    }

    @Test
    fun testAndroidDataCollectionSettingInStudySettingsMap() {
        val settings = StudySettings(mapOf(
            StudySettingType.DataCollection to CollectionSettings.defaults(),
        ))
        val json = mapper.writeValueAsString(settings)
        val deserialized: StudySettings = mapper.readValue(json)
        val dc = deserialized[StudySettingType.DataCollection]
        assertTrue("DataCollection must round-trip as CollectionSettings", dc is CollectionSettings)
        // Storage is sparse: defaults store no entries, and every active source of each section reads its default.
        val setting = dc as CollectionSettings
        assertEquals(CollectionSettings.defaults(), setting)
        assertEquals(AndroidCollectionSource.activeSources, setting.android.effectiveSources().keys)
        assertEquals(IosCollectionSource.activeSources, setting.ios.effectiveSources().keys)
    }

    @Test
    fun testAndroidDataCollectionSettingIgnoresUnknownModuleId() {
        // An id this build does not know (a future source) is set aside on read, not fatal.
        val json = """{
            "@class": "com.openlattice.chronicle.collection.CollectionSettings",
            "android": {"sources": {
                "android_usage_events": {"enabled": true},
                "totally_not_a_real_module": {"enabled": true}
            }},
            "ios": {"sources": {}},
            "version": 3
        }"""
        val deserialized: StudySetting = mapper.readValue(json)
        assertTrue(deserialized is CollectionSettings)
        val setting = deserialized as CollectionSettings
        assertEquals(setOf(AndroidCollectionSource.USAGE_EVENTS), setting.android.sources.keys)
        assertEquals(setOf("totally_not_a_real_module"), setting.android.rejectedSourceIds)
    }

    @Test
    fun testAndroidDataCollectionSettingCarriesNoSecrets() {
        // The DTO carries no apiKey / signing secret /
        // participantId. Assert the serialized form never contains those tokens.
        val json = mapper.writeValueAsString(CollectionSettings.defaults())
        listOf("apiKey", "MOBILE_SIGNING_SECRET", "participantId").forEach { forbidden ->
            assertTrue(
                "CollectionSettings JSON must not contain '$forbidden'",
                !json.contains(forbidden),
            )
        }
    }

    // ======================== Frontend-style JSON deserialization ========================

    @Test
    fun testFrontendStyleSurveySettingsJson() {
        val json = """{
            "Survey": {
                "@class": "com.openlattice.chronicle.survey.SurveySettings",
                "appUsageThresholdInSeconds": 300,
                "deviceUsageThresholdInSeconds": 600
            }
        }"""
        val settings: StudySettings = mapper.readValue(json)
        val survey = settings[StudySettingType.Survey] as SurveySettings
        assertEquals(300, survey.appUsageThresholdInSeconds)
        assertEquals(600, survey.deviceUsageThresholdInSeconds)
    }

    @Test
    fun testFrontendStyleNotificationsJson() {
        val json = """{
            "Notifications": {
                "@class": "com.openlattice.chronicle.notifications.StudyNotificationSettings",
                "labFriendlyName": "Research Lab",
                "studyFriendlyName": "Child Study",
                "notifyResearchers": true,
                "notifyOnEnrollment": true,
                "researcherPhoneNumbers": "+15551234567",
                "noDataUploaded": {"years": 0, "months": 0, "days": 2}
            }
        }"""
        val settings: StudySettings = mapper.readValue(json)
        val notif = settings[StudySettingType.Notifications] as StudyNotificationSettings
        assertEquals("Research Lab", notif.labFriendlyName)
        assertTrue(notif.notifyResearchers)
        assertTrue(notif.notifyOnEnrollment)
        assertEquals(2, notif.noDataUploaded.days.toInt())
        assertEquals(3, notif.gapFactor)
        assertEquals(50, notif.lowVolumePercent)
        assertEquals(600, notif.clockSkewSeconds)
    }

    @Test
    fun testFrontendStyleTimeUseDiarySettingsJson() {
        val json = """{
            "TimeUseDiary": {
                "@class": "com.openlattice.chronicle.timeusediary.TimeUseDiarySettings",
                "enableChangesForSherbrookeUniversity": true,
                "enableChangesForOhioStateUniversity": false,
                "language": "fr"
            }
        }"""
        val settings: StudySettings = mapper.readValue(json)
        val tud = settings[StudySettingType.TimeUseDiary] as TimeUseDiarySettings
        assertTrue(tud.enableChangesForSherbrookeUniversity)
        assertEquals("fr", tud.language)
    }

    

    

    @Test
    fun testFrontendStyleMixedSettingsJson() {
        val json = """{
            "Survey": {
                "@class": "com.openlattice.chronicle.survey.SurveySettings",
                "appUsageThresholdInSeconds": 180,
                "deviceUsageThresholdInSeconds": 180
            },
            "Notifications": {
                "@class": "com.openlattice.chronicle.notifications.StudyNotificationSettings",
                "labFriendlyName": "",
                "studyFriendlyName": "Test Study",
                "notifyResearchers": false
            },
            "TimeUseDiary": {
                "@class": "com.openlattice.chronicle.timeusediary.TimeUseDiarySettings",
                "language": "en",
                "enableChangesForSherbrookeUniversity": false,
                "enableChangesForOhioStateUniversity": false
            }
        }"""
        val settings: StudySettings = mapper.readValue(json)
        assertEquals(3, settings.size)
        assertTrue(settings[StudySettingType.Survey] is SurveySettings)
        assertTrue(settings[StudySettingType.Notifications] is StudyNotificationSettings)
        assertTrue(settings[StudySettingType.TimeUseDiary] is TimeUseDiarySettings)
    }

    // ======================== Wrong class type ========================

    @Test
    fun testWrongClassForStudySetting() {
        val json = """{"@class": "com.openlattice.chronicle.nonexistent.FakeClass", "someField": 42}"""
        assertThrows(JsonMappingException::class.java) {
            mapper.readValue<StudySetting>(json)
        }
    }

    @Test
    fun testWrongClassForSourceDevice() {
        val json = """{"@class": "com.openlattice.chronicle.sources.FakeDevice", "name": "test"}"""
        assertThrows(JsonMappingException::class.java) {
            mapper.readValue<SourceDevice>(json)
        }
    }

    // ======================== SourceDevice hierarchy ========================

    @Test
    fun testAndroidDeviceAsSourceDeviceRoundTrip() {
        val original: SourceDevice = AndroidDevice(
            device = "Pixel 7",
            model = "Pixel 7",
            codename = "panther",
            brand = "Google",
            osVersion = "14",
            sdkVersion = "34",
            product = "panther",
        )
        val json = mapper.writeValueAsString(original)
        assertEquals("com.openlattice.chronicle.sources.AndroidDevice", mapper.readTree(json)["@class"].asText())
        val deserialized: SourceDevice = mapper.readValue(json)
        assertTrue(deserialized is AndroidDevice)
        assertEquals("Pixel 7", (deserialized as AndroidDevice).model)
    }

    @Test
    fun testIOSDeviceAsSourceDeviceRoundTrip() {
        val original: SourceDevice = IOSDevice(
            systemName = "iOS",
            model = "iPhone 15 Pro",
            localizedModel = "iPhone",
            version = "17.2",
        )
        val json = mapper.writeValueAsString(original)
        assertEquals("com.openlattice.chronicle.sources.IOSDevice", mapper.readTree(json)["@class"].asText())
        val deserialized: SourceDevice = mapper.readValue(json)
        assertTrue(deserialized is IOSDevice)
        assertEquals(original, deserialized)
    }

    @Test
    fun testAndroidDeviceFromFrontendJson() {
        val json = """{
            "@class": "com.openlattice.chronicle.sources.AndroidDevice",
            "device": "Samsung Galaxy S23",
            "model": "SM-S911B",
            "codename": "dm1q",
            "brand": "samsung",
            "osVersion": "14",
            "sdkVersion": "34",
            "product": "dm1qxxx",
            "randomDeviceId": "device-abc-123",
            "additionalInfo": {"screenDensity": "440"},
            "fcmRegistrationToken": "fcm-tok-xyz"
        }"""
        val device: SourceDevice = mapper.readValue(json)
        assertTrue(device is AndroidDevice)
        val android = device as AndroidDevice
        assertEquals("samsung", android.brand)
        assertTrue(!mapper.readTree(mapper.writeValueAsString(android)).has("randomDeviceId"))
        assertEquals(1, android.additionalInfo.size)
    }

    @Test
    fun testIOSDeviceFromFrontendJson() {
        val json = """{
            "@class": "com.openlattice.chronicle.sources.IOSDevice",
            "name": "iPhone",
            "systemName": "iOS",
            "model": "iPhone",
            "localizedModel": "iPhone",
            "version": "17.0.2",
            "randomDeviceId": "E621E1F8-C36C-495A-93FC-0C247A3E6E5F",
            "apnDeviceToken": "apn_tok_abc"
        }"""
        val device: SourceDevice = mapper.readValue(json)
        assertTrue(device is IOSDevice)
        val ios = device as IOSDevice
        val metadata = mapper.readTree(mapper.writeValueAsString(ios))
        assertTrue(!metadata.has("name") && !metadata.has("randomDeviceId"))
        assertEquals("iOS", ios.systemName)
        assertEquals("apn_tok_abc", ios.apnDeviceToken)
    }

    // ======================== ChronicleSample hierarchy ========================

    @Test
    fun testChronicleUsageEventAsChronicleSampleRoundTrip() {
        val event = ChronicleUsageEvent(
            appPackageName = "com.example.app",
            interactionType = "Move to Foreground",
            timestamp = OffsetDateTime.now(ZoneOffset.UTC),
            timezone = "America/Chicago",
            user = "user1",
            applicationLabel = "Example",
            activityClass = "com.example.MainActivity",
            timezoneProvenance = "observed_change_log",
        )
        val json = mapper.writeValueAsString(event as ChronicleSample)
        assertTrue("Must include class marker", json.contains("ChronicleUsageEvent"))
        val deserialized: ChronicleSample = mapper.readValue(json)
        assertTrue(deserialized is ChronicleUsageEvent)
        assertEquals(event.activityClass, (deserialized as ChronicleUsageEvent).activityClass)
        assertEquals(event.timezoneProvenance, deserialized.timezoneProvenance)
    }

    @Test
    fun testChronicleDataPreservesSubtypes() {
        val data = TestDataFactory.chronicleUsageEvents(3)
        val json = mapper.writeValueAsString(data)
        assertTrue("Must include ChronicleUsageEvent class", json.contains("ChronicleUsageEvent"))
        val deserialized: ChronicleData = mapper.readValue(json)
        assertEquals(3, deserialized.size)
        deserialized.forEach { sample ->
            assertTrue("Each element should be ChronicleUsageEvent", sample is ChronicleUsageEvent)
        }
    }

    // ======================== StudySetting: verify type retention in map context ========================

    @Test
    fun testStudySettingsMapValuesRetainConcreteTypes() {
        val settings = StudySettings(mapOf(
            StudySettingType.Survey to SurveySettings(appUsageThresholdInSeconds = 42),
        ))
        val json = mapper.writeValueAsString(settings)
        val deserialized: StudySettings = mapper.readValue(json)

        val survey = deserialized[StudySettingType.Survey]!!
        assertTrue("Should be SurveySettings, was ${survey::class}", survey is SurveySettings)
        assertEquals(42, (survey as SurveySettings).appUsageThresholdInSeconds)

    }

    

    // ======================== Real production JSON from database ========================

    @Test
    fun testProductionStudySettingsJson() {
        val json = """{
            "Survey": {
                "@class": "com.openlattice.chronicle.survey.SurveySettings",
                "appUsageThresholdInSeconds": 180,
                "deviceUsageThresholdInSeconds": 180
            },
            "TimeUseDiary": {
                "@class": "com.openlattice.chronicle.timeusediary.TimeUseDiarySettings",
                "language": "en",
                "enableChangesForSherbrookeUniversity": false,
                "enableChangesForOhioStateUniversity": false
            },
            "Notifications": {
                "@class": "com.openlattice.chronicle.notifications.StudyNotificationSettings",
                "noDataUploaded": {"days": 1, "years": 0, "months": 0},
                "labFriendlyName": "",
                "notifyResearchers": false,
                "studyFriendlyName": "App Store Review Study",
                "notifyOnEnrollment": false,
                "researcherPhoneNumbers": ""
            }
        }"""
        val settings: StudySettings = mapper.readValue(json)
        assertEquals(3, settings.size)
        assertTrue(settings[StudySettingType.Survey] is SurveySettings)
        assertTrue(settings[StudySettingType.TimeUseDiary] is TimeUseDiarySettings)
        assertTrue(settings[StudySettingType.Notifications] is StudyNotificationSettings)
        assertEquals("App Store Review Study",
            (settings[StudySettingType.Notifications] as StudyNotificationSettings).studyFriendlyName)
    }
}
