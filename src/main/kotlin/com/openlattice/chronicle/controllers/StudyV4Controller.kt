package com.openlattice.chronicle.controllers


import com.fasterxml.jackson.annotation.JsonCreator
import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.databind.JsonNode
import com.openlattice.chronicle.generated.ChronicleHeaders
import com.openlattice.chronicle.services.upload.SensorReceipt
import com.openlattice.chronicle.configuration.MobileApiRequestFilter.Companion.WIRE_BYTES
import jakarta.servlet.http.HttpServletRequest
import com.openlattice.chronicle.services.upload.ScreenTimeUsageEnvelope
import com.codahale.metrics.annotation.Timed
import com.openlattice.chronicle.study.EnrollmentPreviewResponse
import com.openlattice.chronicle.study.EnrollmentResponse
import com.openlattice.chronicle.android.AndroidDeviceSensorAvailability
import com.openlattice.chronicle.android.AndroidSensorSample
import com.openlattice.chronicle.android.UploadReceipt
import com.openlattice.chronicle.android.ChronicleData
import com.openlattice.chronicle.collection.AndroidAudioActivityEvent
import com.openlattice.chronicle.collection.AndroidAudioContentEvent
import com.openlattice.chronicle.collection.AndroidInteractionEvent
import com.openlattice.chronicle.collection.AndroidNotificationActivityEvent
import com.openlattice.chronicle.collection.AndroidSleepEvent
import com.openlattice.chronicle.collection.AndroidActivityRecognitionEvent
import com.openlattice.chronicle.collection.AndroidHealthMetricEvent
import com.openlattice.chronicle.collection.AndroidConnectivityStateEvent
import com.openlattice.chronicle.collection.AndroidAppNetworkUsageEvent
import com.openlattice.chronicle.collection.AndroidDeviceSettingsEvent
import com.openlattice.chronicle.collection.AndroidReleaseDiagnostics
import com.openlattice.chronicle.collection.AndroidUploadDiagnosticEvent
import com.openlattice.chronicle.collection.BatterySample
import com.openlattice.chronicle.collection.AndroidCollectionAcknowledgment
import com.openlattice.chronicle.collection.CollectionPlatform
import com.openlattice.chronicle.collection.IosBatteryEvent
import com.openlattice.chronicle.collection.IosCollectionAcknowledgment
import com.openlattice.chronicle.collection.IosMotionActivitySample
import com.openlattice.chronicle.collection.IosNetworkPathEvent
import com.openlattice.chronicle.collection.IosPedometerBin
import com.openlattice.chronicle.collection.IosScreenStateEvent
import com.openlattice.chronicle.collection.IosSoundClassificationWindow
import com.openlattice.chronicle.collection.IosUserIdentificationPrompt
import com.openlattice.chronicle.collection.CollectionUploadEvidence
import com.openlattice.chronicle.configuration.MobileApiRequestFilter.Companion.RANDOM_DEVICE_ID_HEADER
import com.openlattice.chronicle.configuration.MobileApiRequestFilter.Companion.HEADER_ENROLLMENT_CODE
import com.openlattice.chronicle.configuration.MobileApiRequestFilter.Companion.HEADER_MANIFEST_DIGEST
import com.openlattice.chronicle.configuration.MobileApiRequestFilter.Companion.HEADER_ENROLLMENT_ATTEMPT_ID
import com.openlattice.chronicle.configuration.MobileApiRequestFilter.Companion.HEADER_PROPOSED_API_KEY
import com.openlattice.chronicle.configuration.RateLimit
import com.openlattice.chronicle.configuration.RateLimitKeyStrategy
import com.openlattice.chronicle.configuration.RateLimitType
import com.openlattice.chronicle.i18n.Messages
import com.openlattice.chronicle.sources.AndroidDevice
import com.openlattice.chronicle.sources.SourceDevice
import org.springframework.web.server.ResponseStatusException
import com.openlattice.chronicle.study.StudyApi.Companion.AUDIO_ACTIVITY_PATH
import com.openlattice.chronicle.study.StudyApi.Companion.AUDIO_CONTENT_PATH
import com.openlattice.chronicle.study.StudyApi.Companion.NOTIFICATION_ACTIVITY_PATH
import com.openlattice.chronicle.study.StudyApi.Companion.SLEEP_PATH
import com.openlattice.chronicle.study.StudyApi.Companion.ACTIVITY_RECOGNITION_PATH
import com.openlattice.chronicle.study.StudyApi.Companion.HEALTH_CONNECT_PATH
import com.openlattice.chronicle.study.StudyApi.Companion.CONNECTIVITY_STATE_PATH
import com.openlattice.chronicle.study.StudyApi.Companion.APP_NETWORK_USAGE_PATH
import com.openlattice.chronicle.study.StudyApi.Companion.DEVICE_SETTINGS_PATH
import com.openlattice.chronicle.study.StudyApi.Companion.RELEASE_DIAGNOSTICS_PATH
import com.openlattice.chronicle.study.StudyApi.Companion.UPLOAD_DIAGNOSTICS_PATH
import com.openlattice.chronicle.study.StudyApi.Companion.SCREEN_TIME_PATH
import com.openlattice.chronicle.study.StudyApi.Companion.SCREEN_STATE_PATH
import com.openlattice.chronicle.study.StudyApi.Companion.MOTION_ACTIVITY_PATH
import com.openlattice.chronicle.study.StudyApi.Companion.PEDOMETER_PATH
import com.openlattice.chronicle.study.StudyApi.Companion.NETWORK_PATH_PATH
import com.openlattice.chronicle.study.StudyApi.Companion.SOUND_CLASSIFICATION_PATH
import com.openlattice.chronicle.study.StudyApi.Companion.USER_IDENTIFICATION_PATH
import com.openlattice.chronicle.study.StudyApi.Companion.SYSTEM_EVENTS_PATH
import com.openlattice.chronicle.study.StudyApi.Companion.IN_APP_SECTIONS_PATH
import com.openlattice.chronicle.study.StudyApi.Companion.SHARED_DEVICE_USE_PATH
import com.openlattice.chronicle.study.StudyApi.Companion.NOTIFICATIONS_PATH
import com.openlattice.chronicle.study.StudyApi.Companion.DEVICE_SHARING_PATH
import com.openlattice.chronicle.study.StudyApi.Companion.SILENCE_FORM_PATH
import com.openlattice.chronicle.collection.AndroidSystemEvent
import com.openlattice.chronicle.collection.AndroidInAppSection
import com.openlattice.chronicle.collection.AndroidSharedDeviceUseAnswer
import com.openlattice.chronicle.collection.AndroidNotificationEntry
import com.openlattice.chronicle.study.DeviceSharingAnswer
import com.openlattice.chronicle.study.SilenceFormAnswer
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.ResponseStatus
import com.openlattice.chronicle.study.StudyApi.Companion.PLATFORM
import com.openlattice.chronicle.study.StudyApi.Companion.ANDROID_PATH
import com.openlattice.chronicle.study.StudyApi.Companion.ENROLL_PATH
import com.openlattice.chronicle.study.StudyApi.Companion.ENROLLMENT_PREVIEW_PATH
import com.openlattice.chronicle.study.StudyApi.Companion.IOS_PATH
import com.openlattice.chronicle.study.StudyApi.Companion.PARTICIPANT_ID
import com.openlattice.chronicle.study.StudyApi.Companion.PARTICIPANT_ID_PATH
import com.openlattice.chronicle.study.StudyApi.Companion.PARTICIPANT_PATH
import com.openlattice.chronicle.study.StudyApi.Companion.AVAILABILITY_PATH
import com.openlattice.chronicle.study.StudyApi.Companion.BATTERY_PATH
import com.openlattice.chronicle.study.StudyApi.Companion.INTERACTION_PATH
import com.openlattice.chronicle.study.StudyApi.Companion.COLLECTION_ACK_PATH
import com.openlattice.chronicle.study.StudyApi.Companion.SENSORS_PATH
import com.openlattice.chronicle.study.StudyApi.Companion.RECEIPT_PATH
import com.openlattice.chronicle.study.StudyApi.Companion.STUDY_ID
import com.openlattice.chronicle.study.StudyApi.Companion.STUDY_ID_PATH
import com.openlattice.chronicle.study.StudyApi.Companion.V4_CONTROLLER
import com.openlattice.chronicle.util.ValidParticipantId
import com.openlattice.chronicle.services.upload.MAX_UPLOAD_ROWS
import com.openlattice.chronicle.collection.IosUploadDiagnostics
import com.openlattice.chronicle.services.upload.UploadDiagnosticsUploadService
import jakarta.inject.Inject
import jakarta.servlet.http.HttpServletResponse
import jakarta.validation.Valid
import jakarta.validation.constraints.Size
import org.springframework.http.MediaType
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.util.*

