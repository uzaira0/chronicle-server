package com.openlattice.chronicle.controllers

import com.openlattice.chronicle.configuration.MobileApiRequestFilter.Companion.WIRE_BYTES
import com.openlattice.chronicle.services.upload.SensorReceipt
import org.springframework.mock.web.MockHttpServletRequest
import com.openlattice.chronicle.collection.CollectionPlatform
import com.openlattice.chronicle.android.AndroidDeviceSensorAvailability
import com.openlattice.chronicle.android.AndroidSensorSample
import com.openlattice.chronicle.android.UploadReceipt
import com.openlattice.chronicle.android.ChronicleData
import com.openlattice.chronicle.collection.AndroidCollectionAcknowledgment
import com.openlattice.chronicle.collection.BatterySample
import com.openlattice.chronicle.collection.IosCollectionAcknowledgment
import com.openlattice.chronicle.collection.AndroidReleaseDiagnostics
import com.openlattice.chronicle.collection.AndroidUploadDiagnosticEvent
import com.openlattice.chronicle.sources.SourceDevice
import com.openlattice.chronicle.study.EnrollmentPreviewResponse
import com.openlattice.chronicle.study.EnrollmentResponse
import com.openlattice.chronicle.study.StudyApi.Companion.ANDROID_PATH
import com.openlattice.chronicle.study.StudyApi.Companion.COLLECTION_ACK_PATH
import com.openlattice.chronicle.study.StudyApi.Companion.IOS_PATH
import com.openlattice.chronicle.study.StudyApi.Companion.PARTICIPANT_ID_PATH
import com.openlattice.chronicle.study.StudyApi.Companion.PARTICIPANT_PATH
import com.openlattice.chronicle.study.StudyApi.Companion.STUDY_ID_PATH
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.mockito.Mockito
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoMoreInteractions
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter
import com.openlattice.chronicle.configuration.JacksonSecurityConfig
import java.util.UUID

/**
 * StudyV4Controller is the CURRENT mobile ingestion surface (enroll + android
 * usage/sensors/battery + iOS sensors + sensor-availability). It is a pure
 * pass-through: every v4 endpoint forwards to the injected legacy StudyController.
 *
 * Before this test the v4 surface had ZERO coverage, and 5 of its 6 endpoints are
 * absent from chronicle.yaml — so the GET-only contract fuzzer cannot reach them
 * either. The risk for a pass-through layer is mis-delegation: a copy-paste that
 * routes /battery to uploadAndroidSensorData, or that drops the X-Chronicle-Random-Device-Id
 * header. These tests pin, per endpoint, that the request is forwarded verbatim to
 * the correct StudyController method (and to no other), and that its result is
 * returned unchanged. StudyController is mocked; the delegate's own behavior is
 * covered by StudyControllerTest and the Testcontainers e2e suite.
 */
class StudyV4ControllerTest {

    private val studyController = Mockito.mock(StudyController::class.java)
    private val applicationContext = AnnotationConfigApplicationContext()
    private lateinit var controller: StudyV4Controller

    private val studyId = UUID.randomUUID()
    private val participantId = "participant-1"
    private val randomDeviceId = "device-abc"

    @Before
    fun setUp() {
        applicationContext.beanFactory.registerSingleton("studyController", studyController)
        applicationContext.register(StudyV4Controller::class.java)
        applicationContext.refresh()
        controller = applicationContext.getBean(StudyV4Controller::class.java)
    }

    @After
    fun tearDown() {
        applicationContext.close()
    }

    