private const val MIN_ANDROID_ENROLLMENT_BUILD = 106
private val androidBuildHeader = Regex("android/([1-9][0-9]{0,9})")

private fun requireSupportedAndroidBuild(request: HttpServletRequest) {
    val header = request.getHeaders(ChronicleHeaders.APP_BUILD_HEADER).toList().singleOrNull()
    val build = header?.let { androidBuildHeader.matchEntire(it)?.groupValues?.get(1)?.toIntOrNull() }
    if (build == null || build < MIN_ANDROID_ENROLLMENT_BUILD) {
        throw ResponseStatusException(HttpStatus.BAD_REQUEST, Messages.get("error.enrollment.androidUpdateRequired", request))
    }
}

// This class intentionally maps the complete versioned REST surface one endpoint per function.
@Suppress("DEPRECATION", "TooManyFunctions")
@RestController
@RequestMapping(V4_CONTROLLER)
public open class StudyV4Controller @Inject constructor() {


    @Inject
    private lateinit var studyController: StudyController

    @Timed
    @RateLimit(type = RateLimitType.READ, keyStrategy = RateLimitKeyStrategy.PARTICIPANT_STUDY)
    @GetMapping(
        path = [STUDY_ID_PATH + PARTICIPANT_PATH + PARTICIPANT_ID_PATH + ENROLLMENT_PREVIEW_PATH],
        produces = [MediaType.APPLICATION_JSON_VALUE],
    )
    public fun getEnrollmentPreviewV4(
        @PathVariable(STUDY_ID) studyId: UUID,
        @ValidParticipantId @PathVariable(PARTICIPANT_ID) participantId: String,
        @RequestHeader(HEADER_ENROLLMENT_CODE) enrollmentCode: String,
        @RequestParam(PLATFORM) platform: CollectionPlatform,
    ): EnrollmentPreviewResponse =
        studyController.getEnrollmentPreviewV4(studyId, participantId, enrollmentCode, platform)

    @Timed
    @RateLimit(type = RateLimitType.WRITE, keyStrategy = RateLimitKeyStrategy.PARTICIPANT_STUDY)
    @PostMapping(
        path = [STUDY_ID_PATH + PARTICIPANT_PATH + PARTICIPANT_ID_PATH + ENROLL_PATH],
        consumes = [MediaType.APPLICATION_JSON_VALUE],
        produces = [MediaType.APPLICATION_JSON_VALUE],
    )
    // Parameter shape is fixed by the public StudyApi enrollment wire contract.
    @Suppress("LongParameterList")
    public fun enrollV4(
        @PathVariable(STUDY_ID) studyId: UUID,
        @ValidParticipantId @PathVariable(PARTICIPANT_ID) participantId: String,
        @RequestHeader(RANDOM_DEVICE_ID_HEADER) sourceRandomDeviceId: String,
        @Valid @RequestBody sourceDevice: SourceDevice,
        @RequestHeader(HEADER_ENROLLMENT_CODE, required = false) enrollmentCode: String?,
        @RequestHeader(HEADER_MANIFEST_DIGEST, required = false) manifestDigest: String?,
        @RequestHeader(HEADER_ENROLLMENT_ATTEMPT_ID, required = false) enrollmentAttemptId: String?,
        @RequestHeader(HEADER_PROPOSED_API_KEY, required = false) proposedApiKey: String?,
        request: HttpServletRequest,
    ): EnrollmentResponse {
        // Web invitation previews also ask for Android settings. Only the final device body identifies
        // an Android enrollment. Check it before binding an invitation, including on a direct retry.
        if (sourceDevice is AndroidDevice) requireSupportedAndroidBuild(request)
        return studyController.enrollV4(
            studyId,
            participantId,
            sourceRandomDeviceId,
            sourceDevice,
            enrollmentCode,
            manifestDigest,
            enrollmentAttemptId,
            proposedApiKey,
        )
    }

    @Timed
    @PostMapping(
        path = [STUDY_ID_PATH + PARTICIPANT_PATH + PARTICIPANT_ID_PATH + ANDROID_PATH],
        consumes = [MediaType.APPLICATION_JSON_VALUE],
        produces = [MediaType.APPLICATION_JSON_VALUE],
    )
    public fun uploadAndroidUsageEventDataV4(
        @PathVariable(STUDY_ID) studyId: UUID,
        @ValidParticipantId @PathVariable(PARTICIPANT_ID) participantId: String,
        @RequestHeader(RANDOM_DEVICE_ID_HEADER) sourceRandomDeviceId: String,
        @RequestBody data: ChronicleData,
        @RequestHeader(CollectionUploadEvidence.SETTINGS_VERSION_HEADER, required = false) settingsVersion: Int?,
        @RequestHeader(CollectionUploadEvidence.DECISION_SEQ_HEADER, required = false) decisionSeq: Long?,
    ): UploadReceipt =
        studyController.uploadAndroidUsageEventDataV4(studyId, participantId, sourceRandomDeviceId, data, settingsVersion, decisionSeq)

    @Timed
    @PostMapping(
        path = [STUDY_ID_PATH + PARTICIPANT_PATH + PARTICIPANT_ID_PATH + ANDROID_PATH + SENSORS_PATH + RECEIPT_PATH],
        consumes = [MediaType.APPLICATION_JSON_VALUE],
        produces = [MediaType.APPLICATION_JSON_VALUE],
    )
    public fun uploadAndroidSensorDataReceiptV4(
        @PathVariable(STUDY_ID) studyId: UUID,
        @ValidParticipantId @PathVariable(PARTICIPANT_ID) participantId: String,
        @RequestHeader(RANDOM_DEVICE_ID_HEADER) sourceRandomDeviceId: String,
        @RequestBody @Size(max = MAX_UPLOAD_ROWS) data: List<@Valid AndroidSensorSample>,
        @RequestHeader(CollectionUploadEvidence.SETTINGS_VERSION_HEADER, required = false) settingsVersion: Int?,
        @RequestHeader(CollectionUploadEvidence.DECISION_SEQ_HEADER, required = false) decisionSeq: Long?,
    ): UploadReceipt =
        studyController.uploadAndroidSensorDataReceiptV4(studyId, participantId, sourceRandomDeviceId, data, settingsVersion, decisionSeq)

    @Timed
    @PostMapping(
        path = [STUDY_ID_PATH + PARTICIPANT_PATH + PARTICIPANT_ID_PATH + ANDROID_PATH + SENSORS_PATH + RECEIPT_PATH],
        consumes = ["application/x-protobuf"],
        produces = [MediaType.APPLICATION_JSON_VALUE],
    )
    public fun uploadAndroidSensorBurstsV4(
        @PathVariable(STUDY_ID) studyId: UUID,
        @ValidParticipantId @PathVariable(PARTICIPANT_ID) participantId: String,
        @RequestHeader(RANDOM_DEVICE_ID_HEADER) sourceRandomDeviceId: String,
        @RequestBody body: ByteArray,
        @RequestHeader(CollectionUploadEvidence.SETTINGS_VERSION_HEADER) settingsVersion: Int,
        @RequestHeader(CollectionUploadEvidence.DECISION_SEQ_HEADER) decisionSeq: Long,
        request: HttpServletRequest,
    ): SensorReceipt = studyController.uploadAndroidSensorBurstsV4(
        studyId, participantId, sourceRandomDeviceId, body, settingsVersion, decisionSeq,
        request.getAttribute(WIRE_BYTES) as? Int ?: body.size,
    )

    @Timed
    @PostMapping(
        path = [STUDY_ID_PATH + PARTICIPANT_PATH + PARTICIPANT_ID_PATH + ANDROID_PATH + BATTERY_PATH],
        consumes = [MediaType.APPLICATION_JSON_VALUE],
        produces = [MediaType.APPLICATION_JSON_VALUE],
    )
    public fun uploadBatteryTelemetryV4(
        @PathVariable(STUDY_ID) studyId: UUID,
        @ValidParticipantId @PathVariable(PARTICIPANT_ID) participantId: String,
        @RequestHeader(RANDOM_DEVICE_ID_HEADER) sourceRandomDeviceId: String,
        @RequestBody @Size(max = MAX_UPLOAD_ROWS) data: List<@Valid BatterySample>,
        @RequestHeader(CollectionUploadEvidence.SETTINGS_VERSION_HEADER, required = false) settingsVersion: Int?,
        @RequestHeader(CollectionUploadEvidence.DECISION_SEQ_HEADER, required = false) decisionSeq: Long?,
    ): UploadReceipt =
        studyController.uploadBatteryTelemetryV4(studyId, participantId, sourceRandomDeviceId, data, settingsVersion, decisionSeq)

    @Timed
    @PostMapping(
        path = [STUDY_ID_PATH + PARTICIPANT_PATH + PARTICIPANT_ID_PATH + ANDROID_PATH + INTERACTION_PATH],
        consumes = [MediaType.APPLICATION_JSON_VALUE],
        produces = [MediaType.APPLICATION_JSON_VALUE],
    )
    public fun uploadInteractionEventsV4(
        @PathVariable(STUDY_ID) studyId: UUID,
        @ValidParticipantId @PathVariable(PARTICIPANT_ID) participantId: String,
        @RequestHeader(RANDOM_DEVICE_ID_HEADER) sourceRandomDeviceId: String,
        @RequestBody @Size(max = MAX_UPLOAD_ROWS) data: List<@Valid AndroidInteractionEvent>,
    ): Int {
        return studyController.uploadInteractionEventsV4(studyId, participantId, sourceRandomDeviceId, data)
    }

    @Timed
    @PostMapping(
        path = [STUDY_ID_PATH + PARTICIPANT_PATH + PARTICIPANT_ID_PATH + ANDROID_PATH + AUDIO_ACTIVITY_PATH],
        consumes = [MediaType.APPLICATION_JSON_VALUE],
        produces = [MediaType.APPLICATION_JSON_VALUE],
    )
    public fun uploadAudioActivityV4(
        @PathVariable(STUDY_ID) studyId: UUID,
        @ValidParticipantId @PathVariable(PARTICIPANT_ID) participantId: String,
        @RequestHeader(RANDOM_DEVICE_ID_HEADER) sourceRandomDeviceId: String,
        @RequestBody @Size(max = MAX_UPLOAD_ROWS) data: List<@Valid AndroidAudioActivityEvent>,
    ): Int {
        return studyController.uploadAudioActivity(studyId, participantId, sourceRandomDeviceId, data)
    }