    @Test
    fun decisionRecoveryRequiresExplicitOptInOnBothPlatforms() {
        val android = Mockito.mock(AndroidCollectionAcknowledgment::class.java)
        val ios = Mockito.mock(IosCollectionAcknowledgment::class.java)
        val old = DecisionReply("recorded")
        val signed = DecisionReply("recorded", 3, 7L, "v1.example")
        for (body in listOf(android, ios)) {
            Mockito.`when`(studyController.recordCollectionAcknowledgment(studyId, participantId, randomDeviceId, body, false))
                .thenReturn(old)
            Mockito.`when`(studyController.recordCollectionAcknowledgment(studyId, participantId, randomDeviceId, body, true))
                .thenReturn(signed)
        }
        assertSame(old, controller.reportCollectionAcknowledgmentV4(studyId, participantId, randomDeviceId, android))
        assertSame(old, controller.reportCollectionAcknowledgmentIosV4(studyId, participantId, randomDeviceId, ios, "other"))
        assertSame(signed, controller.reportCollectionAcknowledgmentV4(studyId, participantId, randomDeviceId, android, "v1"))
        assertSame(signed, controller.reportCollectionAcknowledgmentIosV4(studyId, participantId, randomDeviceId, ios, "v1"))
        val mapper = com.fasterxml.jackson.databind.ObjectMapper()
        assertEquals("""{"msg":"recorded"}""", mapper.writeValueAsString(old))
        assertEquals("v1.example", mapper.valueToTree<com.fasterxml.jackson.databind.JsonNode>(signed).get("receipt").asText())
    }

    @Test
    fun restoreHeaderDispatchesOnlyToTheOriginalPlatformsRecoveryHandler() {
        val mapper = JacksonSecurityConfig().secureObjectMapper()
        val mvc = MockMvcBuilders.standaloneSetup(controller)
            .setMessageConverters(MappingJackson2HttpMessageConverter(mapper)).build()
        val token = "v1." + "A".repeat(40)
        val seq = Long.MAX_VALUE
        val msg = "Restored collection acknowledgment ${UUID.randomUUID()}"
        for (platform in listOf(CollectionPlatform.android, CollectionPlatform.ios)) {
            Mockito.`when`(studyController.restoreCollectionDecision(
                kEq(studyId), kEq(participantId), kEq(randomDeviceId), kEq(platform), kAny(),
            )).thenAnswer {
                val proof = it.getArgument<DecisionRestore>(4)
                assertEquals(7, proof.settingsVersion)
                assertEquals(seq, proof.decisionSeq)
                assertEquals(token, proof.receipt)
                DecisionReply(msg, 7, seq)
            }
            fun request() = post("/v4/study/$studyId/participant/$participantId/${platform.name}/collection-ack")
                .header("X-Chronicle-Random-Device-Id", randomDeviceId)
                .contentType("application/json")
                .content("""{"settingsVersion":7,"decisionSeq":$seq,"receipt":"$token"}""")
            val response = mvc.perform(request().header("X-Chronicle-Decision-Receipt", "restore-v1"))
                .andReturn().response
            assertEquals(200, response.status)
            val body = mapper.readTree(response.contentAsByteArray)
            assertEquals(3, body.size())
            assertEquals(msg, body.required("msg").asText())
            assertEquals(7, body.required("settingsVersion").asInt())
            assertEquals(seq, body.required("decisionSeq").asLong())
            assertEquals(400, mvc.perform(request()).andReturn().response.status)
            for (bad in listOf("0", "7.5", "\"7\"", "9223372036854775808")) {
                val invalid = request().header("X-Chronicle-Decision-Receipt", "restore-v1")
                    .content("""{"settingsVersion":7,"decisionSeq":$bad,"receipt":"$token"}""")
                assertEquals(400, mvc.perform(invalid).andReturn().response.status)
            }
            verify(studyController).restoreCollectionDecision(
                kEq(studyId), kEq(participantId), kEq(randomDeviceId), kEq(platform), kAny(),
            )
        }
        verifyNoMoreInteractions(studyController)
    }

    @Test
    fun eachPlatformsCollectionAcknowledgmentHasItsOwnHandlerAndBody() {
        val participantPath = STUDY_ID_PATH + PARTICIPANT_PATH + PARTICIPANT_ID_PATH
        val expected = mapOf(
            "reportCollectionAcknowledgmentV4" to (ANDROID_PATH to AndroidCollectionAcknowledgment::class.java),
            "reportCollectionAcknowledgmentIosV4" to (IOS_PATH to IosCollectionAcknowledgment::class.java),
            "restoreAndroidDecisionV4" to (ANDROID_PATH to DecisionRestore::class.java),
            "restoreIosDecisionV4" to (IOS_PATH to DecisionRestore::class.java),
        )
        val handlers = StudyV4Controller::class.java.methods
            .filter { it.getAnnotation(PostMapping::class.java)?.path?.any { path -> path.endsWith(COLLECTION_ACK_PATH) } == true }
        assertEquals(expected.keys, handlers.map { it.name }.toSet())
        for (handler in handlers) {
            val (platformPath, body) = expected.getValue(handler.name)
            assertEquals(listOf(participantPath + platformPath + COLLECTION_ACK_PATH), handler.getAnnotation(PostMapping::class.java).path.toList())
            assertEquals(handler.name, 1, handler.parameterTypes.count { it == body })
        }
    }