    @Timed
    @PostMapping(
        path = [STUDY_ID_PATH + PARTICIPANT_PATH + PARTICIPANT_ID_PATH + ANDROID_PATH + AUDIO_CONTENT_PATH],
        consumes = [MediaType.APPLICATION_JSON_VALUE],
        produces = [MediaType.APPLICATION_JSON_VALUE],
    )
    public fun uploadAudioContentV4(
        @PathVariable(STUDY_ID) studyId: UUID,
        @ValidParticipantId @PathVariable(PARTICIPANT_ID) participantId: String,
        @RequestHeader(RANDOM_DEVICE_ID_HEADER) sourceRandomDeviceId: String,
        @RequestBody @Size(max = MAX_UPLOAD_ROWS) data: List<@Valid AndroidAudioContentEvent>,
    ): Int {
        return studyController.uploadAudioContent(studyId, participantId, sourceRandomDeviceId, data)
    }

    @Timed
    @PostMapping(
        path = [STUDY_ID_PATH + PARTICIPANT_PATH + PARTICIPANT_ID_PATH + ANDROID_PATH + NOTIFICATION_ACTIVITY_PATH],
        consumes = [MediaType.APPLICATION_JSON_VALUE],
        produces = [MediaType.APPLICATION_JSON_VALUE],
    )
    public fun uploadNotificationActivityV4(
        @PathVariable(STUDY_ID) studyId: UUID,
        @ValidParticipantId @PathVariable(PARTICIPANT_ID) participantId: String,
        @RequestHeader(RANDOM_DEVICE_ID_HEADER) sourceRandomDeviceId: String,
        @RequestBody @Size(max = MAX_UPLOAD_ROWS) data: List<@Valid AndroidNotificationActivityEvent>,
    ): Int {
        return studyController.uploadNotificationActivity(studyId, participantId, sourceRandomDeviceId, data)
    }

    @Timed
    @PostMapping(
        path = [STUDY_ID_PATH + PARTICIPANT_PATH + PARTICIPANT_ID_PATH + ANDROID_PATH + SLEEP_PATH],
        consumes = [MediaType.APPLICATION_JSON_VALUE],
        produces = [MediaType.APPLICATION_JSON_VALUE],
    )
    public fun uploadSleepEventsV4(
        @PathVariable(STUDY_ID) studyId: UUID,
        @ValidParticipantId @PathVariable(PARTICIPANT_ID) participantId: String,
        @RequestHeader(RANDOM_DEVICE_ID_HEADER) sourceRandomDeviceId: String,
        @RequestBody @Size(max = MAX_UPLOAD_ROWS) data: List<@Valid AndroidSleepEvent>,
    ): Int {
        return studyController.uploadSleepEvents(studyId, participantId, sourceRandomDeviceId, data)
    }

    @Timed
    @PostMapping(
        path = [STUDY_ID_PATH + PARTICIPANT_PATH + PARTICIPANT_ID_PATH + ANDROID_PATH + ACTIVITY_RECOGNITION_PATH],
        consumes = [MediaType.APPLICATION_JSON_VALUE],
        produces = [MediaType.APPLICATION_JSON_VALUE],
    )
    public fun uploadActivityRecognitionEventsV4(
        @PathVariable(STUDY_ID) studyId: UUID,
        @ValidParticipantId @PathVariable(PARTICIPANT_ID) participantId: String,
        @RequestHeader(RANDOM_DEVICE_ID_HEADER) sourceRandomDeviceId: String,
        @RequestBody @Size(max = MAX_UPLOAD_ROWS) data: List<@Valid AndroidActivityRecognitionEvent>,
    ): Int {
        return studyController.uploadActivityRecognitionEvents(studyId, participantId, sourceRandomDeviceId, data)
    }

    @Timed
    @PostMapping(
        path = [STUDY_ID_PATH + PARTICIPANT_PATH + PARTICIPANT_ID_PATH + ANDROID_PATH + HEALTH_CONNECT_PATH],
        consumes = [MediaType.APPLICATION_JSON_VALUE],
        produces = [MediaType.APPLICATION_JSON_VALUE],
    )
    public fun uploadHealthMetricsV4(
        @PathVariable(STUDY_ID) studyId: UUID,
        @ValidParticipantId @PathVariable(PARTICIPANT_ID) participantId: String,
        @RequestHeader(RANDOM_DEVICE_ID_HEADER) sourceRandomDeviceId: String,
        @RequestBody @Size(max = MAX_UPLOAD_ROWS) data: List<@Valid AndroidHealthMetricEvent>,
    ): Int {
        return studyController.uploadHealthMetrics(studyId, participantId, sourceRandomDeviceId, data)
    }

    @Timed
    @PostMapping(
        path = [STUDY_ID_PATH + PARTICIPANT_PATH + PARTICIPANT_ID_PATH + ANDROID_PATH + CONNECTIVITY_STATE_PATH],
        consumes = [MediaType.APPLICATION_JSON_VALUE],
        produces = [MediaType.APPLICATION_JSON_VALUE],
    )
    public fun uploadConnectivityStateEventsV4(
        @PathVariable(STUDY_ID) studyId: UUID,
        @ValidParticipantId @PathVariable(PARTICIPANT_ID) participantId: String,
        @RequestHeader(RANDOM_DEVICE_ID_HEADER) sourceRandomDeviceId: String,
        @RequestBody @Size(max = MAX_UPLOAD_ROWS) data: List<@Valid AndroidConnectivityStateEvent>,
    ): Int {
        return studyController.uploadConnectivityStateEvents(studyId, participantId, sourceRandomDeviceId, data)
    }

    @Timed
    @PostMapping(
        path = [STUDY_ID_PATH + PARTICIPANT_PATH + PARTICIPANT_ID_PATH + ANDROID_PATH + APP_NETWORK_USAGE_PATH],
        consumes = [MediaType.APPLICATION_JSON_VALUE],
        produces = [MediaType.APPLICATION_JSON_VALUE],
    )
    public fun uploadAppNetworkUsageV4(
        @PathVariable(STUDY_ID) studyId: UUID,
        @ValidParticipantId @PathVariable(PARTICIPANT_ID) participantId: String,
        @RequestHeader(RANDOM_DEVICE_ID_HEADER) sourceRandomDeviceId: String,
        @RequestBody @Size(max = MAX_UPLOAD_ROWS) data: List<@Valid AndroidAppNetworkUsageEvent>,
    ): Int {
        return studyController.uploadAppNetworkUsage(studyId, participantId, sourceRandomDeviceId, data)
    }

    @Timed
    @PostMapping(
        path = [STUDY_ID_PATH + PARTICIPANT_PATH + PARTICIPANT_ID_PATH + ANDROID_PATH + DEVICE_SETTINGS_PATH],
        consumes = [MediaType.APPLICATION_JSON_VALUE],
        produces = [MediaType.APPLICATION_JSON_VALUE],
    )
    public fun uploadDeviceSettingsV4(
        @PathVariable(STUDY_ID) studyId: UUID,
        @ValidParticipantId @PathVariable(PARTICIPANT_ID) participantId: String,
        @RequestHeader(RANDOM_DEVICE_ID_HEADER) sourceRandomDeviceId: String,
        @RequestBody @Size(max = MAX_UPLOAD_ROWS) data: List<@Valid AndroidDeviceSettingsEvent>,
    ): Int {
        return studyController.uploadDeviceSettings(studyId, participantId, sourceRandomDeviceId, data)
    }

    @Timed
    @PostMapping(
        path = [STUDY_ID_PATH + PARTICIPANT_PATH + PARTICIPANT_ID_PATH + ANDROID_PATH + SYSTEM_EVENTS_PATH],
        consumes = [MediaType.APPLICATION_JSON_VALUE],
        produces = [MediaType.APPLICATION_JSON_VALUE],
    )
    public fun uploadAndroidSystemEvents(
        @PathVariable(STUDY_ID) studyId: UUID,
        @ValidParticipantId @PathVariable(PARTICIPANT_ID) participantId: String,
        @RequestHeader(RANDOM_DEVICE_ID_HEADER) sourceRandomDeviceId: String,
        @RequestBody @Size(max = MAX_UPLOAD_ROWS) data: List<@Valid AndroidSystemEvent>,
    ): Int = studyController.uploadSystemEvents(studyId, participantId, sourceRandomDeviceId, data)

    @Timed
    @PostMapping(
        path = [STUDY_ID_PATH + PARTICIPANT_PATH + PARTICIPANT_ID_PATH + ANDROID_PATH + IN_APP_SECTIONS_PATH],
        consumes = [MediaType.APPLICATION_JSON_VALUE],
        produces = [MediaType.APPLICATION_JSON_VALUE],
    )
    public fun uploadAndroidInAppSections(
        @PathVariable(STUDY_ID) studyId: UUID,
        @ValidParticipantId @PathVariable(PARTICIPANT_ID) participantId: String,
        @RequestHeader(RANDOM_DEVICE_ID_HEADER) sourceRandomDeviceId: String,
        @RequestBody @Size(max = MAX_UPLOAD_ROWS) data: List<@Valid AndroidInAppSection>,
    ): Int = studyController.uploadInAppSections(studyId, participantId, sourceRandomDeviceId, data)

    @Timed
    @PostMapping(
        path = [STUDY_ID_PATH + PARTICIPANT_PATH + PARTICIPANT_ID_PATH + ANDROID_PATH + SHARED_DEVICE_USE_PATH],
        consumes = [MediaType.APPLICATION_JSON_VALUE],
        produces = [MediaType.APPLICATION_JSON_VALUE],
    )
    public fun uploadAndroidSharedDeviceUse(
        @PathVariable(STUDY_ID) studyId: UUID,
        @ValidParticipantId @PathVariable(PARTICIPANT_ID) participantId: String,
        @RequestHeader(RANDOM_DEVICE_ID_HEADER) sourceRandomDeviceId: String,
        @RequestBody @Size(max = MAX_UPLOAD_ROWS) data: List<@Valid AndroidSharedDeviceUseAnswer>,
    ): Int = studyController.uploadSharedDeviceUse(studyId, participantId, sourceRandomDeviceId, data)

    @Timed
    @PostMapping(
        path = [STUDY_ID_PATH + PARTICIPANT_PATH + PARTICIPANT_ID_PATH + ANDROID_PATH + NOTIFICATIONS_PATH],
        consumes = [MediaType.APPLICATION_JSON_VALUE],
        produces = [MediaType.APPLICATION_JSON_VALUE],
    )
    public fun uploadAndroidNotifications(
        @PathVariable(STUDY_ID) studyId: UUID,
        @ValidParticipantId @PathVariable(PARTICIPANT_ID) participantId: String,
        @RequestHeader(RANDOM_DEVICE_ID_HEADER) sourceRandomDeviceId: String,
        @RequestBody @Size(max = MAX_UPLOAD_ROWS) data: List<@Valid AndroidNotificationEntry>,
    ): Int = studyController.uploadNotifications(studyId, participantId, sourceRandomDeviceId, data)

    /** The participant changed their answer to whether anyone else uses the phone. */
    @Timed
    @PostMapping(
        path = [STUDY_ID_PATH + PARTICIPANT_PATH + PARTICIPANT_ID_PATH + DEVICE_SHARING_PATH],
        consumes = [MediaType.APPLICATION_JSON_VALUE],
    )
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public fun recordDeviceSharingV4(
        @PathVariable(STUDY_ID) studyId: UUID,
        @ValidParticipantId @PathVariable(PARTICIPANT_ID) participantId: String,
        @RequestHeader(RANDOM_DEVICE_ID_HEADER) sourceRandomDeviceId: String,
        @RequestBody answer: DeviceSharingAnswer,
    ) {
        studyController.recordDeviceSharing(studyId, participantId, sourceRandomDeviceId, answer)
    }

    /** The participant answered the optional silence form. */
    @Timed
    @PostMapping(
        path = [STUDY_ID_PATH + PARTICIPANT_PATH + PARTICIPANT_ID_PATH + SILENCE_FORM_PATH],
        consumes = [MediaType.APPLICATION_JSON_VALUE],
    )
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public fun recordSilenceFormV4(
        @PathVariable(STUDY_ID) studyId: UUID,
        @ValidParticipantId @PathVariable(PARTICIPANT_ID) participantId: String,
        @RequestHeader(RANDOM_DEVICE_ID_HEADER) sourceRandomDeviceId: String,
        @RequestBody answer: SilenceFormAnswer,
    ) {
        studyController.recordSilenceForm(studyId, participantId, sourceRandomDeviceId, answer)
    }