    @Test
    fun iosBatteryProtobufSharesJsonPathAndForwardsEvidence() {
        val handlers = StudyV4Controller::class.java.methods.associateBy { it.name }
        fun mapping(name: String) = handlers.getValue(name).getAnnotation(PostMapping::class.java)
        val json = mapping("uploadIosBatteryV4")
        val protobuf = mapping("uploadIosBatteryProtobufV4")
        assertEquals(json.path.toList(), protobuf.path.toList())
        assertEquals("application/json", json.consumes.single())
        assertEquals("application/x-protobuf", protobuf.consumes.single())
        val body = byteArrayOf(10, 0)
        val receipt = UploadReceipt(setOf(UUID.randomUUID()), emptySet(), 4)
        Mockito.`when`(studyController.uploadIosBatteryProtobufV4(studyId, participantId, randomDeviceId, body, 4, 7L))
            .thenReturn(receipt)
        assertSame(receipt, controller.uploadIosBatteryProtobufV4(studyId, participantId, randomDeviceId, body, 4, 7L))
        verify(studyController).uploadIosBatteryProtobufV4(studyId, participantId, randomDeviceId, body, 4, 7L)
        verifyNoMoreInteractions(studyController)
    }

    @Test
    fun sensorProtobufKeepsTheJsonPathAndForwardsWireSize() {
        val handlers = StudyV4Controller::class.java.methods.associateBy { it.name }
        fun mapping(name: String) = handlers.getValue(name).getAnnotation(PostMapping::class.java)
        val json = mapping("uploadAndroidSensorDataReceiptV4")
        val protobuf = mapping("uploadAndroidSensorBurstsV4")
        assertEquals(json.path.toList(), protobuf.path.toList())
        assertEquals("application/json", json.consumes.single())
        assertEquals("application/x-protobuf", protobuf.consumes.single())
        val body = byteArrayOf(10, 0)
        val request = MockHttpServletRequest().apply { setAttribute(WIRE_BYTES, 12) }
        val receipt = SensorReceipt(emptyList(), emptyList(), 4)
        Mockito.`when`(studyController.uploadAndroidSensorBurstsV4(studyId, participantId, randomDeviceId, body, 4, 7L, 12))
            .thenReturn(receipt)
        assertSame(receipt, controller.uploadAndroidSensorBurstsV4(studyId, participantId, randomDeviceId, body, 4, 7L, request))
        verify(studyController).uploadAndroidSensorBurstsV4(studyId, participantId, randomDeviceId, body, 4, 7L, 12)
        verifyNoMoreInteractions(studyController)
    }

    @Test
    fun sensorReceiptForwardsSettingsEvidenceAndReturnsTheReceipt() {
        val samples = listOf(Mockito.mock(AndroidSensorSample::class.java))
        val receipt = UploadReceipt(setOf(UUID.randomUUID()), emptySet(), 4)
        Mockito.`when`(studyController.uploadAndroidSensorDataReceiptV4(studyId, participantId, randomDeviceId, samples, 4, 7L))
            .thenReturn(receipt)

        assertSame(receipt, controller.uploadAndroidSensorDataReceiptV4(studyId, participantId, randomDeviceId, samples, 4, 7L))
        verify(studyController).uploadAndroidSensorDataReceiptV4(studyId, participantId, randomDeviceId, samples, 4, 7L)
        verifyNoMoreInteractions(studyController)
    }