    @Timed
    @PostMapping(
        path = [STUDY_ID_PATH + PARTICIPANT_PATH + PARTICIPANT_ID_PATH + ANDROID_PATH + UPLOAD_DIAGNOSTICS_PATH],
        consumes = [MediaType.APPLICATION_JSON_VALUE],
        produces = [MediaType.APPLICATION_JSON_VALUE],
    )
    public fun uploadDiagnosticsV4(
        @PathVariable(STUDY_ID) studyId: UUID,
        @ValidParticipantId @PathVariable(PARTICIPANT_ID) participantId: String,
        @RequestHeader(RANDOM_DEVICE_ID_HEADER) sourceRandomDeviceId: String,
        @RequestBody @Size(max = UploadDiagnosticsUploadService.MAX_EVENTS) data: List<@Valid AndroidUploadDiagnosticEvent>,
    ): UploadReceipt = studyController.uploadDiagnostics(studyId, participantId, sourceRandomDeviceId, data)

    @Timed
    @PostMapping(
        path = [STUDY_ID_PATH + PARTICIPANT_PATH + PARTICIPANT_ID_PATH + ANDROID_PATH + RELEASE_DIAGNOSTICS_PATH],
        consumes = [MediaType.APPLICATION_JSON_VALUE],
        produces = [MediaType.APPLICATION_JSON_VALUE],
    )
    public fun uploadAndroidReleaseDiagnosticsV4(
        @PathVariable(STUDY_ID) studyId: UUID,
        @ValidParticipantId @PathVariable(PARTICIPANT_ID) participantId: String,
        @RequestHeader(RANDOM_DEVICE_ID_HEADER) sourceRandomDeviceId: String,
        @RequestBody data: AndroidReleaseDiagnostics,
    ): UploadReceipt = studyController.uploadAndroidReleaseDiagnostics(studyId, participantId, sourceRandomDeviceId, data)

    @Timed
    @PostMapping(
        path = [STUDY_ID_PATH + PARTICIPANT_PATH + PARTICIPANT_ID_PATH + IOS_PATH + UPLOAD_DIAGNOSTICS_PATH],
        consumes = [MediaType.APPLICATION_JSON_VALUE],
        produces = [MediaType.APPLICATION_JSON_VALUE],
    )
    public fun uploadIosDiagnosticsV4(
        @PathVariable(STUDY_ID) studyId: UUID,
        @ValidParticipantId @PathVariable(PARTICIPANT_ID) participantId: String,
        @RequestHeader(RANDOM_DEVICE_ID_HEADER) sourceRandomDeviceId: String,
        @RequestBody data: IosUploadDiagnostics,
    ): UploadReceipt = studyController.uploadIosDiagnostics(studyId, participantId, sourceRandomDeviceId, data)

    @Timed
    @PostMapping(
        path = [STUDY_ID_PATH + PARTICIPANT_PATH + PARTICIPANT_ID_PATH + ANDROID_PATH + SENSORS_PATH + AVAILABILITY_PATH],
        consumes = [MediaType.APPLICATION_JSON_VALUE],
        produces = [MediaType.APPLICATION_JSON_VALUE],
    )
    public fun reportAndroidSensorAvailabilityV4(
        @PathVariable(STUDY_ID) studyId: UUID,
        @ValidParticipantId @PathVariable(PARTICIPANT_ID) participantId: String,
        @RequestHeader(RANDOM_DEVICE_ID_HEADER) sourceRandomDeviceId: String,
        @Valid @RequestBody availability: AndroidDeviceSensorAvailability,
    ): Int {
        return studyController.reportAndroidSensorAvailability(studyId, participantId, sourceRandomDeviceId, availability)
    }

    @Timed
    @PostMapping(
        path = [STUDY_ID_PATH + PARTICIPANT_PATH + PARTICIPANT_ID_PATH + IOS_PATH + SCREEN_TIME_PATH],
        consumes = [MediaType.APPLICATION_JSON_VALUE],
        produces = [MediaType.APPLICATION_JSON_VALUE],
    )
    public fun uploadScreenTimeDataV4(
        @PathVariable(STUDY_ID) studyId: UUID,
        @ValidParticipantId @PathVariable(PARTICIPANT_ID) participantId: String,
        @RequestHeader(RANDOM_DEVICE_ID_HEADER) sourceRandomDeviceId: String,
        @Valid @RequestBody envelope: ScreenTimeUsageEnvelope,
        response: HttpServletResponse,
    ): Int {
        val admitted = studyController.uploadScreenTimeData(studyId, participantId, sourceRandomDeviceId, envelope)
        response.setHeader("X-Chronicle-Screen-Time-Receipt", "atomic-count-v1")
        // The body stays the bare count every app version reads; the schema rides a header an older app ignores.
        response.setHeader(ScreenTimeUsageEnvelope.SCHEMA_HEADER, ScreenTimeUsageEnvelope.MAX_SCHEMA_VERSION.toString())
        return admitted
    }

    @Timed
    @PostMapping(
        path = [STUDY_ID_PATH + PARTICIPANT_PATH + PARTICIPANT_ID_PATH + ANDROID_PATH + COLLECTION_ACK_PATH],
        consumes = [MediaType.APPLICATION_JSON_VALUE],
        produces = [MediaType.APPLICATION_JSON_VALUE],
    )
    public fun reportCollectionAcknowledgmentV4(
        @PathVariable(STUDY_ID) studyId: UUID,
        @ValidParticipantId @PathVariable(PARTICIPANT_ID) participantId: String,
        @RequestHeader(RANDOM_DEVICE_ID_HEADER) sourceRandomDeviceId: String,
        @Valid @RequestBody acknowledgment: AndroidCollectionAcknowledgment,
        @RequestHeader(ChronicleHeaders.DECISION_RECEIPT_HEADER, required = false) receipt: String? = null,
    ): DecisionReply = studyController.recordCollectionAcknowledgment(
        studyId, participantId, sourceRandomDeviceId, acknowledgment, receipt == "v1",
    )

    @Timed
    @PostMapping(
        path = [STUDY_ID_PATH + PARTICIPANT_PATH + PARTICIPANT_ID_PATH + IOS_PATH + COLLECTION_ACK_PATH],
        consumes = [MediaType.APPLICATION_JSON_VALUE],
        produces = [MediaType.APPLICATION_JSON_VALUE],
    )
    public fun reportCollectionAcknowledgmentIosV4(
        @PathVariable(STUDY_ID) studyId: UUID,
        @ValidParticipantId @PathVariable(PARTICIPANT_ID) participantId: String,
        @RequestHeader(RANDOM_DEVICE_ID_HEADER) sourceRandomDeviceId: String,
        @Valid @RequestBody acknowledgment: IosCollectionAcknowledgment,
        @RequestHeader(ChronicleHeaders.DECISION_RECEIPT_HEADER, required = false) receipt: String? = null,
    ): DecisionReply = studyController.recordCollectionAcknowledgment(
        studyId, participantId, sourceRandomDeviceId, acknowledgment, receipt == "v1",
    )