    @Test
    fun iosDiagnosticsForwardTheBoundDeviceAndExactReceipt() {
        val mapper = JacksonSecurityConfig().secureObjectMapper()
        val mvc = MockMvcBuilders.standaloneSetup(controller)
            .setMessageConverters(MappingJackson2HttpMessageConverter(mapper)).build()
        val json = java.io.File("../chronicle-models/fixtures/payloads/ios-upload-diagnostics/valid.json").readText()
        val diagnostics = mapper.readValue(json, com.openlattice.chronicle.collection.IosUploadDiagnostics::class.java)
        val receipt = UploadReceipt(setOf(diagnostics.events.single().id), emptySet(), 0)
        Mockito.`when`(studyController.uploadIosDiagnostics(studyId, participantId, randomDeviceId, diagnostics)).thenReturn(receipt)
        fun send(body: String) = mvc.perform(post("/v4/study/$studyId/participant/$participantId/ios/upload-diagnostics")
            .header("X-Chronicle-Random-Device-Id", randomDeviceId)
            .contentType("application/json").content(body)).andReturn().response
        val response = send(json)
        assertEquals(200, response.status)
        assertEquals(receipt, mapper.readValue(response.contentAsByteArray, UploadReceipt::class.java))
        assertEquals(400, send(json.replace("\"id\":", "\"stackTrace\":\"redacted\",\"id\":")).status)
        verify(studyController).uploadIosDiagnostics(studyId, participantId, randomDeviceId, diagnostics)
        verifyNoMoreInteractions(studyController)
    }

    @Test
    fun androidReleaseDiagnosticsAcceptOnlyAndroidCountersAndSpans() {
        val mapper = JacksonSecurityConfig().secureObjectMapper()
        val mvc = MockMvcBuilders.standaloneSetup(controller)
            .setMessageConverters(MappingJackson2HttpMessageConverter(mapper)).build()
        val json = java.io.File("../chronicle-models/fixtures/payloads/android-release-diagnostics/valid.json").readText()
        val batch = mapper.readValue(json, AndroidReleaseDiagnostics::class.java)
        val receipt = UploadReceipt(setOf(batch.releaseSpans.single().id), emptySet(), 0)
        Mockito.`when`(studyController.uploadAndroidReleaseDiagnostics(studyId, participantId, randomDeviceId, batch))
            .thenReturn(receipt)
        fun send(body: String) = mvc.perform(post("/v4/study/$studyId/participant/$participantId/android/release-diagnostics")
            .header("X-Chronicle-Random-Device-Id", randomDeviceId)
            .contentType("application/json").content(body)).andReturn().response
        val response = send(json)
        assertEquals(200, response.status)
        assertEquals(receipt, mapper.readValue(response.contentAsByteArray, UploadReceipt::class.java))
        assertEquals(400, send(json.replace("android_usage_events", "ios_screen_time")).status)
        assertEquals(400, send(json.replaceFirst("{", """{"events":[],""")).status)
        assertEquals(400, send("[]").status)
        verify(studyController).uploadAndroidReleaseDiagnostics(studyId, participantId, randomDeviceId, batch)
        verifyNoMoreInteractions(studyController)
    }

    @Test
    fun uploadDiagnosticsForwardsAuthenticatedPathIdentityAndBody() {
        val diagnostics = listOf(Mockito.mock(AndroidUploadDiagnosticEvent::class.java))
        val acknowledged = UploadReceipt(setOf(UUID.randomUUID()), emptySet(), 0)
        Mockito.`when`(
            studyController.uploadDiagnostics(studyId, participantId, randomDeviceId, diagnostics),
        ).thenReturn(acknowledged)

        assertSame(
            acknowledged,
            controller.uploadDiagnosticsV4(studyId, participantId, randomDeviceId, diagnostics),
        )
        verify(studyController).uploadDiagnostics(studyId, participantId, randomDeviceId, diagnostics)
        verifyNoMoreInteractions(studyController)
    }