    @Timed
    @PostMapping(
        path = [STUDY_ID_PATH + PARTICIPANT_PATH + PARTICIPANT_ID_PATH + ANDROID_PATH + COLLECTION_ACK_PATH],
        headers = [ChronicleHeaders.DECISION_RECEIPT_HEADER + "=restore-v1"],
        consumes = [MediaType.APPLICATION_JSON_VALUE],
        produces = [MediaType.APPLICATION_JSON_VALUE],
    )
    public fun restoreAndroidDecisionV4(
        @PathVariable(STUDY_ID) studyId: UUID,
        @ValidParticipantId @PathVariable(PARTICIPANT_ID) participantId: String,
        @RequestHeader(RANDOM_DEVICE_ID_HEADER) sourceRandomDeviceId: String,
        @RequestBody proof: DecisionRestore,
    ): DecisionReply = studyController.restoreCollectionDecision(
        studyId, participantId, sourceRandomDeviceId, CollectionPlatform.android, proof,
    )

    @Timed
    @PostMapping(
        path = [STUDY_ID_PATH + PARTICIPANT_PATH + PARTICIPANT_ID_PATH + IOS_PATH + COLLECTION_ACK_PATH],
        headers = [ChronicleHeaders.DECISION_RECEIPT_HEADER + "=restore-v1"],
        consumes = [MediaType.APPLICATION_JSON_VALUE],
        produces = [MediaType.APPLICATION_JSON_VALUE],
    )
    public fun restoreIosDecisionV4(
        @PathVariable(STUDY_ID) studyId: UUID,
        @ValidParticipantId @PathVariable(PARTICIPANT_ID) participantId: String,
        @RequestHeader(RANDOM_DEVICE_ID_HEADER) sourceRandomDeviceId: String,
        @RequestBody proof: DecisionRestore,
    ): DecisionReply = studyController.restoreCollectionDecision(
        studyId, participantId, sourceRandomDeviceId, CollectionPlatform.ios, proof,
    )

    // One route per iOS source; each accepts only its source's record and checks consent for that source alone.

    @Timed
    @PostMapping(
        path = [STUDY_ID_PATH + PARTICIPANT_PATH + PARTICIPANT_ID_PATH + IOS_PATH + SCREEN_STATE_PATH],
        consumes = [MediaType.APPLICATION_JSON_VALUE],
        produces = [MediaType.APPLICATION_JSON_VALUE],
    )
    public fun uploadIosScreenStateV4(
        @PathVariable(STUDY_ID) studyId: UUID,
        @ValidParticipantId @PathVariable(PARTICIPANT_ID) participantId: String,
        @RequestHeader(RANDOM_DEVICE_ID_HEADER) sourceRandomDeviceId: String,
        @RequestBody @Size(max = MAX_UPLOAD_ROWS) data: List<@Valid IosScreenStateEvent>,
        @RequestHeader(CollectionUploadEvidence.SETTINGS_VERSION_HEADER, required = false) settingsVersion: Int?,
        @RequestHeader(CollectionUploadEvidence.DECISION_SEQ_HEADER, required = false) decisionSeq: Long?,
    ): UploadReceipt =
        studyController.uploadIosScreenStateV4(studyId, participantId, sourceRandomDeviceId, data, settingsVersion, decisionSeq)

    @Timed
    @PostMapping(
        path = [STUDY_ID_PATH + PARTICIPANT_PATH + PARTICIPANT_ID_PATH + IOS_PATH + MOTION_ACTIVITY_PATH],
        consumes = [MediaType.APPLICATION_JSON_VALUE],
        produces = [MediaType.APPLICATION_JSON_VALUE],
    )
    public fun uploadIosMotionActivityV4(
        @PathVariable(STUDY_ID) studyId: UUID,
        @ValidParticipantId @PathVariable(PARTICIPANT_ID) participantId: String,
        @RequestHeader(RANDOM_DEVICE_ID_HEADER) sourceRandomDeviceId: String,
        @RequestBody @Size(max = MAX_UPLOAD_ROWS) data: List<@Valid IosMotionActivitySample>,
        @RequestHeader(CollectionUploadEvidence.SETTINGS_VERSION_HEADER, required = false) settingsVersion: Int?,
        @RequestHeader(CollectionUploadEvidence.DECISION_SEQ_HEADER, required = false) decisionSeq: Long?,
    ): UploadReceipt =
        studyController.uploadIosMotionActivityV4(studyId, participantId, sourceRandomDeviceId, data, settingsVersion, decisionSeq)

    @Timed
    @PostMapping(
        path = [STUDY_ID_PATH + PARTICIPANT_PATH + PARTICIPANT_ID_PATH + IOS_PATH + PEDOMETER_PATH],
        consumes = [MediaType.APPLICATION_JSON_VALUE],
        produces = [MediaType.APPLICATION_JSON_VALUE],
    )
    public fun uploadIosPedometerV4(
        @PathVariable(STUDY_ID) studyId: UUID,
        @ValidParticipantId @PathVariable(PARTICIPANT_ID) participantId: String,
        @RequestHeader(RANDOM_DEVICE_ID_HEADER) sourceRandomDeviceId: String,
        @RequestBody @Size(max = MAX_UPLOAD_ROWS) data: List<@Valid IosPedometerBin>,
        @RequestHeader(CollectionUploadEvidence.SETTINGS_VERSION_HEADER, required = false) settingsVersion: Int?,
        @RequestHeader(CollectionUploadEvidence.DECISION_SEQ_HEADER, required = false) decisionSeq: Long?,
    ): UploadReceipt =
        studyController.uploadIosPedometerV4(studyId, participantId, sourceRandomDeviceId, data, settingsVersion, decisionSeq)

    @Timed
    @PostMapping(
        path = [STUDY_ID_PATH + PARTICIPANT_PATH + PARTICIPANT_ID_PATH + IOS_PATH + BATTERY_PATH],
        consumes = [MediaType.APPLICATION_JSON_VALUE],
        produces = [MediaType.APPLICATION_JSON_VALUE],
    )
    public fun uploadIosBatteryV4(
        @PathVariable(STUDY_ID) studyId: UUID,
        @ValidParticipantId @PathVariable(PARTICIPANT_ID) participantId: String,
        @RequestHeader(RANDOM_DEVICE_ID_HEADER) sourceRandomDeviceId: String,
        @RequestBody @Size(max = MAX_UPLOAD_ROWS) data: List<@Valid IosBatteryEvent>,
        @RequestHeader(CollectionUploadEvidence.SETTINGS_VERSION_HEADER, required = false) settingsVersion: Int?,
        @RequestHeader(CollectionUploadEvidence.DECISION_SEQ_HEADER, required = false) decisionSeq: Long?,
    ): UploadReceipt =
        studyController.uploadIosBatteryV4(studyId, participantId, sourceRandomDeviceId, data, settingsVersion, decisionSeq)