    @Test
    fun enrollV4ForwardsTheReplaySafeEnrollmentHeaders() {
        val device = Mockito.mock(SourceDevice::class.java)
        val expected = Mockito.mock(EnrollmentResponse::class.java)
        val enrollmentCode = "a".repeat(64)
        val manifestDigest = "b".repeat(64)
        val attemptId = UUID.randomUUID().toString()
        val proposedApiKey = "ck_01234567_0123456789ABCDEFGHIJKLMNOPQRSTUV" // gitleaks:allow -- deterministic test credential
        Mockito.`when`(
            studyController.enrollV4(
                studyId,
                participantId,
                randomDeviceId,
                device,
                enrollmentCode,
                manifestDigest,
                attemptId,
                proposedApiKey,
            ),
        ).thenReturn(expected)

        val result = controller.enrollV4(
            studyId,
            participantId,
            randomDeviceId,
            device,
            enrollmentCode,
            manifestDigest,
            attemptId,
            proposedApiKey,
            MockHttpServletRequest(),
        )

        assertSame("enrollV4 must return the delegate's response unchanged", expected, result)
        verify(studyController).enrollV4(
            studyId,
            participantId,
            randomDeviceId,
            device,
            enrollmentCode,
            manifestDigest,
            attemptId,
            proposedApiKey,
        )
        verifyNoMoreInteractions(studyController)
    }

    @Test
    fun enrollmentPreviewForwardsTheScopedOneTimeCode() {
        val enrollmentCode = "c".repeat(64)
        val expected = Mockito.mock(EnrollmentPreviewResponse::class.java)
        Mockito.`when`(studyController.getEnrollmentPreviewV4(studyId, participantId, enrollmentCode, CollectionPlatform.ios))
            .thenReturn(expected)

        val result = controller.getEnrollmentPreviewV4(studyId, participantId, enrollmentCode, CollectionPlatform.ios)

        assertSame("preview must return the authoritative delegate response unchanged", expected, result)
        verify(studyController).getEnrollmentPreviewV4(studyId, participantId, enrollmentCode, CollectionPlatform.ios)
        verifyNoMoreInteractions(studyController)
    }

    @Test
    fun uploadAndroidUsageEventDataV4DelegatesToUsageUpload() {
        val data = Mockito.mock(ChronicleData::class.java)
        val receipt = UploadReceipt(setOf(UUID.randomUUID()), emptySet(), 1)
        Mockito.`when`(studyController.uploadAndroidUsageEventDataV4(studyId, participantId, randomDeviceId, data, 2, 7L))
            .thenReturn(receipt)

        val result = controller.uploadAndroidUsageEventDataV4(studyId, participantId, randomDeviceId, data, 2, 7L)

        assertEquals(receipt, result)
        verify(studyController).uploadAndroidUsageEventDataV4(studyId, participantId, randomDeviceId, data, 2, 7L)
        verifyNoMoreInteractions(studyController)
    }

    @Test
    fun uploadBatteryTelemetryV4DelegatesToBatteryUploadNotSensors() {
        // Regression guard: the battery endpoint must hit uploadBatteryTelemetry and
        // nothing else — a mis-paste to the sensor path would be caught by
        // verifyNoMoreInteractions below.
        val data = listOf(Mockito.mock(BatterySample::class.java))
        val receipt = UploadReceipt(setOf(UUID.randomUUID()), emptySet(), 3)
        Mockito.`when`(studyController.uploadBatteryTelemetryV4(studyId, participantId, randomDeviceId, data, 3, 7L))
            .thenReturn(receipt)

        val result = controller.uploadBatteryTelemetryV4(studyId, participantId, randomDeviceId, data, 3, 7L)

        assertSame(receipt, result)
        verify(studyController).uploadBatteryTelemetryV4(studyId, participantId, randomDeviceId, data, 3, 7L)
        verifyNoMoreInteractions(studyController)
    }

    @Test
    fun reportAndroidSensorAvailabilityV4DelegatesToAvailability() {
        val availability = Mockito.mock(AndroidDeviceSensorAvailability::class.java)
        Mockito.`when`(studyController.reportAndroidSensorAvailability(studyId, participantId, randomDeviceId, availability))
            .thenReturn(44)

        val result = controller.reportAndroidSensorAvailabilityV4(studyId, participantId, randomDeviceId, availability)

        assertEquals(44, result)
        verify(studyController).reportAndroidSensorAvailability(studyId, participantId, randomDeviceId, availability)
        verifyNoMoreInteractions(studyController)
    }

}