    @Timed
    @PostMapping(
        path = [STUDY_ID_PATH + PARTICIPANT_PATH + PARTICIPANT_ID_PATH + IOS_PATH + BATTERY_PATH],
        consumes = ["application/x-protobuf"],
        produces = [MediaType.APPLICATION_JSON_VALUE],
    )
    public fun uploadIosBatteryProtobufV4(
        @PathVariable(STUDY_ID) studyId: UUID,
        @ValidParticipantId @PathVariable(PARTICIPANT_ID) participantId: String,
        @RequestHeader(RANDOM_DEVICE_ID_HEADER) sourceRandomDeviceId: String,
        @RequestBody(required = false) body: ByteArray?,
        @RequestHeader(CollectionUploadEvidence.SETTINGS_VERSION_HEADER, required = false) settingsVersion: Int?,
        @RequestHeader(CollectionUploadEvidence.DECISION_SEQ_HEADER, required = false) decisionSeq: Long?,
    ): UploadReceipt = studyController.uploadIosBatteryProtobufV4(
        studyId, participantId, sourceRandomDeviceId, body, settingsVersion, decisionSeq,
    )

    @Timed
    @PostMapping(
        path = [STUDY_ID_PATH + PARTICIPANT_PATH + PARTICIPANT_ID_PATH + IOS_PATH + NETWORK_PATH_PATH],
        consumes = [MediaType.APPLICATION_JSON_VALUE],
        produces = [MediaType.APPLICATION_JSON_VALUE],
    )
    public fun uploadIosNetworkPathV4(
        @PathVariable(STUDY_ID) studyId: UUID,
        @ValidParticipantId @PathVariable(PARTICIPANT_ID) participantId: String,
        @RequestHeader(RANDOM_DEVICE_ID_HEADER) sourceRandomDeviceId: String,
        @RequestBody @Size(max = MAX_UPLOAD_ROWS) data: List<@Valid IosNetworkPathEvent>,
        @RequestHeader(CollectionUploadEvidence.SETTINGS_VERSION_HEADER, required = false) settingsVersion: Int?,
        @RequestHeader(CollectionUploadEvidence.DECISION_SEQ_HEADER, required = false) decisionSeq: Long?,
    ): UploadReceipt =
        studyController.uploadIosNetworkPathV4(studyId, participantId, sourceRandomDeviceId, data, settingsVersion, decisionSeq)

    @Timed
    @PostMapping(
        path = [STUDY_ID_PATH + PARTICIPANT_PATH + PARTICIPANT_ID_PATH + IOS_PATH + SOUND_CLASSIFICATION_PATH],
        consumes = [MediaType.APPLICATION_JSON_VALUE],
        produces = [MediaType.APPLICATION_JSON_VALUE],
    )
    public fun uploadIosSoundClassificationV4(
        @PathVariable(STUDY_ID) studyId: UUID,
        @ValidParticipantId @PathVariable(PARTICIPANT_ID) participantId: String,
        @RequestHeader(RANDOM_DEVICE_ID_HEADER) sourceRandomDeviceId: String,
        @RequestBody @Size(max = MAX_UPLOAD_ROWS) data: List<@Valid IosSoundClassificationWindow>,
        @RequestHeader(CollectionUploadEvidence.SETTINGS_VERSION_HEADER, required = false) settingsVersion: Int?,
        @RequestHeader(CollectionUploadEvidence.DECISION_SEQ_HEADER, required = false) decisionSeq: Long?,
    ): UploadReceipt =
        studyController.uploadIosSoundClassificationV4(studyId, participantId, sourceRandomDeviceId, data, settingsVersion, decisionSeq)

    @Timed
    @PostMapping(
        path = [STUDY_ID_PATH + PARTICIPANT_PATH + PARTICIPANT_ID_PATH + IOS_PATH + USER_IDENTIFICATION_PATH],
        consumes = [MediaType.APPLICATION_JSON_VALUE],
        produces = [MediaType.APPLICATION_JSON_VALUE],
    )
    public fun uploadIosUserIdentificationV4(
        @PathVariable(STUDY_ID) studyId: UUID,
        @ValidParticipantId @PathVariable(PARTICIPANT_ID) participantId: String,
        @RequestHeader(RANDOM_DEVICE_ID_HEADER) sourceRandomDeviceId: String,
        @RequestBody @Size(max = MAX_UPLOAD_ROWS) data: List<@Valid IosUserIdentificationPrompt>,
        @RequestHeader(CollectionUploadEvidence.SETTINGS_VERSION_HEADER, required = false) settingsVersion: Int?,
        @RequestHeader(CollectionUploadEvidence.DECISION_SEQ_HEADER, required = false) decisionSeq: Long?,
    ): UploadReceipt =
        studyController.uploadIosUserIdentificationV4(studyId, participantId, sourceRandomDeviceId, data, settingsVersion, decisionSeq)

}

@JsonInclude(JsonInclude.Include.NON_NULL)
public class DecisionReply(
    public val msg: String,
    public val settingsVersion: Int? = null,
    public val decisionSeq: Long? = null,
    public val receipt: String? = null,
    /** Retry the matching held sequence through normal upload authorization. Never an upload or backup receipt. */
    public val retryReceiptSha256: String? = null,
)

// Deliberately omit a generated toString containing the participant's proof.
public class DecisionRestore(
    public val settingsVersion: Int,
    public val decisionSeq: Long,
    public val receipt: String,
) {
    public companion object {
        // Jackson's ordinary integer binding can truncate a fractional citation.
        @JvmStatic
        @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
        public fun fromJson(body: JsonNode): DecisionRestore {
            require(body.isObject && body.size() == 3)
            val version = body.path("settingsVersion")
            val sequence = body.path("decisionSeq")
            val token = body.path("receipt")
            require(version.isIntegralNumber && version.canConvertToInt() && version.intValue() > 0)
            require(sequence.isIntegralNumber && sequence.canConvertToLong() && sequence.longValue() > 0)
            require(token.isTextual)
            return DecisionRestore(version.intValue(), sequence.longValue(), token.textValue())
        }
    }
}
