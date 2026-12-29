package com.openlattice.chronicle.controllers


import com.openlattice.chronicle.services.upload.AndroidSystemEventsUploadService
import com.openlattice.chronicle.services.upload.AndroidInAppSectionsUploadService
import com.openlattice.chronicle.services.upload.AndroidSharedDeviceUseUploadService
import com.openlattice.chronicle.services.upload.AndroidNotificationsUploadService
import com.openlattice.chronicle.collection.AndroidSystemEvent
import com.openlattice.chronicle.collection.AndroidInAppSection
import com.openlattice.chronicle.collection.AndroidSharedDeviceUseAnswer
import com.openlattice.chronicle.collection.AndroidNotificationEntry
import com.openlattice.chronicle.study.DeviceSharingAnswer
import com.openlattice.chronicle.study.SilenceFormAnswer
import com.openlattice.chronicle.study.SilenceFormSetting
import com.openlattice.chronicle.storage.ParticipantHistoryRepository
import com.openlattice.chronicle.services.download.ServerMadeExports
import com.openlattice.chronicle.generated.ChronicleHeaders.DEVICE_MODEL_HEADER
import com.codahale.metrics.annotation.Timed
import com.geekbeast.mappers.mappers.ObjectMappers
import com.hazelcast.core.HazelcastInstance
import com.openlattice.chronicle.EditRevisionApi
import com.openlattice.chronicle.android.AndroidDeviceSensorAvailability
import com.openlattice.chronicle.android.AndroidSensorSample
import com.openlattice.chronicle.android.ChronicleData
import com.openlattice.chronicle.android.ChronicleUsageEvent
import com.openlattice.chronicle.android.DiscardedRow
import com.openlattice.chronicle.android.StudySensorAvailability
import com.openlattice.chronicle.android.UploadReceipt
import com.openlattice.chronicle.auditing.AuditEventType
import com.openlattice.chronicle.audit.AuditService
import com.openlattice.chronicle.audit.auditDownload
import com.openlattice.chronicle.audit.logWithContext
import com.openlattice.chronicle.auditing.AuditableEvent
import com.openlattice.chronicle.auditing.AuditedTransactionBuilder
import com.openlattice.chronicle.auditing.AuditingManager
import com.openlattice.chronicle.authorization.AclKey
import com.openlattice.chronicle.authorization.AuthorizationManager
import com.openlattice.chronicle.authorization.AuthorizingComponent
import com.openlattice.chronicle.authorization.Permission
import com.openlattice.chronicle.authorization.SecurableObjectType
import com.openlattice.chronicle.authorization.SecurablePrincipal
import com.openlattice.chronicle.authorization.StudyPermission
import com.openlattice.chronicle.authorization.annotations.RequiresStudyAccess
import com.openlattice.chronicle.authorization.principals.Principals
import com.openlattice.chronicle.base.OK
import com.openlattice.chronicle.base.OK.Companion.ok
import com.openlattice.chronicle.collection.AndroidActivityRecognitionEvent
import com.openlattice.chronicle.collection.AndroidAppNetworkUsageEvent
import com.openlattice.chronicle.collection.AndroidAudioActivityEvent
import com.openlattice.chronicle.collection.AndroidAudioContentEvent
import com.openlattice.chronicle.collection.AndroidConnectivityStateEvent
import com.openlattice.chronicle.collection.AndroidDeviceSettingsEvent
import com.openlattice.chronicle.collection.AndroidHealthMetricEvent
import com.openlattice.chronicle.collection.AndroidInteractionEvent
import com.openlattice.chronicle.collection.AndroidNotificationActivityEvent
import com.openlattice.chronicle.collection.AndroidSleepEvent
import com.openlattice.chronicle.collection.AndroidReleaseDiagnostics
import com.openlattice.chronicle.collection.AndroidUploadDiagnosticEvent
import com.openlattice.chronicle.collection.BatterySample
import com.openlattice.chronicle.collection.AndroidCollectionAcknowledgment
import com.openlattice.chronicle.collection.AndroidCollectionSettings
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.collection.CollectionAcknowledgmentEntry
import com.openlattice.chronicle.collection.CollectionPlatform
import com.openlattice.chronicle.collection.CollectionSource
import com.openlattice.chronicle.collection.IosBatteryEvent
import com.openlattice.chronicle.collection.IosCollectionAcknowledgment
import com.openlattice.chronicle.collection.IosCollectionSettings
import com.openlattice.chronicle.collection.IosCollectionSource
import com.openlattice.chronicle.collection.IosMotionActivitySample
import com.openlattice.chronicle.collection.IosNetworkPathEvent
import com.openlattice.chronicle.collection.IosPedometerBin
import com.openlattice.chronicle.collection.IosScreenStateEvent
import com.openlattice.chronicle.collection.IosSoundClassificationWindow
import com.openlattice.chronicle.collection.IosSourceRecord
import com.openlattice.chronicle.collection.IosUserIdentificationPrompt
import com.openlattice.chronicle.collection.PlatformCollectionAcknowledgment
import com.openlattice.chronicle.collection.CollectionUploadEvidence
import com.openlattice.chronicle.constants.CustomMediaType
import com.openlattice.chronicle.data.FileType
import com.openlattice.chronicle.data.ParticipationStatus
import com.openlattice.chronicle.exceptions.OrganizationNotFoundException
import com.openlattice.chronicle.exceptions.StudyNotFoundException
import com.openlattice.chronicle.filters.ApiKeyAuthenticationToken
import com.openlattice.chronicle.filters.MobileEnrollmentAuthenticationToken
import com.openlattice.chronicle.hazelcast.HazelcastMap
import com.openlattice.chronicle.generated.EnrollmentAttemptContracts
import com.openlattice.chronicle.i18n.Messages
import com.openlattice.chronicle.ids.IdConstants
import com.openlattice.chronicle.participants.Participant
import com.openlattice.chronicle.participants.ParticipantStats
import com.openlattice.chronicle.services.apikeys.ApiKeyService
import com.openlattice.chronicle.services.apikeys.InvalidEnrollmentAttemptException
import com.openlattice.chronicle.services.delete.DataDeletionMode
import com.openlattice.chronicle.services.delete.DataDeletionOrchestrator
import com.openlattice.chronicle.services.delete.ParticipantQuarantineDecision
import com.openlattice.chronicle.services.download.DataDownloadService
import com.openlattice.chronicle.services.download.SensorParquetUnavailable
import com.openlattice.chronicle.services.enrollment.EnrollmentAttemptDigest
import com.openlattice.chronicle.services.enrollment.EnrollmentAttemptEndedException
import com.openlattice.chronicle.services.enrollment.EnrollmentAuthorization
import com.openlattice.chronicle.services.enrollment.EnrollmentManager
import com.openlattice.chronicle.services.enrollment.EnrollmentManifestService
import com.openlattice.chronicle.services.enrollment.EnrollmentService
import com.openlattice.chronicle.services.studies.CollectionHaltedException
import com.openlattice.chronicle.services.studies.CollectionUploadRequest
import com.openlattice.chronicle.services.studies.LockedStudyUpdate
import com.openlattice.chronicle.services.studies.ParticipantCollectionAcknowledgmentService
import com.openlattice.chronicle.services.studies.StudyLifecycleService
import com.openlattice.chronicle.services.studies.StudyService
import com.openlattice.chronicle.services.studies.requireWritable
import com.openlattice.chronicle.services.studies.requireStudyId
import com.openlattice.chronicle.services.studies.StudySettingsAuditService
import com.openlattice.chronicle.services.studies.StudySettingsNotificationService
import com.openlattice.chronicle.services.studies.checkLockedStudyRevision
import com.openlattice.chronicle.services.studies.collectionSettingsForFeatures
import com.openlattice.chronicle.services.studies.ensureParticipantPolicyMutable
import com.openlattice.chronicle.services.studies.mergeAndStampDataCollectionSettingsVersionLocked
import com.openlattice.chronicle.services.studies.mergeStudySetting
import com.openlattice.chronicle.services.studies.stampInitialDataCollectionSettings
import com.openlattice.chronicle.storage.StorageLayout
import com.openlattice.chronicle.storage.StudyTeamNotesRepository
import com.openlattice.chronicle.study.StudyTeamNote
import com.openlattice.chronicle.study.StudyTeamNoteRequest
import com.openlattice.chronicle.storage.PinnedPlatformConnection
import com.openlattice.chronicle.services.upload.StorageIngest
import com.openlattice.chronicle.services.upload.usageEvents
import com.openlattice.chronicle.services.upload.sensorSamples
import com.openlattice.chronicle.services.upload.batterySample
import com.openlattice.chronicle.services.upload.androidInteractionEvent
import com.openlattice.chronicle.services.upload.androidAudioActivityEvent
import com.openlattice.chronicle.services.upload.androidAudioContentEvent
import com.openlattice.chronicle.services.upload.androidNotificationActivityEvent
import com.openlattice.chronicle.services.upload.androidSleepEvent
import com.openlattice.chronicle.services.upload.androidActivityRecognitionEvent
import com.openlattice.chronicle.services.upload.androidHealthMetricEvent
import com.openlattice.chronicle.services.upload.androidConnectivityStateEvent
import com.openlattice.chronicle.services.upload.androidAppNetworkUsageEvent
import com.openlattice.chronicle.services.upload.androidDeviceSettingsEvent
import com.openlattice.chronicle.services.upload.iosScreenStateEvent
import com.openlattice.chronicle.services.upload.iosMotionActivitySample
import com.openlattice.chronicle.services.upload.iosPedometerBin
import com.openlattice.chronicle.services.upload.iosBatteryEvent
import com.openlattice.chronicle.services.upload.iosNetworkPathEvent
import com.openlattice.chronicle.services.upload.iosSoundClassificationWindow
import com.openlattice.chronicle.services.upload.iosUserIdentificationPrompt
import com.openlattice.chronicle.services.upload.ActivityRecognitionEventsUploadService
import com.openlattice.chronicle.services.upload.AndroidSensorDataUploadService
import com.openlattice.chronicle.services.upload.AppAudioActivityUploadService
import com.openlattice.chronicle.services.upload.AppAudioContentUploadService
import com.openlattice.chronicle.services.upload.AppDataUploadService
import com.openlattice.chronicle.services.upload.AppNetworkUsageUploadService
import com.openlattice.chronicle.services.upload.BatteryTelemetryUploadService
import com.openlattice.chronicle.services.upload.ConnectivityStateEventsUploadService
import com.openlattice.chronicle.services.upload.DeviceSettingsUploadService
import com.openlattice.chronicle.services.upload.HealthMetricsUploadService
import com.openlattice.chronicle.services.upload.InteractionEventsUploadService
import com.openlattice.chronicle.services.upload.AndroidUsageEventSources
import com.openlattice.chronicle.services.upload.IosSourceUploadService
import com.openlattice.chronicle.services.upload.IosSourceUploadServices
import com.openlattice.chronicle.services.upload.NotificationActivityUploadService
import com.openlattice.chronicle.services.upload.ScreenTimeUsageEnvelope
import com.openlattice.chronicle.services.upload.ScreenTimeUsageUploadService
import com.openlattice.chronicle.services.upload.SleepEventsUploadService
import com.openlattice.chronicle.services.upload.UploadDiagnosticsQueryService
import com.openlattice.chronicle.collection.IosUploadDiagnostics
import com.openlattice.chronicle.services.upload.UploadDiagnosticsUploadService
import com.openlattice.chronicle.services.upload.UploadRowRejectedException
import com.openlattice.chronicle.services.upload.SensorReceipt
import com.openlattice.chronicle.storage.MissingSensorWeek
import com.openlattice.chronicle.util.ChronicleStorageException
import com.openlattice.chronicle.util.SqlFailures
import com.openlattice.chronicle.storage.parseSensorUpload
import com.openlattice.chronicle.services.upload.BatteryRequestRejected
import com.openlattice.chronicle.services.upload.parseIosBattery
import com.openlattice.chronicle.services.upload.storeBattery
import com.openlattice.chronicle.services.upload.requireUploadRow
import com.openlattice.chronicle.services.webhooks.WebhookService
import com.openlattice.chronicle.services.webhooks.withStoredSubmission
import com.openlattice.chronicle.sources.AndroidDevice
import com.openlattice.chronicle.sources.IOSDevice
import com.openlattice.chronicle.sources.SourceDevice
import com.openlattice.chronicle.storage.AndroidSensorAvailabilityRepository
import com.openlattice.chronicle.storage.ChroniclePostgresTables
import com.openlattice.chronicle.storage.PostgresColumns
import com.openlattice.chronicle.mapstores.stats.ParticipantStatsMapstore
import com.openlattice.chronicle.storage.ParticipantPurgeCutoff
import com.openlattice.chronicle.storage.PurgeCutoffBatches
import com.openlattice.chronicle.storage.StorageResolver
import com.openlattice.chronicle.study.AndroidDiagnosticsPage
import com.openlattice.chronicle.study.AndroidQuarantineSummary
import com.openlattice.chronicle.study.EnrollmentPreviewResponse
import com.openlattice.chronicle.study.EnrollmentResponse
import com.openlattice.chronicle.study.IosUploadStatus
import com.openlattice.chronicle.study.ParticipantAnnotationsUpdate
import com.openlattice.chronicle.study.ParticipantDataType
import com.openlattice.chronicle.study.Study
import com.openlattice.chronicle.study.StudyApi
import com.openlattice.chronicle.study.StudyApi.Companion.ANDROID_PATH
import com.openlattice.chronicle.study.StudyApi.Companion.AVAILABILITY_PATH
import com.openlattice.chronicle.study.StudyApi.Companion.CONTROLLER
import com.openlattice.chronicle.study.StudyApi.Companion.COLLECTION_PATH
import com.openlattice.chronicle.study.StudyApi.Companion.DATA_PATH
import com.openlattice.chronicle.study.StudyApi.Companion.DEVICES_PATH
import com.openlattice.chronicle.study.StudyApi.Companion.DIAGNOSTICS_PATH
import com.openlattice.chronicle.study.StudyApi.Companion.QUARANTINED_PATH
import com.openlattice.chronicle.study.StudyApi.Companion.IOS_PATH
import com.openlattice.chronicle.study.StudyApi.Companion.ORGANIZATION_ID
import com.openlattice.chronicle.study.StudyApi.Companion.ORGANIZATION_ID_PATH
import com.openlattice.chronicle.study.StudyApi.Companion.ORGANIZATION_PATH
import com.openlattice.chronicle.study.StudyApi.Companion.PARTICIPANTS_PATH
import com.openlattice.chronicle.study.StudyApi.Companion.PARTICIPANT_ID
import com.openlattice.chronicle.study.StudyApi.Companion.PARTICIPANT_ID_PATH
import com.openlattice.chronicle.study.StudyApi.Companion.PARTICIPANT_PATH
import com.openlattice.chronicle.study.StudyApi.Companion.PARTICIPATION_STATUS
import com.openlattice.chronicle.study.StudyApi.Companion.RETRIEVE
import com.openlattice.chronicle.study.StudyApi.Companion.SENSORS_PATH
import com.openlattice.chronicle.study.StudyApi.Companion.SETTINGS_PATH
import com.openlattice.chronicle.study.StudyApi.Companion.SETTING_TYPE
import com.openlattice.chronicle.study.StudyApi.Companion.SETTING_TYPE_PATH
import com.openlattice.chronicle.study.StudyApi.Companion.STATS_PATH
import com.openlattice.chronicle.study.StudyApi.Companion.STATUS_PATH
import com.openlattice.chronicle.study.StudyApi.Companion.STUDY_ID
import com.openlattice.chronicle.study.StudyApi.Companion.STUDY_ID_PATH
import com.openlattice.chronicle.study.StudyApi.Companion.UPLOAD_STATUS_PATH
import com.openlattice.chronicle.study.StudyApi.Companion.VERIFY_PATH
import com.openlattice.chronicle.study.StudySetting
import com.openlattice.chronicle.study.StudySettingType
import com.openlattice.chronicle.study.StudySettings
import com.openlattice.chronicle.study.StudySettingsAuditEntry
import com.openlattice.chronicle.study.StudyUpdate
import com.openlattice.chronicle.util.ChronicleServerUtil
import com.openlattice.chronicle.util.RandomDeviceIdUtils
import com.openlattice.chronicle.util.LogSanitizer
import com.openlattice.chronicle.util.PaginationDefaults
import com.openlattice.chronicle.util.WildcardPreconditionRefused
import com.openlattice.chronicle.util.ifMatchHeader
import com.openlattice.chronicle.util.normalizeEntityTag
import com.openlattice.chronicle.util.validateParticipantId
import com.openlattice.chronicle.services.upload.MAX_UPLOAD_ROWS
import jakarta.inject.Inject
import jakarta.servlet.http.HttpServletResponse
import jakarta.validation.Valid
import jakarta.validation.constraints.Size
import org.slf4j.LoggerFactory
import org.springframework.format.annotation.DateTimeFormat
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.security.core.Authentication
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.ModelAttribute
import org.springframework.web.bind.annotation.PatchMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.context.request.RequestContextHolder
import org.springframework.web.context.request.ServletRequestAttributes
import org.springframework.web.server.ResponseStatusException
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.util.*



/** Study and settings GETs issue an ETag that Caddy can rewrite when it compresses the response. */
internal fun parseSettingsRevisionPrecondition(header: String?): Long =
    parseRevisionPrecondition(header, fromETag = true)

/** Each participant's statusRevision is a number in the list body, with no content-coding variant. */
internal fun parseStatusRevisionPrecondition(header: String?): Long =
    parseRevisionPrecondition(header, fromETag = false)

private fun parseRevisionPrecondition(header: String?, fromETag: Boolean): Long {
    val value = header?.trim(' ', '\t')?.takeIf { it.isNotEmpty() }
        ?: throw ResponseStatusException(HttpStatus.PRECONDITION_REQUIRED, Messages.get("error.study.settingsRevisionRequired"))
    if (value == "*") throw WildcardPreconditionRefused()
    val revision = normalizeEntityTag(value)
    return revision?.toLongOrNull()?.takeIf { it.toString() == revision && (fromETag || value == "\"$it\"") }
        ?: throw ResponseStatusException(HttpStatus.PRECONDITION_FAILED, Messages.get(
            if (fromETag) "error.study.invalidSettingsRevision" else "error.participant.invalidStatusRevision",
        ))
}

/** A phone may clear its queued answer only for this typed refusal. */
internal class SilenceFormDisabledException : ResponseStatusException(
    HttpStatus.CONFLICT, Messages.get("error.study.silenceFormOff"),
) {
    val code = "SILENCE_FORM_DISABLED"
}

internal fun requireSilenceFormEnabled(setting: SilenceFormSetting?) {
    if (setting?.silentAfterHours == null) throw SilenceFormDisabledException()
}

/** APK 102 sent the installation ID as the hardware name. Its updated retry sends "unknown". */
internal fun SourceDevice.enrollmentMetadata(sourceId: String): SourceDevice {
    if (sourceId.isBlank()) return this
    // Short installation IDs can occur inside ordinary model names and version numbers.
    val id = if (EnrollmentAttemptDigest.parseCanonicalUuid(sourceId.lowercase()) != null) {
        Regex(Regex.escape(sourceId), RegexOption.IGNORE_CASE)
    } else {
        Regex("(?<![\\p{L}\\p{N}])${Regex.escape(sourceId)}(?![\\p{L}\\p{N}])")
    }
    fun scrub(text: String) = if (id.containsMatchIn(text)) "unknown" else text
    if (this is IOSDevice) return IOSDevice(
        systemName = scrub(systemName), model = scrub(model), localizedModel = scrub(localizedModel),
        version = scrub(version), apnDeviceToken = apnDeviceToken, sharedDevice = sharedDevice,
    )
    if (this !is AndroidDevice) return this
    fun scrubValue(value: Any?): Any? = when (value) {
        is String -> scrub(value)
        is Map<*, *> -> value.filterKeys { !id.containsMatchIn(it.toString()) }.mapValues { scrubValue(it.value) }
        is List<*> -> value.map { scrubValue(it) }
        else -> value
    }
    return copy(
        device = scrub(device), model = scrub(model), codename = scrub(codename), brand = scrub(brand),
        osVersion = scrub(osVersion), sdkVersion = scrub(sdkVersion), product = scrub(product),
        additionalInfo = additionalInfo.filterKeys { !id.containsMatchIn(it) }.mapValues {
            scrubValue(it.value) ?: throw ResponseStatusException(HttpStatus.BAD_REQUEST)
        },
    )
}

/** Public enrollment always presents one complete, replay-safe invitation credential. */
internal fun requireV4EnrollmentCredentials(
    authentication: Authentication?,
    enrollmentCode: String?,
    manifestDigest: String?,
    enrollmentAttemptId: String?,
    proposedApiKey: String?,
) {
    if (authentication !is MobileEnrollmentAuthenticationToken ||
        listOf(enrollmentCode, manifestDigest, enrollmentAttemptId, proposedApiKey).any { it.isNullOrBlank() }) {
        throw ResponseStatusException(HttpStatus.UNAUTHORIZED, Messages.get("error.enrollment.credentialInvalid"))
    }
}


/**
 * @author Solomon Tang <solomon@openlattice.com>
 */

// reason: Spring routing controller — DI constructor + handler set is the public surface; every catch(Exception) is an
// intentional request-handler boundary that records an audit-failure event and rethrows; restructuring risks auth/routing behavior
@Suppress("LargeClass", "TooManyFunctions", "LongParameterList", "TooGenericExceptionCaught")
@RestController
@RequestMapping(CONTROLLER)
public open class StudyController @Inject constructor(
    hazelcastInstance: HazelcastInstance,
    public val storageResolver: StorageResolver,
    public val enrollmentService: EnrollmentService,
    public val studyService: StudyService,
    public val screenTimeUsageUploadService: ScreenTimeUsageUploadService,
    public val androidSensorDataUploadService: AndroidSensorDataUploadService,
    public val batteryTelemetryUploadService: BatteryTelemetryUploadService,
    public val interactionEventsUploadService: InteractionEventsUploadService,
    public val appAudioActivityUploadService: AppAudioActivityUploadService,
    public val appAudioContentUploadService: AppAudioContentUploadService,
    public val notificationActivityUploadService: NotificationActivityUploadService,
    public val sleepEventsUploadService: SleepEventsUploadService,
    public val activityRecognitionEventsUploadService: ActivityRecognitionEventsUploadService,
    public val healthMetricsUploadService: HealthMetricsUploadService,
    public val connectivityStateEventsUploadService: ConnectivityStateEventsUploadService,
    public val appNetworkUsageUploadService: AppNetworkUsageUploadService,
    public val deviceSettingsUploadService: DeviceSettingsUploadService,
    public val uploadDiagnosticsUploadService: UploadDiagnosticsUploadService,
    public val iosSourceUploadServices: IosSourceUploadServices,
    public val appDataUploadService: AppDataUploadService,
    public val downloadService: DataDownloadService,
    public val enrollmentManager: EnrollmentManager,
    override val authorizationManager: AuthorizationManager,
    override val auditingManager: AuditingManager,
    public val auditService: AuditService,
    public val studySettingsAuditService: StudySettingsAuditService,
    public val participantCollectionAcknowledgmentService: ParticipantCollectionAcknowledgmentService,
    public val studySettingsNotificationService: StudySettingsNotificationService,
    public val apiKeyService: ApiKeyService,
    public val dataDeletionOrchestrator: DataDeletionOrchestrator,
    public val studyLifecycleService: StudyLifecycleService,
    public val webhookService: WebhookService,
    private val enrollmentManifestService: EnrollmentManifestService,
//    private val managementApi: ManagementAPI,
) : StudyApi, AuthorizingComponent {

    private val studies = HazelcastMap.STUDIES.getMap(hazelcastInstance)
    private val uploadDiagnosticsQueryService by lazy { UploadDiagnosticsQueryService(storageResolver) }

    private fun mobileUploadEnrollmentGate(
        studyId: UUID,
        participantId: String,
        randomDeviceId: UUID,
        operation: String,
        allowCollectionHaltResolution: Boolean = false,
        decisionSeq: Long? = null,
    ) {
        if (SecurityContextHolder.getContext().authentication is ApiKeyAuthenticationToken) {
            requireAcknowledgmentApiKey(studyId, participantId, randomDeviceId)
        } else {
            ensureWriteAccess(AclKey(studyId))
        }
        // A deleted participant (row quarantined or erased) gets notEnrolled, not a 409.
        val participationStatus = enrollmentManager.getDeviceParticipationStatus(studyId, participantId)
        var responseReasonKey = "error.enrollment.notEnrolled"
        val (rejectionLog, logAsError) = when {
            participationStatus !in setOf(ParticipationStatus.ENROLLED, ParticipationStatus.PAUSED, ParticipationStatus.COLLECTION_COMPLETED) ->
                "participant is not actively enrolled (status=$participationStatus)" to false
            !enrollmentManager.isKnownDatasource(studyId, participantId, randomDeviceId) ->
                "data source not found" to true
            participationStatus == ParticipationStatus.ENROLLED && !allowCollectionHaltResolution &&
                // Only the atomic recheck can distinguish a missing citation from a standing decline.
                uploadDecisionSeq(decisionSeq) == null &&
                participantCollectionAcknowledgmentService.isCollectionHalted(
                    studyId, participantId, randomDeviceId, beforeUpload = true,
                ) -> {
                responseReasonKey = "error.enrollment.collectionHalted"
                "required collection consent is unresolved" to false
            }
            else -> return
        }
        rejectMobileUpload(studyId, participantId, randomDeviceId, operation, responseReasonKey, rejectionLog, logAsError)
    }

    /**
     * Runs a device-data write atomically with the collection-halt predicate, judged by the batch's settings version
     * and decision sequence headers. [mobileUploadEnrollmentGate] stays as the cheap fast-fail; the write runs inside
     * the recheck's transaction. An unrecorded decision is retryable and leaves no upload receipt.
     */
    private fun <T> guardedDeviceWrite(
        studyId: UUID,
        participantId: String,
        randomDeviceId: UUID,
        operation: String,
        uploadSources: Set<CollectionSource>,
        allowQueuedCaptures: Boolean = true,
        write: (StorageIngest?) -> T,
    ): T = collectionWriteOrReject(studyId, participantId, randomDeviceId, operation) {
        val request = uploadRequest(studyId, participantId, randomDeviceId)
        participantCollectionAcknowledgmentService.withCollectionUploadRecheck(
            request, uploadSources, allowPartial = false, allowQueuedCaptures = allowQueuedCaptures,
        ) { write(storageIngest(request)) }
    }

    /**
     * A phone model (`X-Chronicle-Device-Model`, sent by Android and iPhone uploads) that differs from the one recorded
     * under this enrollment goes into the participant's history, in the upload's transaction: a backup restored onto
     * another phone keeps the enrollment and shows up as a model change.
     */
    private fun recordDeviceModel(connection: java.sql.Connection, request: CollectionUploadRequest) {
        val model = requestHeader(DEVICE_MODEL_HEADER)?.trim()?.takeIf { it.isNotEmpty() } ?: return
        if (model.length > ParticipantHistoryRepository.MAX_DEVICE_MODEL_LENGTH) {
            throw ResponseStatusException(
                HttpStatus.BAD_REQUEST, Messages.format("error.request.headerTooLong", DEVICE_MODEL_HEADER),
            )
        }
        ParticipantHistoryRepository(connection)
            .recordDeviceModel(request.studyId, request.participantId, request.randomDeviceId, model)
    }

    private fun <T> collectionWriteOrReject(
        studyId: UUID, participantId: String, randomDeviceId: UUID, operation: String, write: () -> T,
    ): T = try {
        write()
    } catch (halted: CollectionHaltedException) {
        logger.warn("Collection halt landed between the upload gate and the write, rejecting {}", operation, halted)
        rejectMobileUpload(
            studyId,
            participantId,
            randomDeviceId,
            operation,
            "error.enrollment.collectionHalted",
            "required collection consent became unresolved before the write committed",
            logAsError = false,
        )
    }

    private fun rejectMobileUpload(
        studyId: UUID,
        participantId: String,
        randomDeviceId: UUID,
        operation: String,
        responseReasonKey: String,
        rejectionLog: String,
        logAsError: Boolean,
    ): Nothing {
        val participantRef = LogSanitizer.stableFingerprint(participantId, "participant")
        val dataSourceRef = LogSanitizer.stableFingerprint(randomDeviceId.toString(), "device")
        if (logAsError) {
            logger.error(
                "{}, rejecting {} - studyId = {}, participantRef = {}, dataSourceRef = {}",
                rejectionLog,
                operation,
                studyId,
                participantRef,
                dataSourceRef,
            )
        } else {
            logger.warn(
                "{}, rejecting {} - studyId = {}, participantRef = {}, dataSourceRef = {}",
                rejectionLog,
                operation,
                studyId,
                participantRef,
                dataSourceRef,
            )
        }
        auditService.logWithContext {
            action(AuditEventType.DATA_SUBMISSION)
            resourceType("MobileUpload")
            studyId(studyId)
            success(false)
            additionalData(
                mapOf(
                    "participantId" to participantId,
                    "randomDeviceId" to randomDeviceId.toString(),
                    "operation" to operation,
                    "reason" to responseReasonKey,
                )
            )
        }
        throw ResponseStatusException(
            HttpStatus.FORBIDDEN,
            Messages.get(responseReasonKey),
        )
    }

    private fun storageIngest(request: CollectionUploadRequest): StorageIngest? {
        val connection = PinnedPlatformConnection.owningConnection(storageResolver.getPlatformStorage()) ?: return null
        if (!StorageLayout.isModern(connection)) return null
        return StorageIngest.fromHttp(connection, request).also { recordDeviceModel(connection, request) }
    }

    /** The upload's identity and the settings version and decision sequence its rows were captured under (headers). */
    private fun uploadRequest(
        studyId: UUID, participantId: String, randomDeviceId: UUID, settingsVersion: Int? = null, decisionSeq: Long? = null,
    ) = CollectionUploadRequest(studyId, participantId, randomDeviceId, uploadSettingsVersion(settingsVersion), uploadDecisionSeq(decisionSeq),
        (SecurityContextHolder.getContext().authentication as? ApiKeyAuthenticationToken)?.keyId)

    private fun uploadSettingsVersion(version: Int? = null): Int? =
        (version?.toString() ?: requestHeader(CollectionUploadEvidence.SETTINGS_VERSION_HEADER))?.let { raw ->
        raw.toIntOrNull()?.takeIf { it > 0 }
            ?: throw ResponseStatusException(HttpStatus.BAD_REQUEST, Messages.get("error.study.invalidCollectionSettingsVersion"))
    }

    private fun uploadDecisionSeq(seq: Long? = null): Long? =
        (seq?.toString() ?: requestHeader(CollectionUploadEvidence.DECISION_SEQ_HEADER))?.let { raw ->
            raw.toLongOrNull()?.takeIf { it > 0 }
                ?: throw ResponseStatusException(HttpStatus.BAD_REQUEST, Messages.get("error.study.invalidCollectionDecisionSeq"))
        }

    private fun requestHeader(name: String): String? =
        (RequestContextHolder.getRequestAttributes() as? ServletRequestAttributes)?.request?.getHeader(name)

    private fun settingsRevisionPrecondition(): Long = parseSettingsRevisionPrecondition(
        (RequestContextHolder.getRequestAttributes() as? ServletRequestAttributes)?.request?.ifMatchHeader(),
    )

    /** Publishes the study's settings revision as a strong `ETag` for `If-Match` preconditions. */
    private fun setSettingsRevisionEtag(revision: Long) {
        (RequestContextHolder.getRequestAttributes() as? ServletRequestAttributes)
            ?.response
            ?.setHeader(HttpHeaders.ETAG, "\"$revision\"")
    }

    private fun getStudyWithEtag(studyId: UUID): Study = studyService.getStudy(studyId).also {
        setSettingsRevisionEtag(it.settingsRevision)
    }

    private fun requireAcknowledgmentApiKey(
        studyId: UUID,
        participantId: String,
        randomDeviceId: UUID,
    ): ApiKeyAuthenticationToken {
        val mobileKey = SecurityContextHolder.getContext().authentication as? ApiKeyAuthenticationToken
            ?: throw ResponseStatusException(HttpStatus.UNAUTHORIZED, Messages.get("error.enrollment.apiKeyRequired"))
        if (mobileKey.studyId != studyId || mobileKey.participantId != participantId || mobileKey.randomDeviceId != randomDeviceId) {
            throw ResponseStatusException(HttpStatus.FORBIDDEN, Messages.get("error.enrollment.apiKeyMismatch"))
        }
        return mobileKey
    }

    internal companion object {
        private val logger = LoggerFactory.getLogger(StudyController::class.java)!!
        private val GET_STUDY_DEVICES_SQL = """
            SELECT participant_id, random_device_id, device_type, source_device
            FROM devices
            WHERE study_id = ?
            ORDER BY participant_id, random_device_id
            LIMIT ? OFFSET ?
        """.trimIndent()

        // Reduce to one row per upload before joining receipts. The dashboard needs no app labels.
        internal val MODERN_IOS_UPLOAD_STATUS_SQL = """
            WITH page AS MATERIALIZED (
                SELECT DISTINCT s.study_id, s.participant_id
                FROM public.streams s
                WHERE s.study_id = ? AND EXISTS (
                    SELECT 1 FROM public.ios_screen_time_captures t WHERE t.stream_id = s.stream_id
                )
                ORDER BY s.participant_id LIMIT ? OFFSET ?
            ), receipts AS MATERIALIZED (
                SELECT s.participant_id, s.device_id, t.upload_id, count(*) AS rows,
                       max(t.observation_end_at + CASE WHEN t.observation_end_ns >= 500 AND h.record_id IS NOT NULL
                            THEN interval '1 microsecond' ELSE interval '0' END) AS window_end
                FROM public.ios_screen_time_captures t JOIN public.streams s USING (stream_id)
                JOIN page USING (study_id, participant_id)
                LEFT JOIN public.export_historical_ids h USING (stream_id, record_id)
                GROUP BY s.participant_id, s.device_id, t.upload_id
            )
            SELECT participant_id, sum(rows)::bigint AS committed_rows,
                   max(received_at) FILTER (WHERE received_at <= now()) AS last_committed_at,
                   max(window_end) AS last_observation_end_at
            FROM receipts JOIN public.uploads USING (device_id, upload_id)
            GROUP BY participant_id ORDER BY participant_id
        """.trimIndent()

        internal val GET_IOS_UPLOAD_STATUS_SQL = """
            SELECT ${PostgresColumns.PARTICIPANT_ID.name},
                   count(*)::bigint AS committed_rows,
                   max(${PostgresColumns.UPLOADED_AT.name}) FILTER (WHERE ${PostgresColumns.UPLOADED_AT.name} <= now())
                       AS last_committed_at,
                   max(${PostgresColumns.SCREEN_TIME_OBSERVATION_END.name}) AS last_observation_end_at
            FROM ${ChroniclePostgresTables.IOS_SCREEN_TIME_USAGE.name}
            WHERE ${PostgresColumns.STUDY_ID.name} = ?
            GROUP BY ${PostgresColumns.PARTICIPANT_ID.name}
            ORDER BY ${PostgresColumns.PARTICIPANT_ID.name}
            LIMIT ? OFFSET ?
        """.trimIndent()

    }

    private fun enrollDevice(
        studyId: UUID,
        participantId: String,
        sourceRandomDeviceId: String,
        sourceDevice: SourceDevice,
        proposedApiKey: String,
        enrollmentAttemptId: UUID,
    ): EnrollmentResponse {
        validateParticipantId(participantId)
        val realStudyId = studyService.requireStudyId(studyId)

        val randomDeviceId = RandomDeviceIdUtils.deriveRandomDeviceId(realStudyId, participantId, sourceRandomDeviceId)

        return try {
            val id = enrollmentService.registerDevice(realStudyId, participantId, randomDeviceId, sourceDevice)

            // Issue a per-device API key bound to (studyId, participantId, chronicleId).
            // The Android client persists this key and sends it as X-Api-Key for all
            // subsequent uploads to this server. ApiKeyAuthenticationFilter enforces
            // that the path's studyId/participantId match the key's binding.
            //
            // Failure here propagates: this server REQUIRES API-key auth on v4 mobile
            // uploads, so silently returning apiKey=null would leave the client persisting
            // an unworkable enrollment that 403s on every upload. Better to fail enrollment
            // visibly and let the client retry.
            val apiKey = apiKeyService.installMobileApiKey(
                studyId = realStudyId,
                participantId = participantId,
                randomDeviceId = id,
                enrollmentAttemptId = enrollmentAttemptId,
                proposedApiKey = proposedApiKey,
            )

            val status = enrollmentService.getDeviceCollectionStatus(realStudyId, participantId, apiKey.keyId)
            val response = EnrollmentResponse(chronicleId = id, apiKey = apiKey.rawKey,
                hardStopGeneration = status.hardStop?.generation ?: 0, purgeCutoff = status.purgeCutoff)
            auditService.logWithContext {
                action(AuditEventType.DEVICE_ENROLLMENT)
                resourceType("Device")
                resourceId(id)
                studyId(realStudyId)
                success(true)
                accessedPHI(true)
                phiFields(listOf("participantId", "deviceInfo"))
                additionalData(mapOf(
                    "participantId" to participantId,
                    "randomDeviceId" to id.toString(),
                    "deviceType" to (sourceDevice.javaClass.simpleName)
                ))
            }
            response
        } catch (ex: Exception) {
            // Log failed enrollment attempts for security monitoring
            auditService.logWithContext {
                action(AuditEventType.DEVICE_ENROLLMENT)
                resourceType("Device")
                studyId(realStudyId)
                success(false)
                additionalData(mapOf(
                    "participantId" to participantId,
                    "randomDeviceId" to randomDeviceId.toString()
                ))
            }
            throw ex
        }
    }

    override fun getEnrollmentPreviewV4(
        studyId: UUID,
        participantId: String,
        enrollmentCode: String,
        platform: CollectionPlatform,
    ): EnrollmentPreviewResponse = enrollmentManifestService.getPreview(studyId, participantId, enrollmentCode, platform)

    override fun enrollV4(
        studyId: UUID,
        participantId: String,
        sourceRandomDeviceId: String,
        datasource: SourceDevice,
        enrollmentCode: String?,
        manifestDigest: String?,
        enrollmentAttemptId: String?,
        proposedApiKey: String?,
    ): EnrollmentResponse {
        requireV4EnrollmentCredentials(
            SecurityContextHolder.getContext().authentication,
            enrollmentCode,
            manifestDigest,
            enrollmentAttemptId,
            proposedApiKey,
        )
        checkNotNull(enrollmentCode)
        checkNotNull(manifestDigest)
        checkNotNull(enrollmentAttemptId)
        checkNotNull(proposedApiKey)
        val metadata = datasource.enrollmentMetadata(sourceRandomDeviceId)
        when (enrollmentManifestService.authorizeEnrollmentAttempt(
            studyId,
            participantId,
            enrollmentCode,
            manifestDigest,
            enrollmentAttemptId,
            sourceRandomDeviceId,
            metadata,
            proposedApiKey,
        )) {
            EnrollmentAuthorization.AUTHORIZED -> Unit
            EnrollmentAuthorization.STUDY_CHANGED -> throw EnrollmentAttemptEndedException(HttpStatus.CONFLICT,
                Messages.get("error.enrollment.studyChanged"), EnrollmentAttemptContracts.ENROLLMENT_STUDY_CHANGED_CODE)
            EnrollmentAuthorization.CANCELLED -> throw enrollmentCancelled()
            EnrollmentAuthorization.CODE_ALREADY_USED -> throw EnrollmentAttemptEndedException(HttpStatus.UNAUTHORIZED,
                Messages.get("error.enrollment.codeAlreadyUsed"), EnrollmentAttemptContracts.ENROLLMENT_CODE_ALREADY_USED_CODE)
            EnrollmentAuthorization.REFUSED -> throw ResponseStatusException(
                HttpStatus.UNAUTHORIZED,
                Messages.get("error.enrollment.credentialInvalid"),
            )
        }
        return try {
            enrollDevice(
                studyId,
                participantId,
                sourceRandomDeviceId,
                metadata,
                proposedApiKey,
                UUID.fromString(enrollmentAttemptId),
            )
        } catch (_: InvalidEnrollmentAttemptException) {
            // A cancel that won the device lock after the bind committed ends this attempt as cancelled.
            if (apiKeyService.isCancelledEnrollmentKey(proposedApiKey)) throw enrollmentCancelled()
            throw ResponseStatusException(
                HttpStatus.UNAUTHORIZED,
                Messages.get("error.enrollment.credentialInvalid"),
            )
        }
    }

    private fun enrollmentCancelled() = EnrollmentAttemptEndedException(HttpStatus.GONE,
        Messages.get("error.enrollment.cancelled"), EnrollmentAttemptContracts.ENROLLMENT_CANCELLED_CODE)

    @Timed
    @PostMapping(
        consumes = [MediaType.APPLICATION_JSON_VALUE],
        produces = [MediaType.APPLICATION_JSON_VALUE],
    )
    override fun createStudy(@Valid @RequestBody study: Study): UUID {
        ensureAuthenticated()
        val stampedStudy = stampInitialDataCollectionSettings(study)
        stampedStudy.organizationIds.forEach { organizationId -> ensureOwnerAccess(AclKey(organizationId)) }
        logger.info("Creating study associated with organizations ${stampedStudy.organizationIds}")
        return try {
            val id = studyService.createStudy(stampedStudy) { connection, createdId ->
                studySettingsAuditService.recordSettingsDiff(createdId, emptyMap(), stampedStudy.settings, connection)
            }
            auditService.logWithContext {
                action(AuditEventType.STUDY_CREATE)
                resourceType("Study")
                resourceId(id)
                success(true)
                additionalData(mapOf("organizationIds" to stampedStudy.organizationIds.toString()))
            }
            id
        } catch (ex: Exception) {
            auditService.logWithContext {
                action(AuditEventType.STUDY_CREATE)
                resourceType("Study")
                success(false)
            }
            throw ex
        }
    }

    @Timed
    @GetMapping(
        path = [STUDY_ID_PATH],
        produces = [MediaType.APPLICATION_JSON_VALUE],
    )
    override fun getStudy(@PathVariable(STUDY_ID) studyId: UUID): Study {
        ensureReadAccess(AclKey(studyId))
        logger.info("Retrieving study with id $studyId")

        return try {
            val study = getStudyWithEtag(studyId)
            recordReadEvent(
                AuditableEvent(
                    AclKey(studyId),
                    eventType = AuditEventType.GET_STUDY,
                    description = "",
                    study = studyId,
                    organization = IdConstants.UNINITIALIZED.id,
                    data = mapOf()
                )
            )
            auditService.logWithContext {
                action(AuditEventType.VIEW)
                resourceType("Study")
                resourceId(studyId)
                studyId(studyId)
                success(true)
            }
            study
        } catch (ex: NoSuchElementException) {
            auditService.logWithContext {
                action(AuditEventType.VIEW)
                resourceType("Study")
                studyId(studyId)
                success(false)
            }
            throw StudyNotFoundException(studyId, "No study with id $studyId found.", ex)
        }

    }

    @Timed
    @GetMapping(
        path = [ORGANIZATION_PATH + ORGANIZATION_ID_PATH],
        produces = [MediaType.APPLICATION_JSON_VALUE],
    )
    override fun getOrgStudies(
        @PathVariable(ORGANIZATION_ID) organizationId: UUID,
        @RequestParam(defaultValue = "100") limit: Int,
        @RequestParam(defaultValue = "0") offset: Int,
    ): List<Study> {
        val safeLimit = PaginationDefaults.clampLimit(limit)
        val safeOffset = PaginationDefaults.clampOffset(offset)

        ensureReadAccess(AclKey(organizationId))
        val currentUser = Principals.getCurrentSecurablePrincipal()
        logger.info("Retrieving studies with organization id $organizationId on behalf of ${currentUser.principal.id}")

        return try {
            val studies = studyService.getOrgStudies(organizationId, safeLimit, safeOffset)
            recordReadEvents(studies.map { study ->
                    AuditableEvent(
                        AclKey(study.id),
                        currentUser.id,
                        currentUser.principal,
                        eventType = AuditEventType.GET_STUDY,
                        study = study.id,
                        organization = organizationId,
                    )
            })
            auditService.logWithContext {
                action(AuditEventType.LIST)
                resourceType("Study")
                organizationId(organizationId)
                success(true)
                additionalData(mapOf("studyCount" to studies.size))
            }

            studies
        } catch (ex: NoSuchElementException) {
            auditService.logWithContext {
                action(AuditEventType.LIST)
                resourceType("Study")
                organizationId(organizationId)
                success(false)
            }
            throw OrganizationNotFoundException(organizationId, "No organization with id $organizationId found.", ex)
        }

    }

    @Timed
    @PatchMapping(
        path = [STUDY_ID_PATH + SETTINGS_PATH + SETTING_TYPE_PATH],
        consumes = [MediaType.APPLICATION_JSON_VALUE]
    )
    override fun updateStudySettings(
        @PathVariable(STUDY_ID) studyId: UUID,
        @PathVariable(SETTING_TYPE) settingType: StudySettingType,
        @Valid @RequestBody settings: StudySetting,
    ): OK {
        when (settingType) {
            else -> ensureWriteAccess(AclKey(studyId))
        }

        val expectedRevision = settingsRevisionPrecondition()

        return try {
            val persistedUpdate = persistLockedStudySettingsMutation(studyId, expectedRevision) { priorSettings ->
                mergeStudySetting(priorSettings, settingType, settings)
            }
            setSettingsRevisionEtag(persistedUpdate.settingsRevision)
            studyService.refreshStudyCache(setOf(studyId))

            auditService.logWithContext {
                action(AuditEventType.SETTINGS_CHANGE)
                resourceType("StudySettings")
                resourceId(studyId)
                studyId(studyId)
                success(true)
                additionalData(mapOf("settingType" to settingType.name))
            }

            studySettingsNotificationService.notifySettingsChanged(studyId)

            ok
        } catch (ex: Exception) {
            auditService.logWithContext {
                action(AuditEventType.SETTINGS_CHANGE)
                resourceType("StudySettings")
                studyId(studyId)
                success(false)
            }
            throw ex
        }
    }

    @Timed
    @RequiresStudyAccess(StudyPermission.VIEW_AUDIT_LOG)
    @GetMapping(
        path = [STUDY_ID_PATH + SETTINGS_PATH + StudyApi.AUDIT_PATH],
        produces = [MediaType.APPLICATION_JSON_VALUE]
    )
    override fun getStudySettingsAudit(
        @PathVariable(STUDY_ID) studyId: UUID,
        @RequestParam(defaultValue = "50") limit: Int,
        @RequestParam(defaultValue = "0") offset: Int
    ): List<StudySettingsAuditEntry> {
        return studySettingsAuditService.getAuditHistory(studyId, limit.coerceIn(1, 200), offset.coerceAtLeast(0))
    }

    @Timed
    @GetMapping(
        path = [STUDY_ID_PATH + SETTINGS_PATH + StudyApi.ACKNOWLEDGMENTS_PATH],
        produces = [MediaType.APPLICATION_JSON_VALUE]
    )
    override fun getStudyCollectionAcknowledgments(
        @PathVariable(STUDY_ID) studyId: UUID,
        @RequestParam(defaultValue = "50") limit: Int,
        @RequestParam(defaultValue = "0") offset: Int
    ): List<CollectionAcknowledgmentEntry> {
        ensureReadAccess(AclKey(studyId))
        val acknowledgments = participantCollectionAcknowledgmentService.getAcknowledgments(
            studyId, limit.coerceIn(1, 200), offset.coerceAtLeast(0)
        )
        auditService.logWithContext {
            action(AuditEventType.PARTICIPANT_DATA_ACCESS)
            resourceType("CollectionAcknowledgments")
            studyId(studyId)
            success(true)
            accessedPHI(true)
            phiFields(listOf("participantId", "sourceRandomDeviceId", "collectionDecisions"))
            additionalData(mapOf("participantCount" to acknowledgments.map { it.participantId }.distinct().size))
        }
        return acknowledgments
    }

    /**
     * Records a settings-audit entry for every setting type that actually changed
     * between [before] and [after]. This is the single source of settings-audit
     * coverage: the study-create, general-update, and legacy data-collection write
     * paths all funnel through it (and the per-type PATCH path inherits it via the
     * general update it delegates to), so no settings write escapes the trail.
     *
     * Equality is decided on the serialized JSON so a type whose value object lacks
     * structural equality is not spuriously reported. Removals (a type present in
     * [before] but absent in [after]) are skipped — the audit entry requires a
     * non-null after-value and settings are replaced/added, never dropped, in
     * practice. Audit failures roll back the settings transaction.
     */
    // reason: the two continues (skip-unchanged, skip-absent-after) are the clearest expression of the diff scan; restructuring loop control is risky
    



    @Timed
    @PatchMapping(
        path = [STUDY_ID_PATH],
        consumes = [MediaType.APPLICATION_JSON_VALUE]
    )
    override fun updateStudy(
        @PathVariable(STUDY_ID) studyId: UUID,
        @Valid @RequestBody study: StudyUpdate,
        @RequestParam(value = RETRIEVE, required = false, defaultValue = "false") retrieve: Boolean,
    ): Study? {
        val expectedRevision = settingsRevisionPrecondition()
        val studyAclKey = AclKey(studyId)
        ensureOwnerAccess(studyAclKey)
        val currentUser = Principals.getCurrentSecurablePrincipal()
        logger.info("Updating study with id $studyId on behalf of ${currentUser.principal.id}")
        return try {
            val persistedUpdate = persistStudyUpdate(studyId, study, studyAclKey, currentUser, expectedRevision)
            setSettingsRevisionEtag(persistedUpdate.settingsRevision)
            studyService.refreshStudyCache(setOf(studyId))
            auditService.logWithContext {
                action(AuditEventType.STUDY_UPDATE)
                resourceType("Study")
                resourceId(studyId)
                studyId(studyId)
                success(true)
            }
            if (retrieve) getStudyWithEtag(studyId) else null
        } catch (ex: Exception) {
            auditService.logWithContext {
                action(AuditEventType.STUDY_UPDATE)
                resourceType("Study")
                studyId(studyId)
                success(false)
            }
            throw ex
        }
    }

    private fun persistStudyUpdate(
        studyId: UUID,
        requestedStudy: StudyUpdate,
        studyAclKey: AclKey,
        currentUser: SecurablePrincipal,
        expectedRevision: Long?,
    ): LockedStudyUpdate =
        storageResolver.getPlatformStorage().connection.use { connection ->
            AuditedTransactionBuilder<LockedStudyUpdate>(connection, auditingManager)
                .transaction { transaction ->
                    checkLockedStudyRevision(transaction, studyId, expectedRevision)
                    val lockedUpdate = mergeAndStampDataCollectionSettingsVersionLocked(
                        transaction,
                        studyId,
                        requestedStudy,
                    )
                    lockedUpdate.stampedStudy.settings?.let { requestedSettings ->
                        ensureParticipantPolicyMutable(
                            transaction,
                            studyId,
                            lockedUpdate.priorSettings,
                            requestedSettings,
                        )
                    }
                    studyService.updateStudy(transaction, studyId, lockedUpdate.stampedStudy)
                    lockedUpdate.stampedStudy.settings?.let { settings ->
                        studySettingsAuditService.recordSettingsDiff(studyId, lockedUpdate.priorSettings ?: emptyMap(), settings, transaction)
                    }
                    lockedUpdate.copy(settingsRevision = studyService.getStudySettingsRevision(transaction, studyId))
                }
                .audit { _ ->
                    listOf(
                        AuditableEvent(
                            studyAclKey,
                            currentUser.id,
                            currentUser.principal,
                            AuditEventType.UPDATE_STUDY,
                            study = studyId,
                            data = mapOf(),
                        ),
                    )
                }
                .buildAndRun()
        }

    @Timed
    @DeleteMapping(
        path = [STUDY_ID_PATH],
        produces = [MediaType.APPLICATION_JSON_VALUE],
    )
    override fun destroyStudy(@PathVariable studyId: UUID): Iterable<UUID> {
        ensureOwnerAccess(AclKey(studyId))
        val currentUser = Principals.getCurrentSecurablePrincipal()
        logger.info("Quarantining study {} for verified deletion", studyId)
        return try {
            val operationId = studyLifecycleService.requestStudyDeletion(
                studyId = studyId,
                userId = currentUser.id.toString(),
            )
            recordCommittedEvent(
                AuditableEvent(
                    aclKey = AclKey(operationId),
                    securablePrincipalId = currentUser.id,
                    principal = currentUser.principal,
                    eventType = AuditEventType.DELETE_STUDY,
                    description = "Study deletion requested; data is blocked until an owner runs the erasure",
                    study = studyId,
                    data = mapOf("operationId" to operationId.toString()),
                )
            )
            auditService.logWithContext {
                action(AuditEventType.STUDY_DELETE)
                resourceType("Study")
                resourceId(studyId)
                studyId(studyId)
                success(true)
                accessedPHI(true)
                phiFields(listOf("participantData", "studyData"))
            }
            listOf(operationId)
        } catch (ex: Exception) {
            auditService.logWithContext {
                action(AuditEventType.STUDY_DELETE)
                resourceType("Study")
                studyId(studyId)
                success(false)
            }
            throw ex
        }
    }

    @Timed
    @DeleteMapping(
        path = [STUDY_ID_PATH + PARTICIPANTS_PATH],
        consumes = [MediaType.APPLICATION_JSON_VALUE],
        produces = [MediaType.APPLICATION_JSON_VALUE],
    )
    override fun deleteStudyParticipants(
        @PathVariable(STUDY_ID) studyId: UUID,
        @RequestBody participantIds: Set<String>,
    ): Iterable<UUID> {
        require(participantIds.size <= PaginationDefaults.MAX_BULK_IDS) {
            "Cannot delete more than ${PaginationDefaults.MAX_BULK_IDS} participants in a single request"
        }
        ensureValidStudy(studyId)
        ensureOwnerAccess(AclKey(studyId))

        return try {
            val operationIds = participantIds.map { participantId ->
                val transaction = dataDeletionOrchestrator.quarantineParticipantAtomically(
                    studyId = studyId,
                    participantId = participantId,
                    mode = DataDeletionMode.WITHDRAW_AND_ERASE,
                    requestedBy = Principals.getCurrentUser().id,
                    idempotencyKey = UUID.randomUUID(),
                ) { connection ->
                    ParticipantQuarantineDecision(
                        Unit,
                        createOperation = true,
                        auditEvent = studyService.updateParticipationStatus(
                            connection, studyId, participantId, ParticipationStatus.NOT_ENROLLED,
                        ),
                    )
                }
                checkNotNull(transaction.operationId)
            }
            recordCommittedEvent(
                AuditableEvent(
                    AclKey(studyId),
                    eventType = AuditEventType.DELETE_PARTICIPANTS,
                    description = "Participant refs ${LogSanitizer.stableFingerprints(participantIds, "participant")} " +
                        "are blocked pending an owner-run erasure",
                    study = studyId,
                    data = mapOf("operationIds" to operationIds.map(UUID::toString)),
                )
            )
            auditService.logWithContext {
                action(AuditEventType.DATA_DELETION)
                resourceType("Participant")
                studyId(studyId)
                success(true)
                accessedPHI(true)
                phiFields(listOf("participantId", "participantData"))
                additionalData(mapOf("participantCount" to participantIds.size))
            }
            operationIds
        } catch (ex: Exception) {
            auditService.logWithContext {
                action(AuditEventType.DATA_DELETION)
                resourceType("Participant")
                studyId(studyId)
                success(false)
            }
            throw ex
        }
    }

    @Timed
    @PostMapping(
        path = [STUDY_ID_PATH + PARTICIPANT_PATH],
        consumes = [MediaType.APPLICATION_JSON_VALUE]
    )
    override fun registerParticipant(
        @PathVariable(STUDY_ID) studyId: UUID,
        @Valid @RequestBody participant: Participant,
    ): UUID {
        ensureValidStudy(studyId)
        ensureWriteAccess(AclKey(studyId))

        return try {
            val id = studyService.registerParticipant(studyId, participant)
            auditService.logWithContext {
                action(AuditEventType.PARTICIPANT_ENROLL)
                resourceType("Participant")
                resourceId(id)
                studyId(studyId)
                success(true)
                accessedPHI(true)
                phiFields(listOf("participantId"))
            }
            id
        } catch (ex: Exception) {
            auditService.logWithContext {
                action(AuditEventType.PARTICIPANT_ENROLL)
                resourceType("Participant")
                studyId(studyId)
                success(false)
            }
            throw ex
        }
    }

    @Timed
    public fun uploadScreenTimeData(
        @PathVariable(STUDY_ID) studyId: UUID,
        @PathVariable(PARTICIPANT_ID) participantId: String,
        sourceRandomDeviceId: String,
        @Valid @RequestBody envelope: ScreenTimeUsageEnvelope,
    ): Int {
        logParticipantAction("iOS Screen Time upload received", studyId, participantId)
        val randomDeviceId = RandomDeviceIdUtils.deriveRandomDeviceId(studyId, participantId, sourceRandomDeviceId)
        mobileUploadEnrollmentGate(studyId, participantId, randomDeviceId, "iOS Screen Time upload")

        return try {
            val count = guardedDeviceWrite(
                studyId, participantId, randomDeviceId, "iOS Screen Time upload", setOf(IosCollectionSource.SCREEN_TIME)) { ingest ->
                webhookService.withStoredSubmission(ingest, studyId, participantId, ParticipantDataType.IosScreenTime) {
                    if (ingest == null) screenTimeUsageUploadService.upload(studyId, participantId, randomDeviceId, envelope)
                    else screenTimeUsageUploadService.uploadModern(ingest, envelope)
                }
            }
            auditService.logWithContext {
                action(AuditEventType.SCREEN_TIME_UPLOAD)
                resourceType("ScreenTimeData")
                studyId(studyId)
                success(true)
                accessedPHI(true)
                phiFields(listOf("participantId", "screenTimeData"))
                additionalData(mapOf("participantId" to participantId, "recordCount" to count, "platform" to "ios",
                    "source" to IosCollectionSource.SCREEN_TIME.id))
            }
            count
        } catch (ex: Exception) {
            auditService.logWithContext {
                action(AuditEventType.SCREEN_TIME_UPLOAD)
                resourceType("ScreenTimeData")
                studyId(studyId)
                success(false)
                additionalData(mapOf("participantId" to participantId))
            }
            throw ex
        }
    }

    override fun uploadIosScreenStateV4(
        studyId: UUID, participantId: String, sourceRandomDeviceId: String, data: List<IosScreenStateEvent>,
        settingsVersion: Int?, decisionSeq: Long?,
    ): UploadReceipt = uploadIosSource(
        studyId, participantId, sourceRandomDeviceId, data, settingsVersion, decisionSeq, iosSourceUploadServices.screenState,
        16, StorageIngest::iosScreenStateEvent,
    )

    override fun uploadIosMotionActivityV4(
        studyId: UUID, participantId: String, sourceRandomDeviceId: String, data: List<IosMotionActivitySample>,
        settingsVersion: Int?, decisionSeq: Long?,
    ): UploadReceipt = uploadIosSource(
        studyId, participantId, sourceRandomDeviceId, data, settingsVersion, decisionSeq, iosSourceUploadServices.motionActivity,
        17, StorageIngest::iosMotionActivitySample,
    )

    override fun uploadIosPedometerV4(
        studyId: UUID, participantId: String, sourceRandomDeviceId: String, data: List<IosPedometerBin>,
        settingsVersion: Int?, decisionSeq: Long?,
    ): UploadReceipt = uploadIosSource(
        studyId, participantId, sourceRandomDeviceId, data, settingsVersion, decisionSeq, iosSourceUploadServices.pedometer,
        18, StorageIngest::iosPedometerBin,
    )

    override fun uploadIosBatteryV4(
        studyId: UUID, participantId: String, sourceRandomDeviceId: String, data: List<IosBatteryEvent>,
        settingsVersion: Int?, decisionSeq: Long?,
    ): UploadReceipt = uploadIosSource(
        studyId, participantId, sourceRandomDeviceId, data, settingsVersion, decisionSeq, iosSourceUploadServices.battery,
        19, { iosBatteryEvent(it) },
    )

    public fun uploadIosBatteryProtobufV4(
        studyId: UUID, participantId: String, sourceRandomDeviceId: String, body: ByteArray?,
        settingsVersion: Int?, decisionSeq: Long?,
    ): UploadReceipt {
        if ((settingsVersion ?: 0) <= 0 || (decisionSeq ?: 0L) <= 0L) {
            throw BatteryRequestRejected("UPLOAD_EVIDENCE_MISSING")
        }
        val batch = parseIosBattery(body ?: throw BatteryRequestRejected())
        return uploadIosSource(
            studyId, participantId, sourceRandomDeviceId, batch.events, settingsVersion, decisionSeq,
            iosSourceUploadServices.battery, 19, { storeBattery(batch) }, requireModern = true,
        )
    }

    override fun uploadIosNetworkPathV4(
        studyId: UUID, participantId: String, sourceRandomDeviceId: String, data: List<IosNetworkPathEvent>,
        settingsVersion: Int?, decisionSeq: Long?,
    ): UploadReceipt = uploadIosSource(
        studyId, participantId, sourceRandomDeviceId, data, settingsVersion, decisionSeq, iosSourceUploadServices.networkPath,
        20, StorageIngest::iosNetworkPathEvent,
    )

    override fun uploadIosSoundClassificationV4(
        studyId: UUID, participantId: String, sourceRandomDeviceId: String, data: List<IosSoundClassificationWindow>,
        settingsVersion: Int?, decisionSeq: Long?,
    ): UploadReceipt = uploadIosSource(
        studyId, participantId, sourceRandomDeviceId, data, settingsVersion, decisionSeq, iosSourceUploadServices.soundClassification,
        21, StorageIngest::iosSoundClassificationWindow,
    )

    override fun uploadIosUserIdentificationV4(
        studyId: UUID, participantId: String, sourceRandomDeviceId: String, data: List<IosUserIdentificationPrompt>,
        settingsVersion: Int?, decisionSeq: Long?,
    ): UploadReceipt = uploadIosSource(
        studyId, participantId, sourceRandomDeviceId, data, settingsVersion, decisionSeq, iosSourceUploadServices.userIdentification,
        22, StorageIngest::iosUserIdentificationPrompt,
    )

    /**
     * One iOS source's upload: consent is checked for that source alone, at the revision and decision sequence the
     * batch was captured under. Before the device has decided anything the upload is refused (403); a batch of a
     * source the participant declined or that was off at capture is answered discarded, so the phone drops it.
     */
    private fun <T : IosSourceRecord> uploadIosSource(
        studyId: UUID,
        participantId: String,
        sourceRandomDeviceId: String,
        data: List<T>,
        settingsVersion: Int?,
        decisionSeq: Long?,
        service: IosSourceUploadService<T>,
        family: Int,
        store: StorageIngest.(List<T>) -> Int,
        requireModern: Boolean = false,
    ): UploadReceipt {
        val source = service.table.source
        val operation = "${source.id} upload"
        logParticipantAction("iOS ${source.id} upload received", studyId, participantId)
        validateParticipantId(participantId)
        val realStudyId = studyService.requireStudyId(studyId)
        val randomDeviceId = RandomDeviceIdUtils.deriveRandomDeviceId(realStudyId, participantId, sourceRandomDeviceId)
        mobileUploadEnrollmentGate(realStudyId, participantId, randomDeviceId, operation, decisionSeq = decisionSeq)
        val ids = data.mapTo(linkedSetOf()) { it.recordId }
        requireUploadRow(ids.size == data.size) { "Duplicate ${source.id} record IDs" }
        // Battery rows are device state with no participant content, as on Android.
        val auditType = if (source == IosCollectionSource.BATTERY) AuditEventType.BATTERY_TELEMETRY_UPLOAD else AuditEventType.DATA_SUBMISSION
        return try {
            val receipt = collectionWriteOrReject(realStudyId, participantId, randomDeviceId, operation) {
                participantCollectionAcknowledgmentService.withCollectionUploadRecheck(
                    uploadRequest(realStudyId, participantId, randomDeviceId, settingsVersion, decisionSeq),
                    setOf(source), allowPartial = true,
                ) { authorization ->
                    val ingest = storageIngest(uploadRequest(realStudyId, participantId, randomDeviceId, settingsVersion, decisionSeq))
                    if (requireModern && ingest == null) throw ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE)
                    if (source !in authorization.acceptedSources) {
                        ingest?.receipt(family, data.size, 0, 0)
                        authorization.receipt(emptySet(), ids)
                    } else {
                        webhookService.withStoredSubmission(ingest, realStudyId, participantId, checkNotNull(source.exportType)) {
                            ingest?.store(data)?.also {
                                if (it > 0) ParticipantStatsMapstore(storageResolver.getPlatformStorage())
                                    .recordIosPingUsing(ingest.db, realStudyId, participantId)
                            } ?: service.upload(realStudyId, participantId, randomDeviceId, data)
                        }
                        val erased = ingest?.erasedBatteryIds.orEmpty()
                        UploadReceipt(ids - erased, erased, authorization.settingsVersion,
                            erased.map { DiscardedRow(it, "ERASED") })
                    }
                }
            }
            auditIosSourceUploaded(auditType, realStudyId, participantId, source, receipt)
            receipt
        } catch (ex: Exception) {
            auditService.logWithContext {
                action(auditType)
                resourceType("IosSourceData")
                studyId(realStudyId)
                success(false)
                additionalData(mapOf("participantId" to participantId, "source" to source.id))
            }
            throw ex
        }
    }

    private fun auditIosSourceUploaded(
        auditType: AuditEventType,
        realStudyId: UUID,
        participantId: String,
        source: IosCollectionSource,
        receipt: UploadReceipt,
    ) {
        auditService.logWithContext {
            action(auditType)
            resourceType("IosSourceData")
            studyId(realStudyId)
            success(true)
            accessedPHI(source != IosCollectionSource.BATTERY)
            additionalData(
                mapOf(
                    "participantId" to participantId,
                    "recordCount" to receipt.acceptedIds.size,
                    "discardedCount" to receipt.discardedIds.size,
                    "platform" to "ios",
                    "source" to source.id,
                )
            )
        }
    }

    @Timed
    override fun uploadBatteryTelemetryV4(
        @PathVariable(STUDY_ID) studyId: UUID,
        @PathVariable(PARTICIPANT_ID) participantId: String,
        sourceRandomDeviceId: String,
        @RequestBody @Size(max = MAX_UPLOAD_ROWS) data: List<@Valid BatterySample>,
        settingsVersion: Int?,
        decisionSeq: Long?,
    ): UploadReceipt {
        logParticipantAction("Battery telemetry upload received", studyId, participantId)
        validateParticipantId(participantId)
        // Legacy study ID resolution is needed as long as there are enrolled participants in legacy studies.
        val realStudyId = studyService.requireStudyId(studyId)
        val randomDeviceId = RandomDeviceIdUtils.deriveRandomDeviceId(realStudyId, participantId, sourceRandomDeviceId)

        mobileUploadEnrollmentGate(realStudyId, participantId, randomDeviceId, "battery telemetry upload", decisionSeq = decisionSeq)

        val ids = data.mapTo(linkedSetOf()) { sample ->
            runCatching { UUID.fromString(sample.id) }.getOrNull()
                ?: throw ResponseStatusException(HttpStatus.BAD_REQUEST, Messages.get("error.request.invalidParameters"))
        }
        requireUploadRow(ids.size == data.size) { "Duplicate battery sample IDs" }
        return try {
            val receipt = collectionWriteOrReject(realStudyId, participantId, randomDeviceId, "battery telemetry upload") {
                participantCollectionAcknowledgmentService.withCollectionUploadRecheck(
                    uploadRequest(realStudyId, participantId, randomDeviceId, settingsVersion, decisionSeq),
                    setOf(AndroidCollectionSource.BATTERY), allowPartial = true,
                ) { authorization ->
                    val ingest = storageIngest(uploadRequest(realStudyId, participantId, randomDeviceId, settingsVersion, decisionSeq))
                    if (AndroidCollectionSource.BATTERY !in authorization.acceptedSources) {
                        ingest?.receipt(5, data.size, 0, 0)
                        authorization.receipt(emptySet(), ids)
                    } else {
                        webhookService.withStoredSubmission(ingest, realStudyId, participantId, ParticipantDataType.AndroidBattery) {
                            ingest?.batterySample(data)?.also {
                                if (it > 0) ParticipantStatsMapstore(storageResolver.getPlatformStorage())
                                    .recordAndroidUploadUsing(ingest.db, realStudyId, participantId)
                            } ?: batteryTelemetryUploadService.uploadWithExactReceipt(realStudyId, participantId, randomDeviceId, data)
                        }
                        UploadReceipt(ids, emptySet(), authorization.settingsVersion)
                    }
                }
            }
            auditService.logWithContext {
                action(AuditEventType.BATTERY_TELEMETRY_UPLOAD)
                resourceType("BatteryTelemetry")
                studyId(realStudyId)
                success(true)
                // Battery telemetry is DEVICE_STATE_METADATA-class data — no participant
                // content (see BatterySample doc) — so accessedPHI is intentionally false.
                additionalData(
                    mapOf(
                        "participantId" to participantId,
                        "recordCount" to receipt.acceptedIds.size,
                        "discardedCount" to receipt.discardedIds.size,
                        "platform" to "android"
                    )
                )
            }
            receipt
        } catch (ex: Exception) {
            auditService.logWithContext {
                action(AuditEventType.BATTERY_TELEMETRY_UPLOAD)
                resourceType("BatteryTelemetry")
                studyId(realStudyId)
                success(false)
                additionalData(mapOf("participantId" to participantId))
            }
            throw ex
        }
    }

    override fun uploadInteractionEventsV4(
        @PathVariable(STUDY_ID) studyId: UUID,
        @PathVariable(PARTICIPANT_ID) participantId: String,
        sourceRandomDeviceId: String,
        @RequestBody @Size(max = MAX_UPLOAD_ROWS) data: List<@Valid AndroidInteractionEvent>,
    ): Int {
        logParticipantAction("Interaction events upload received", studyId, participantId)
        validateParticipantId(participantId)
        // Legacy study ID resolution is needed as long as there are enrolled participants in legacy studies.
        val realStudyId = studyService.requireStudyId(studyId)
        val randomDeviceId = RandomDeviceIdUtils.deriveRandomDeviceId(realStudyId, participantId, sourceRandomDeviceId)

        mobileUploadEnrollmentGate(realStudyId, participantId, randomDeviceId, "interaction events upload")

        return try {
            val count = guardedDeviceWrite(realStudyId, participantId, randomDeviceId, "interaction events upload", setOf(
                AndroidCollectionSource.ACCESSIBILITY_INTERACTION)) { ingest ->
                webhookService.withStoredSubmission(ingest, realStudyId, participantId, ParticipantDataType.AndroidAccessibilityInteraction) {
                    ingest?.androidInteractionEvent(interactionEventsUploadService.permittedEvents(ingest.db, realStudyId, data))
                        ?: interactionEventsUploadService.upload(realStudyId, participantId, data)
                }
            }
            auditService.logWithContext {
                action(AuditEventType.INTERACTION_EVENTS_UPLOAD)
                resourceType("InteractionEvents")
                studyId(realStudyId)
                success(true)
                // Interaction events are INTERACTION_METADATA-class data — content-free by
                // construction (see AndroidInteractionEvent doc) — so accessedPHI stays false.
                additionalData(
                    mapOf(
                        "participantId" to participantId,
                        "recordCount" to count,
                        "platform" to "android"
                    )
                )
            }
            count
        } catch (ex: Exception) {
            auditService.logWithContext {
                action(AuditEventType.INTERACTION_EVENTS_UPLOAD)
                resourceType("InteractionEvents")
                studyId(realStudyId)
                success(false)
                additionalData(mapOf("participantId" to participantId))
            }
            throw ex
        }
    }

    /**
     * Persists app-audio-activity samples uploaded by the Android `audio_activity` module.
     * The logic method; the v4 HTTP path is mapped by [StudyV4Controller] (mirroring the
     * collection-ack / interaction split), so this method carries no Spring `@PostMapping`.
     * Gated on enrollment + known datasource like the other android writes.
     */
    public fun uploadAudioActivity(
        studyId: UUID,
        participantId: String,
        sourceRandomDeviceId: String,
        data: List<AndroidAudioActivityEvent>,
    ): Int {
        logParticipantAction("Audio activity upload received", studyId, participantId)
        validateParticipantId(participantId)
        // Legacy study ID resolution is needed as long as there are enrolled participants in legacy studies.
        val realStudyId = studyService.requireStudyId(studyId)
        val randomDeviceId = RandomDeviceIdUtils.deriveRandomDeviceId(realStudyId, participantId, sourceRandomDeviceId)

        mobileUploadEnrollmentGate(realStudyId, participantId, randomDeviceId, "audio activity upload")

        return try {
            val count = guardedDeviceWrite(
                realStudyId, participantId, randomDeviceId, "audio activity upload", setOf(AndroidCollectionSource.AUDIO_ACTIVITY)) { ingest ->
                webhookService.withStoredSubmission(ingest, realStudyId, participantId, ParticipantDataType.AndroidAudioActivity) {
                    ingest?.androidAudioActivityEvent(data)
                        ?: appAudioActivityUploadService.upload(realStudyId, participantId, data)
                }
            }
            auditService.logWithContext {
                action(AuditEventType.DATA_SUBMISSION)
                resourceType("AudioActivity")
                studyId(realStudyId)
                success(true)
                // Audio activity is BEHAVIORAL_METADATA-class data — mic-free by construction
                // (see AndroidAudioActivityEvent doc) — so accessedPHI stays false.
                additionalData(
                    mapOf(
                        "participantId" to participantId,
                        "recordCount" to count,
                        "platform" to "android",
                        "source" to AndroidCollectionSource.AUDIO_ACTIVITY.id
                    )
                )
            }
            count
        } catch (ex: Exception) {
            auditService.logWithContext {
                action(AuditEventType.DATA_SUBMISSION)
                resourceType("AudioActivity")
                studyId(realStudyId)
                success(false)
                additionalData(mapOf("participantId" to participantId, "source" to AndroidCollectionSource.AUDIO_ACTIVITY.id))
            }
            throw ex
        }
    }

    /**
     * Persists media-metadata samples uploaded by the Android `audio_content` module.
     * The logic method; the v4 HTTP path is mapped by [StudyV4Controller] (mirroring the
     * collection-ack / interaction split), so this method carries no Spring `@PostMapping`.
     * Gated on enrollment + known datasource like the other android writes.
     */
    public fun uploadAudioContent(
        studyId: UUID,
        participantId: String,
        sourceRandomDeviceId: String,
        data: List<AndroidAudioContentEvent>,
    ): Int {
        logParticipantAction("Audio content upload received", studyId, participantId)
        validateParticipantId(participantId)
        // Legacy study ID resolution is needed as long as there are enrolled participants in legacy studies.
        val realStudyId = studyService.requireStudyId(studyId)
        val randomDeviceId = RandomDeviceIdUtils.deriveRandomDeviceId(realStudyId, participantId, sourceRandomDeviceId)

        mobileUploadEnrollmentGate(realStudyId, participantId, randomDeviceId, "audio content upload")

        return try {
            val count = guardedDeviceWrite(
                realStudyId, participantId, randomDeviceId, "audio content upload", setOf(AndroidCollectionSource.AUDIO_CONTENT)) { ingest ->
                webhookService.withStoredSubmission(ingest, realStudyId, participantId, ParticipantDataType.AndroidAudioContent) {
                    ingest?.androidAudioContentEvent(data)
                        ?: appAudioContentUploadService.upload(realStudyId, participantId, data)
                }
            }
            auditService.logWithContext {
                action(AuditEventType.DATA_SUBMISSION)
                resourceType("AudioContent")
                studyId(realStudyId)
                success(true)
                // Audio content is MEDIA_CONTENT-class data — it can carry a track/episode
                // title (see AndroidAudioContentEvent doc), so accessedPHI is set true.
                accessedPHI(true)
                additionalData(
                    mapOf(
                        "participantId" to participantId,
                        "recordCount" to count,
                        "platform" to "android",
                        "source" to AndroidCollectionSource.AUDIO_CONTENT.id
                    )
                )
            }
            count
        } catch (ex: Exception) {
            auditService.logWithContext {
                action(AuditEventType.DATA_SUBMISSION)
                resourceType("AudioContent")
                studyId(realStudyId)
                success(false)
                additionalData(mapOf("participantId" to participantId, "source" to AndroidCollectionSource.AUDIO_CONTENT.id))
            }
            throw ex
        }
    }

    /**
     * Persists notification-activity samples uploaded by the Android `notification_activity`
     * module. The logic method; the v4 HTTP path is mapped by [StudyV4Controller] (mirroring
     * the collection-ack / interaction split), so this method carries no Spring `@PostMapping`.
     * Gated on enrollment + known datasource like the other android writes.
     */
    public fun uploadNotificationActivity(
        studyId: UUID,
        participantId: String,
        sourceRandomDeviceId: String,
        data: List<AndroidNotificationActivityEvent>,
    ): Int {
        logParticipantAction("Notification activity upload received", studyId, participantId)
        validateParticipantId(participantId)
        // Legacy study ID resolution is needed as long as there are enrolled participants in legacy studies.
        val realStudyId = studyService.requireStudyId(studyId)
        val randomDeviceId = RandomDeviceIdUtils.deriveRandomDeviceId(realStudyId, participantId, sourceRandomDeviceId)

        mobileUploadEnrollmentGate(realStudyId, participantId, randomDeviceId, "notification activity upload")

        return try {
            val count = guardedDeviceWrite(realStudyId, participantId, randomDeviceId, "notification activity upload", setOf(
                AndroidCollectionSource.NOTIFICATION_ACTIVITY)) { ingest ->
                webhookService.withStoredSubmission(ingest, realStudyId, participantId, ParticipantDataType.AndroidNotificationActivity) {
                    ingest?.androidNotificationActivityEvent(data)
                        ?: notificationActivityUploadService.upload(realStudyId, participantId, data)
                }
            }
            auditService.logWithContext {
                action(AuditEventType.DATA_SUBMISSION)
                resourceType("NotificationActivity")
                studyId(realStudyId)
                success(true)
                // Notification activity is BEHAVIORAL_METADATA-class data — content-free by
                // construction (see AndroidNotificationActivityEvent doc) — so accessedPHI stays false.
                additionalData(
                    mapOf(
                        "participantId" to participantId,
                        "recordCount" to count,
                        "platform" to "android",
                        "source" to AndroidCollectionSource.NOTIFICATION_ACTIVITY.id
                    )
                )
            }
            count
        } catch (ex: Exception) {
            auditService.logWithContext {
                action(AuditEventType.DATA_SUBMISSION)
                resourceType("NotificationActivity")
                studyId(realStudyId)
                success(false)
                additionalData(mapOf("participantId" to participantId, "source" to AndroidCollectionSource.NOTIFICATION_ACTIVITY.id))
            }
            throw ex
        }
    }

    /**
     * Ingests a batch of [AndroidSleepEvent] sleep samples (the `sleep` collection module).
     * The v4 HTTP path is mapped by [StudyV4Controller]; this is the logic method. Gated on
     * enrollment + known datasource like the other android writes, idempotent on the server
     * via the sleep_events PK. HEALTH_METRICS-class but content-free/mic-free by construction.
     */
    public fun uploadSleepEvents(
        studyId: UUID,
        participantId: String,
        sourceRandomDeviceId: String,
        data: List<AndroidSleepEvent>,
    ): Int {
        logParticipantAction("Sleep events upload received", studyId, participantId)
        validateParticipantId(participantId)
        val realStudyId = studyService.requireStudyId(studyId)
        val randomDeviceId = RandomDeviceIdUtils.deriveRandomDeviceId(realStudyId, participantId, sourceRandomDeviceId)

        mobileUploadEnrollmentGate(realStudyId, participantId, randomDeviceId, "sleep events upload")

        return try {
            val count = guardedDeviceWrite(
                realStudyId, participantId, randomDeviceId, "sleep events upload", setOf(AndroidCollectionSource.SLEEP_SEGMENTS)) { ingest ->
                webhookService.withStoredSubmission(ingest, realStudyId, participantId, ParticipantDataType.AndroidSleepSegments) {
                    ingest?.androidSleepEvent(data)
                        ?: sleepEventsUploadService.upload(realStudyId, participantId, data)
                }
            }
            auditService.logWithContext {
                action(AuditEventType.DATA_SUBMISSION)
                resourceType("SleepEvents")
                studyId(realStudyId)
                success(true)
                additionalData(mapOf("participantId" to participantId, "recordCount" to count, "platform" to "android",
                    "source" to AndroidCollectionSource.SLEEP_SEGMENTS.id))
            }
            count
        } catch (ex: Exception) {
            auditService.logWithContext {
                action(AuditEventType.DATA_SUBMISSION)
                resourceType("SleepEvents")
                studyId(realStudyId)
                success(false)
                additionalData(mapOf("participantId" to participantId, "source" to AndroidCollectionSource.SLEEP_SEGMENTS.id))
            }
            throw ex
        }
    }

    /**
     * Ingests a batch of [AndroidActivityRecognitionEvent] samples (`activity_recognition`).
     * BEHAVIORAL_METADATA-class, content-free (label + confidence only).
     */
    public fun uploadActivityRecognitionEvents(
        studyId: UUID,
        participantId: String,
        sourceRandomDeviceId: String,
        data: List<AndroidActivityRecognitionEvent>,
    ): Int {
        logParticipantAction("Activity recognition events upload received", studyId, participantId)
        validateParticipantId(participantId)
        val realStudyId = studyService.requireStudyId(studyId)
        val randomDeviceId = RandomDeviceIdUtils.deriveRandomDeviceId(realStudyId, participantId, sourceRandomDeviceId)

        mobileUploadEnrollmentGate(realStudyId, participantId, randomDeviceId, "activity recognition events upload")

        return try {
            val count = guardedDeviceWrite(realStudyId, participantId, randomDeviceId, "activity recognition events upload", setOf(
                AndroidCollectionSource.ACTIVITY_RECOGNITION)) { ingest ->
                webhookService.withStoredSubmission(ingest, realStudyId, participantId, ParticipantDataType.AndroidActivityRecognition) {
                    ingest?.androidActivityRecognitionEvent(data)
                        ?: activityRecognitionEventsUploadService.upload(realStudyId, participantId, data)
                }
            }
            auditService.logWithContext {
                action(AuditEventType.DATA_SUBMISSION)
                resourceType("ActivityRecognitionEvents")
                studyId(realStudyId)
                success(true)
                additionalData(mapOf(
                    "participantId" to participantId, "recordCount" to count,
                    "platform" to "android", "source" to AndroidCollectionSource.ACTIVITY_RECOGNITION.id
                ))
            }
            count
        } catch (ex: Exception) {
            auditService.logWithContext {
                action(AuditEventType.DATA_SUBMISSION)
                resourceType("ActivityRecognitionEvents")
                studyId(realStudyId)
                success(false)
                additionalData(mapOf("participantId" to participantId, "source" to AndroidCollectionSource.ACTIVITY_RECOGNITION.id))
            }
            throw ex
        }
    }

    /**
     * Ingests a batch of [AndroidHealthMetricEvent] records (`health_connect`). HEALTH_METRICS-class.
     */
    public fun uploadHealthMetrics(
        studyId: UUID,
        participantId: String,
        sourceRandomDeviceId: String,
        data: List<AndroidHealthMetricEvent>,
    ): Int {
        logParticipantAction("Health metrics upload received", studyId, participantId)
        validateParticipantId(participantId)
        val realStudyId = studyService.requireStudyId(studyId)
        val randomDeviceId = RandomDeviceIdUtils.deriveRandomDeviceId(realStudyId, participantId, sourceRandomDeviceId)

        mobileUploadEnrollmentGate(realStudyId, participantId, randomDeviceId, "health metrics upload")

        return try {
            val count = collectionWriteOrReject(realStudyId, participantId, randomDeviceId, "health metrics upload") {
                participantCollectionAcknowledgmentService.withHealthUploadRecheck(
                    uploadRequest(realStudyId, participantId, randomDeviceId),
                ) { scope ->
                    val ingest = storageIngest(uploadRequest(realStudyId, participantId, randomDeviceId))
                    webhookService.withStoredSubmission(ingest, realStudyId, participantId, ParticipantDataType.AndroidHealthConnect) {
                        ingest?.let {
                            scope.requirePermitted(data)
                            it.androidHealthMetricEvent(data)
                        } ?: healthMetricsUploadService.upload(scope, data)
                    }
                }
            }
            auditService.logWithContext {
                action(AuditEventType.DATA_SUBMISSION)
                resourceType("HealthMetrics")
                studyId(realStudyId)
                success(true)
                additionalData(mapOf("participantId" to participantId, "recordCount" to count, "platform" to "android",
                    "source" to AndroidCollectionSource.HEALTH_CONNECT.id))
            }
            count
        } catch (ex: Exception) {
            auditService.logWithContext {
                action(AuditEventType.DATA_SUBMISSION)
                resourceType("HealthMetrics")
                studyId(realStudyId)
                success(false)
                additionalData(mapOf("participantId" to participantId, "source" to AndroidCollectionSource.HEALTH_CONNECT.id))
            }
            throw ex
        }
    }

    /**
     * Ingests a batch of [AndroidConnectivityStateEvent] samples (`connectivity_state`).
     * DEVICE_STATE_METADATA-class; transport + flags only, no SSID/BSSID/IP/cell id.
     */
    public fun uploadConnectivityStateEvents(
        studyId: UUID,
        participantId: String,
        sourceRandomDeviceId: String,
        data: List<AndroidConnectivityStateEvent>,
    ): Int {
        logParticipantAction("Connectivity state events upload received", studyId, participantId)
        validateParticipantId(participantId)
        val realStudyId = studyService.requireStudyId(studyId)
        val randomDeviceId = RandomDeviceIdUtils.deriveRandomDeviceId(realStudyId, participantId, sourceRandomDeviceId)

        mobileUploadEnrollmentGate(realStudyId, participantId, randomDeviceId, "connectivity state events upload")

        return try {
            val count = guardedDeviceWrite(realStudyId, participantId, randomDeviceId, "connectivity state events upload", setOf(
                AndroidCollectionSource.CONNECTIVITY)) { ingest ->
                webhookService.withStoredSubmission(ingest, realStudyId, participantId, ParticipantDataType.AndroidConnectionStatus) {
                    ingest?.androidConnectivityStateEvent(data)
                        ?: connectivityStateEventsUploadService.upload(realStudyId, participantId, data)
                }
            }
            auditService.logWithContext {
                action(AuditEventType.DATA_SUBMISSION)
                resourceType("ConnectivityStateEvents")
                studyId(realStudyId)
                success(true)
                additionalData(mapOf(
                    "participantId" to participantId, "recordCount" to count,
                    "platform" to "android", "source" to AndroidCollectionSource.CONNECTIVITY.id
                ))
            }
            count
        } catch (ex: Exception) {
            auditService.logWithContext {
                action(AuditEventType.DATA_SUBMISSION)
                resourceType("ConnectivityStateEvents")
                studyId(realStudyId)
                success(false)
                additionalData(mapOf("participantId" to participantId, "source" to AndroidCollectionSource.CONNECTIVITY.id))
            }
            throw ex
        }
    }

    /**
     * Ingests a batch of [AndroidAppNetworkUsageEvent] samples (`app_network_usage`).
     * BEHAVIORAL_METADATA-class; per-app byte counts only, no payload/destination visibility.
     */
    public fun uploadAppNetworkUsage(
        studyId: UUID,
        participantId: String,
        sourceRandomDeviceId: String,
        data: List<AndroidAppNetworkUsageEvent>,
    ): Int {
        logParticipantAction("App network usage upload received", studyId, participantId)
        validateParticipantId(participantId)
        val realStudyId = studyService.requireStudyId(studyId)
        val randomDeviceId = RandomDeviceIdUtils.deriveRandomDeviceId(realStudyId, participantId, sourceRandomDeviceId)

        mobileUploadEnrollmentGate(realStudyId, participantId, randomDeviceId, "app network usage upload")

        return try {
            val count = guardedDeviceWrite(realStudyId, participantId, randomDeviceId, "app network usage upload", setOf(
                AndroidCollectionSource.APP_NETWORK_USAGE)) { ingest ->
                webhookService.withStoredSubmission(ingest, realStudyId, participantId, ParticipantDataType.AndroidAppNetworkUsage) {
                    ingest?.androidAppNetworkUsageEvent(data)
                        ?: appNetworkUsageUploadService.upload(realStudyId, participantId, data)
                }
            }
            auditService.logWithContext {
                action(AuditEventType.DATA_SUBMISSION)
                resourceType("AppNetworkUsage")
                studyId(realStudyId)
                success(true)
                additionalData(mapOf(
                    "participantId" to participantId, "recordCount" to count,
                    "platform" to "android", "source" to AndroidCollectionSource.APP_NETWORK_USAGE.id
                ))
            }
            count
        } catch (ex: Exception) {
            auditService.logWithContext {
                action(AuditEventType.DATA_SUBMISSION)
                resourceType("AppNetworkUsage")
                studyId(realStudyId)
                success(false)
                additionalData(mapOf("participantId" to participantId, "source" to AndroidCollectionSource.APP_NETWORK_USAGE.id))
            }
            throw ex
        }
    }

    /**
     * Ingests a batch of [AndroidDeviceSettingsEvent] snapshots (`device_settings`).
     * DEVICE_STATE_METADATA-class; content-free/identity-free device toggle snapshot.
     */
    public fun uploadDeviceSettings(
        studyId: UUID,
        participantId: String,
        sourceRandomDeviceId: String,
        data: List<AndroidDeviceSettingsEvent>,
    ): Int {
        logParticipantAction("Device settings upload received", studyId, participantId)
        validateParticipantId(participantId)
        val realStudyId = studyService.requireStudyId(studyId)
        val randomDeviceId = RandomDeviceIdUtils.deriveRandomDeviceId(realStudyId, participantId, sourceRandomDeviceId)

        mobileUploadEnrollmentGate(realStudyId, participantId, randomDeviceId, "device settings upload")

        return try {
            val count = guardedDeviceWrite(
                realStudyId, participantId, randomDeviceId, "device settings upload", setOf(AndroidCollectionSource.DEVICE_SETTINGS)) { ingest ->
                webhookService.withStoredSubmission(ingest, realStudyId, participantId, ParticipantDataType.AndroidSettingsHistory) {
                    ingest?.androidDeviceSettingsEvent(data)
                        ?: deviceSettingsUploadService.upload(realStudyId, participantId, data)
                }
            }
            auditService.logWithContext {
                action(AuditEventType.DATA_SUBMISSION)
                resourceType("DeviceSettings")
                studyId(realStudyId)
                success(true)
                additionalData(mapOf(
                    "participantId" to participantId, "recordCount" to count,
                    "platform" to "android", "source" to AndroidCollectionSource.DEVICE_SETTINGS.id
                ))
            }
            count
        } catch (ex: Exception) {
            auditService.logWithContext {
                action(AuditEventType.DATA_SUBMISSION)
                resourceType("DeviceSettings")
                studyId(realStudyId)
                success(false)
                additionalData(mapOf("participantId" to participantId, "source" to AndroidCollectionSource.DEVICE_SETTINGS.id))
            }
            throw ex
        }
    }

    private val systemEventsUploads = AndroidSystemEventsUploadService()
    private val inAppSectionsUploads = AndroidInAppSectionsUploadService()
    private val sharedDeviceUseUploads = AndroidSharedDeviceUseUploadService()
    private val notificationsUploads = AndroidNotificationsUploadService()

    /** System Events (`android_device_lifecycle`): usage-log types 15-18, 26-29 and Chronicle's own system rows. */
    public fun uploadSystemEvents(
        studyId: UUID, participantId: String, sourceRandomDeviceId: String, data: List<AndroidSystemEvent>,
    ): Int = androidTypeUpload(
        studyId, participantId, sourceRandomDeviceId, AndroidTypeUpload(
            "system events upload", "SystemEvents",
            AndroidCollectionSource.DEVICE_LIFECYCLE, ParticipantDataType.AndroidSystemEvents,
        ),
    ) { ingest -> systemEventsUploads.upload(ingest, data) }

    /** In-App Sections (`android_usage_events_activity_class`): the section name of App Usage rows 1, 2 and 23. */
    public fun uploadInAppSections(
        studyId: UUID, participantId: String, sourceRandomDeviceId: String, data: List<AndroidInAppSection>,
    ): Int = androidTypeUpload(
        studyId, participantId, sourceRandomDeviceId, AndroidTypeUpload(
            "in-app sections upload", "InAppSections",
            AndroidCollectionSource.USAGE_EVENTS_ACTIVITY_CLASS, ParticipantDataType.AndroidInAppSections,
        ),
    ) { ingest -> inAppSectionsUploads.upload(ingest, data) }

    /** Shared Device Use (`android_user_identification`): answered prompts with the span each labels. */
    public fun uploadSharedDeviceUse(
        studyId: UUID, participantId: String, sourceRandomDeviceId: String, data: List<AndroidSharedDeviceUseAnswer>,
    ): Int = androidTypeUpload(
        studyId, participantId, sourceRandomDeviceId, AndroidTypeUpload(
            "shared device use upload", "SharedDeviceUse",
            AndroidCollectionSource.USER_IDENTIFICATION, ParticipantDataType.AndroidSharedDeviceUse,
        ),
    ) { ingest -> sharedDeviceUseUploads.upload(ingest, data) }

    /** Notifications (`android_notifications`): usage-log types 10 and 12. */
    public fun uploadNotifications(
        studyId: UUID, participantId: String, sourceRandomDeviceId: String, data: List<AndroidNotificationEntry>,
    ): Int = androidTypeUpload(
        studyId, participantId, sourceRandomDeviceId, AndroidTypeUpload(
            "notifications upload", "Notifications",
            AndroidCollectionSource.NOTIFICATIONS, ParticipantDataType.AndroidNotifications,
        ),
    ) { ingest -> notificationsUploads.upload(ingest, data) }

    /** What one Android data type's upload is called in logs and audit rows, and the source and type it stores. */
    private class AndroidTypeUpload(
        val operation: String,
        val resource: String,
        val source: AndroidCollectionSource,
        val dataType: ParticipantDataType,
    )

    private fun androidTypeUpload(
        studyId: UUID,
        participantId: String,
        sourceRandomDeviceId: String,
        upload: AndroidTypeUpload,
        write: (StorageIngest?) -> Int,
    ): Int {
        val operation = upload.operation
        val resource = upload.resource
        val source = upload.source
        val dataType = upload.dataType
        logParticipantAction("Android $operation received", studyId, participantId)
        validateParticipantId(participantId)
        val realStudyId = studyService.requireStudyId(studyId)
        val randomDeviceId = RandomDeviceIdUtils.deriveRandomDeviceId(realStudyId, participantId, sourceRandomDeviceId)
        mobileUploadEnrollmentGate(realStudyId, participantId, randomDeviceId, operation)
        return try {
            val count = guardedDeviceWrite(realStudyId, participantId, randomDeviceId, operation, setOf(source)) { ingest ->
                webhookService.withStoredSubmission(ingest, realStudyId, participantId, dataType) { write(ingest) }
            }
            auditService.logWithContext {
                action(AuditEventType.DATA_SUBMISSION)
                resourceType(resource)
                studyId(realStudyId)
                success(true)
                additionalData(mapOf(
                    "participantId" to participantId, "recordCount" to count, "platform" to "android", "source" to source.id,
                ))
            }
            count
        } catch (ex: Exception) {
            auditService.logWithContext {
                action(AuditEventType.DATA_SUBMISSION)
                resourceType(resource)
                studyId(realStudyId)
                success(false)
                additionalData(mapOf("participantId" to participantId, "source" to source.id))
            }
            throw ex
        }
    }

    /** The participant changed their answer to whether anyone else uses the phone; kept with its time. */
    public fun recordDeviceSharing(studyId: UUID, participantId: String, sourceRandomDeviceId: String, answer: DeviceSharingAnswer) {
        participantHistoryWrite(studyId, participantId, sourceRandomDeviceId, "device sharing answer") { history, realStudyId, randomDeviceId ->
            history.recordDeviceSharing(realStudyId, participantId, randomDeviceId, answer)
        }
    }

    /** The participant answered the silence form, which the app shows only while the study's SilenceForm is on. */
    public fun recordSilenceForm(studyId: UUID, participantId: String, sourceRandomDeviceId: String, answer: SilenceFormAnswer) {
        participantHistoryWrite(studyId, participantId, sourceRandomDeviceId, "silence form answer") { history, realStudyId, randomDeviceId ->
            val setting = studyService.getStudySettings(realStudyId)[StudySettingType.SilenceForm] as? SilenceFormSetting
            requireSilenceFormEnabled(setting)
            history.recordSilenceForm(realStudyId, participantId, randomDeviceId, answer)
        }
    }

    private fun participantHistoryWrite(
        studyId: UUID,
        participantId: String,
        sourceRandomDeviceId: String,
        operation: String,
        write: (ParticipantHistoryRepository, UUID, UUID) -> Unit,
    ) {
        logParticipantAction("Participant $operation received", studyId, participantId)
        validateParticipantId(participantId)
        val realStudyId = studyService.requireStudyId(studyId)
        val randomDeviceId = RandomDeviceIdUtils.deriveRandomDeviceId(realStudyId, participantId, sourceRandomDeviceId)
        mobileUploadEnrollmentGate(realStudyId, participantId, randomDeviceId, operation)
        guardedDeviceWrite(realStudyId, participantId, randomDeviceId, operation, emptySet()) { ingest ->
            val modern = ingest ?: throw ResponseStatusException(
                HttpStatus.NOT_IMPLEMENTED,
                Messages.format("error.server.storageLayoutRequired", "participant_history"),
            )
            write(ParticipantHistoryRepository(modern.db), realStudyId, randomDeviceId)
        }
        auditService.logWithContext {
            action(AuditEventType.DATA_SUBMISSION)
            resourceType("ParticipantHistory")
            studyId(realStudyId)
            success(true)
            additionalData(mapOf("participantId" to participantId, "operation" to operation))
        }
    }

    /** Stores bounded, redacted diagnostic occurrences; the receipt names exactly the stored and the refused events. */
    public fun uploadDiagnostics(
        studyId: UUID,
        participantId: String,
        sourceRandomDeviceId: String,
        data: List<AndroidUploadDiagnosticEvent>,
    ): UploadReceipt {
        logParticipantAction("Upload diagnostics received", studyId, participantId)
        validateParticipantId(participantId)
        val realStudyId = studyService.requireStudyId(studyId)
        val randomDeviceId = RandomDeviceIdUtils.deriveRandomDeviceId(realStudyId, participantId, sourceRandomDeviceId)
        mobileUploadEnrollmentGate(realStudyId, participantId, randomDeviceId, "upload diagnostics")

        return guardedDeviceWrite(
            realStudyId, participantId, randomDeviceId, "upload diagnostics", setOf(AndroidCollectionSource.UPLOAD_DIAGNOSTICS),
        ) {
            if (it == null) uploadDiagnosticsUploadService.upload(realStudyId, participantId, randomDeviceId, data)
            else uploadDiagnosticsUploadService.uploadModern(it, data)
        }
    }

    public fun uploadAndroidReleaseDiagnostics(
        studyId: UUID, participantId: String, sourceRandomDeviceId: String, data: AndroidReleaseDiagnostics,
    ): UploadReceipt = guardedDiagnostics(studyId, participantId, sourceRandomDeviceId, CollectionPlatform.android) {
        uploadDiagnosticsUploadService.uploadAndroidRelease(it, data)
    }

    public fun uploadIosDiagnostics(
        studyId: UUID, participantId: String, sourceRandomDeviceId: String, data: IosUploadDiagnostics,
    ): UploadReceipt = guardedDiagnostics(studyId, participantId, sourceRandomDeviceId, CollectionPlatform.ios) {
        uploadDiagnosticsUploadService.uploadIos(it, data)
    }

    private fun guardedDiagnostics(
        studyId: UUID, participantId: String, sourceRandomDeviceId: String, platform: CollectionPlatform,
        write: (StorageIngest) -> UploadReceipt,
    ): UploadReceipt {
        validateParticipantId(participantId)
        val study = studyService.requireStudyId(studyId)
        val device = RandomDeviceIdUtils.deriveRandomDeviceId(study, participantId, sourceRandomDeviceId)
        requireAcknowledgmentApiKey(study, participantId, device)
        val operation = "$platform diagnostics"
        mobileUploadEnrollmentGate(study, participantId, device, operation)
        // Chronicle Diagnostics is a study setting on both phones. Both writers verify the enrolled platform under the device lock.
        val sources = if (platform == CollectionPlatform.android) setOf(AndroidCollectionSource.UPLOAD_DIAGNOSTICS)
        else setOf(IosCollectionSource.CHRONICLE_DIAGNOSTICS)
        return guardedDeviceWrite(study, participantId, device, operation, sources, allowQueuedCaptures = false) {
            write(it ?: throw ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE))
        }
    }

    /** Restore one original decision under the same enrollment checks as the acknowledgment endpoint. */
    internal fun restoreCollectionDecision(
        studyId: UUID,
        participantId: String,
        sourceRandomDeviceId: String,
        platform: CollectionPlatform,
        proof: DecisionRestore,
    ): DecisionReply {
        validateParticipantId(participantId)
        val realStudyId = studyService.requireStudyId(studyId)
        val device = RandomDeviceIdUtils.deriveRandomDeviceId(realStudyId, participantId, sourceRandomDeviceId)
        val key = requireAcknowledgmentApiKey(realStudyId, participantId, device)
        mobileUploadEnrollmentGate(realStudyId, participantId, device, "decision recovery", allowCollectionHaltResolution = true)
        val request = CollectionUploadRequest(realStudyId, participantId, device,
            uploadSettingsVersion(proof.settingsVersion), uploadDecisionSeq(proof.decisionSeq), key.keyId)
        var restored = false
        try {
            val result = participantCollectionAcknowledgmentService.restoreDecision(request, proof.receipt, platform)
            val entry = result.entry
            restored = true
            return DecisionReply("Restored collection acknowledgment ${entry.id}", entry.settingsVersion, entry.decisionSeq,
                retryReceiptSha256 = result.retryReceiptSha256)
        } finally {
            auditService.logWithContext {
                action(AuditEventType.COLLECTION_ACKNOWLEDGMENT)
                resourceType("CollectionAcknowledgmentRecovery")
                studyId(realStudyId)
                success(restored)
                additionalData(mapOf("participantId" to participantId, "platform" to platform.name))
            }
        }
    }

    /** Records an Android phone's consent decision snapshot; the v4 path is mapped by [StudyV4Controller]. */
    override fun reportCollectionAcknowledgmentV4(
        studyId: UUID,
        participantId: String,
        sourceRandomDeviceId: String,
        acknowledgment: AndroidCollectionAcknowledgment,
    ): OK = OK(recordCollectionAcknowledgment(studyId, participantId, sourceRandomDeviceId, acknowledgment).msg)

    /** Records an iPhone's consent decision snapshot; the v4 path is mapped by [StudyV4Controller]. */
    override fun reportCollectionAcknowledgmentIosV4(
        studyId: UUID,
        participantId: String,
        sourceRandomDeviceId: String,
        acknowledgment: IosCollectionAcknowledgment,
    ): OK = OK(recordCollectionAcknowledgment(studyId, participantId, sourceRandomDeviceId, acknowledgment).msg)

    /**
     * Records a participant's on-device decisions on the sources of the device's platform. Gated on enrollment and a
     * known datasource like every device write; the `X-Api-Key` device auth is enforced by the mobile API filter. The
     * trail is append-only and the server stamps its own receipt time; the body's `acknowledgedAt` is advisory. An
     * acknowledgment of the other platform than the enrolled device's is refused.
     */
    internal fun recordCollectionAcknowledgment(
        studyId: UUID,
        participantId: String,
        sourceRandomDeviceId: String,
        acknowledgment: PlatformCollectionAcknowledgment,
        receiptRequested: Boolean = false,
    ): DecisionReply {
        validateParticipantId(participantId)
        val realStudyId = studyService.requireStudyId(studyId)
        val randomDeviceId = RandomDeviceIdUtils.deriveRandomDeviceId(realStudyId, participantId, sourceRandomDeviceId)

        mobileUploadEnrollmentGate(
            realStudyId,
            participantId,
            randomDeviceId,
            "collection acknowledgment",
            allowCollectionHaltResolution = true,
        )
        val mobileKey = requireAcknowledgmentApiKey(realStudyId, participantId, randomDeviceId)

        return try {
            val signed = if (receiptRequested) participantCollectionAcknowledgmentService.recordDecision(
                realStudyId, participantId, sourceRandomDeviceId, mobileKey.keyId, acknowledgment, includeRecovery = true,
            ) else null
            val entry = signed?.entry ?: participantCollectionAcknowledgmentService.recordAcknowledgment(
                studyId = realStudyId,
                participantId = participantId,
                sourceRandomDeviceId = sourceRandomDeviceId,
                apiKeyId = mobileKey.keyId,
                acknowledgment = acknowledgment,
            )
            auditService.logWithContext {
                action(AuditEventType.COLLECTION_ACKNOWLEDGMENT)
                resourceType("CollectionAcknowledgment")
                studyId(realStudyId)
                success(true)
                additionalData(
                    mapOf(
                        "participantId" to participantId,
                        "platform" to acknowledgment.platform.name,
                        "build" to acknowledgment.buildName,
                        "acknowledgedSources" to acknowledgment.acknowledgedSources.map { it.id },
                        "declinedSources" to acknowledgment.declinedSources.map { it.id },
                        "unavailableSources" to acknowledgment.unavailableSources.map { it.id },
                        "trigger" to acknowledgment.trigger.name,
                        "settingsVersion" to (acknowledgment.settingsVersion ?: "legacy"),
                        "disclosureVersion" to (acknowledgment.disclosureVersion ?: "legacy"),
                        "manifestDigest" to (acknowledgment.manifestDigest ?: "legacy"),
                        "randomDeviceId" to randomDeviceId.toString(),
                    )
                )
            }
            val msg = "Recorded collection acknowledgment ${entry.id}"
            if (signed?.recoveryToken == null) DecisionReply(msg)
            else DecisionReply(msg, entry.settingsVersion, entry.decisionSeq, signed.recoveryToken)
        } catch (ex: Exception) {
            auditService.logWithContext {
                action(AuditEventType.COLLECTION_ACKNOWLEDGMENT)
                resourceType("CollectionAcknowledgment")
                studyId(realStudyId)
                success(false)
                additionalData(mapOf("participantId" to participantId, "platform" to acknowledgment.platform.name))
            }
            throw ex
        }
    }

    @Timed
    public fun reportAndroidSensorAvailability(
        @PathVariable(STUDY_ID) studyId: UUID,
        @PathVariable(PARTICIPANT_ID) participantId: String,
        sourceRandomDeviceId: String,
        @Valid @RequestBody availability: AndroidDeviceSensorAvailability,
    ): Int {
        logParticipantAction("Android sensor availability report received", studyId, participantId)
        validateParticipantId(participantId)
        val realStudyId = studyService.requireStudyId(studyId)

        val randomDeviceId = RandomDeviceIdUtils.deriveRandomDeviceId(realStudyId, participantId, sourceRandomDeviceId)
        mobileUploadEnrollmentGate(realStudyId, participantId, randomDeviceId, "sensor availability report")

        // An operational report, not a data type: sent only while the study has at least one hardware sensor on, and
        // stored when this Android phone accepted at least one of those sensors.
        val sensorsOn = StudySettings(studyService.getStudySettings(realStudyId)).collection().android
            .effectiveEnabledSources().filterTo(linkedSetOf<CollectionSource>()) { it.sensorType != null }
        if (sensorsOn.isEmpty()) {
            throw ResponseStatusException(HttpStatus.CONFLICT, Messages.get("error.study.noHardwareSensor"))
        }
        return try {
            val result = collectionWriteOrReject(realStudyId, participantId, randomDeviceId, "sensor availability report") {
                val request = uploadRequest(realStudyId, participantId, randomDeviceId)
                participantCollectionAcknowledgmentService.withAnySourceUploadRecheck(request, sensorsOn, allowQueuedCaptures = false) {
                    storageIngest(request)?.receipt(25, 1, 1, 1)
                    storageResolver.getPlatformStorage().connection.use { conn ->
                        AndroidSensorAvailabilityRepository(conn).upsert(realStudyId, participantId, randomDeviceId, availability).also {
                            ParticipantStatsMapstore(storageResolver.getPlatformStorage())
                                .recordAndroidUploadUsing(conn, realStudyId, participantId)
                        }
                    }
                }
            }
            auditService.logWithContext {
                action(AuditEventType.DATA_SUBMISSION)
                resourceType("SensorData")
                studyId(realStudyId)
                success(true)
                accessedPHI(true)
                phiFields(listOf("participantId", "sensorAvailability"))
                additionalData(mapOf("participantId" to participantId, "randomDeviceId" to randomDeviceId.toString()))
            }
            result
        } catch (ex: Exception) {
            auditService.logWithContext {
                action(AuditEventType.DATA_SUBMISSION)
                resourceType("SensorData")
                studyId(realStudyId)
                success(false)
                additionalData(mapOf("participantId" to participantId))
            }
            throw ex
        }
    }

    @Timed
    @GetMapping(
        path = [STUDY_ID_PATH + DEVICES_PATH],
        produces = [MediaType.APPLICATION_JSON_VALUE]
    )
    override fun getStudyDevices(
        @PathVariable(STUDY_ID) studyId: UUID,
        @RequestParam(defaultValue = "100") limit: Int,
        @RequestParam(defaultValue = "0") offset: Int,
    ): Map<String, List<Map<String, Any>>> {
        ensureReadAccess(AclKey(studyId))
        return try {
            val result = loadStudyDevices(studyId, PaginationDefaults.clampLimit(limit), PaginationDefaults.clampOffset(offset))
            auditService.logWithContext {
                action(AuditEventType.PARTICIPANT_DATA_ACCESS)
                resourceType("Device")
                studyId(studyId)
                success(true)
                accessedPHI(true)
                phiFields(listOf("participantId", "deviceInfo"))
                additionalData(mapOf("participantCount" to result.size))
            }
            result
        } catch (ex: Exception) {
            auditService.logWithContext {
                action(AuditEventType.PARTICIPANT_DATA_ACCESS)
                resourceType("Device")
                studyId(studyId)
                success(false)
            }
            throw ex
        }
    }

    private fun loadStudyDevices(studyId: UUID, limit: Int, offset: Int): Map<String, List<Map<String, Any>>> {
        return storageResolver.getPlatformStorage().connection.use { conn ->
            conn.prepareStatement(GET_STUDY_DEVICES_SQL).use { ps ->
                ps.setObject(1, studyId)
                ps.setInt(2, limit + 1)
                ps.setInt(3, offset)
                ps.executeQuery().use { readStudyDeviceRows(it, limit, offset) }
            }
        }
    }

    private fun readStudyDeviceRows(rs: java.sql.ResultSet, limit: Int, offset: Int): Map<String, List<Map<String, Any>>> {
        val result = mutableMapOf<String, MutableList<Map<String, Any>>>()
        var rowsRead = 0
        while (rs.next()) {
            if (rowsRead++ == limit) {
                val request = RequestContextHolder.getRequestAttributes() as? ServletRequestAttributes
                request?.response?.setHeader("X-Next-Offset", (offset.toLong() + limit).toString())
                break
            }
            val participantId = rs.getString("participant_id")
            val deviceInfo = mapOf<String, Any>(
                "randomDeviceId" to rs.getObject("random_device_id", UUID::class.java),
                "deviceType" to (rs.getString("device_type") ?: ""),
                "sourceDevice" to ObjectMappers.getJsonMapper().readTree(rs.getString("source_device") ?: "{}")
            )
            result.getOrPut(participantId) { mutableListOf() }.add(deviceInfo)
        }
        return result
    }

    @Timed
    @GetMapping(
        path = [STUDY_ID_PATH + ANDROID_PATH + SENSORS_PATH + AVAILABILITY_PATH],
        produces = [MediaType.APPLICATION_JSON_VALUE]
    )
    override fun getStudySensorAvailability(@PathVariable(STUDY_ID) studyId: UUID): List<StudySensorAvailability> {
        ensureReadAccess(AclKey(studyId))
        return try {
            val result = loadStudySensorAvailability(studyId)
            auditService.logWithContext {
                action(AuditEventType.PARTICIPANT_DATA_ACCESS)
                resourceType("SensorData")
                studyId(studyId)
                success(true)
                accessedPHI(true)
                phiFields(listOf("participantId", "sensorAvailability"))
                additionalData(mapOf("resultCount" to result.size))
            }
            result
        } catch (ex: Exception) {
            auditService.logWithContext {
                action(AuditEventType.PARTICIPANT_DATA_ACCESS)
                resourceType("SensorData")
                studyId(studyId)
                success(false)
            }
            throw ex
        }
    }

    private fun loadStudySensorAvailability(studyId: UUID): List<StudySensorAvailability> =
        storageResolver.getPlatformStorage().connection.use { AndroidSensorAvailabilityRepository(it).listForStudy(studyId) }

    /**
     * Applies a settings mutation under the study row lock.
     *
     * The mutation only ever receives the authoritative row-locked map, so a per-type write can
     * never carry a client-supplied merge of the other types. When [expectedRevision] is supplied
     * (`If-Match`) it is compared against the row-locked revision inside the same transaction, so
     * a dashboard that read a stale map is rejected with 412 rather than clobbering a concurrent
     * change to a different setting type. A missing precondition keeps the legacy behaviour.
     */
    

    private fun persistLockedStudySettingsMutation(
        studyId: UUID,
        expectedRevision: Long?,
        mutation: (StudySettings) -> StudySettings,
    ): LockedStudyUpdate = studyService.persistLockedStudySettingsMutation(
        studyId, expectedRevision, studySettingsAuditService, mutation,
    )

    public fun uploadAndroidSensorBurstsV4(
        studyId: UUID, participantId: String, sourceRandomDeviceId: String, body: ByteArray,
        settingsVersion: Int, decisionSeq: Long, wireBytes: Int,
    ): SensorReceipt {
        val device = RandomDeviceIdUtils.deriveRandomDeviceId(studyId, participantId, sourceRandomDeviceId)
        val operation = "sensor burst upload"
        mobileUploadEnrollmentGate(studyId, participantId, device, operation, allowCollectionHaltResolution = true)
        val request = uploadRequest(studyId, participantId, device, settingsVersion, decisionSeq)
        val captures = parseSensorUpload(body)
        fun attempt() = collectionWriteOrReject(studyId, participantId, device, operation) {
            participantCollectionAcknowledgmentService.withCollectionUploadRecheck(
                request, captures.mapTo(linkedSetOf()) { it.source }, allowPartial = true,
            ) { authorization ->
                androidSensorDataUploadService.uploadBursts(
                    request, captures, authorization, body.size, wireBytes,
                ) { count ->
                    webhookService.withDataSubmission(studyId, participantId, ParticipantDataType.AndroidSensor) { count }
                }
            }
        }
        return withSensorWeekRetry(::attempt)
    }

    private fun <T> withSensorWeekRetry(attempt: () -> T): T {
        try {
            return attempt()
        } catch (missing: MissingSensorWeek) {
            // The failed collection transaction has rolled back. Attach outside it and recheck consent on retry.
            try {
                androidSensorDataUploadService.ensureWeek(missing.studyKey)
                return attempt()
            } catch (failure: MissingSensorWeek) {
                sensorWeekUnavailable(failure)
            } catch (failure: ChronicleStorageException) {
                sensorWeekUnavailable(failure)
            } catch (failure: java.sql.SQLException) {
                sensorWeekUnavailable(SqlFailures.sanitize(failure))
            }
        } catch (failure: java.sql.SQLException) {
            val safe = SqlFailures.sanitize(failure)
            if (failure.sqlState != "CH019") throw safe
            sensorWeekUnavailable(safe)
        } catch (failure: ChronicleStorageException) {
            if (failure.sqlState != "CH019") throw failure
            sensorWeekUnavailable(failure)
        }
    }

    private fun sensorWeekUnavailable(failure: Exception): Nothing {
        (RequestContextHolder.getRequestAttributes() as? ServletRequestAttributes)?.response
            ?.setHeader(HttpHeaders.RETRY_AFTER, "60")
        throw ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, null, failure)
    }

    override fun uploadAndroidSensorDataReceiptV4(
        studyId: UUID, participantId: String, sourceRandomDeviceId: String,
        @RequestBody @Size(max = MAX_UPLOAD_ROWS) data: List<@Valid AndroidSensorSample>,
        settingsVersion: Int?,
        decisionSeq: Long?,
    ): UploadReceipt {
        val randomDeviceId = RandomDeviceIdUtils.deriveRandomDeviceId(studyId, participantId, sourceRandomDeviceId)
        mobileUploadEnrollmentGate(studyId, participantId, randomDeviceId, "sensor receipt upload", allowCollectionHaltResolution = true)
        requireUploadRow(data.map { it.id }.toSet().size == data.size) { "Duplicate sensor sample IDs" }
        fun attempt() = collectionWriteOrReject(studyId, participantId, randomDeviceId, "sensor receipt upload") {
            participantCollectionAcknowledgmentService.withCollectionUploadRecheck(
                uploadRequest(studyId, participantId, randomDeviceId, settingsVersion, decisionSeq),
                data.mapTo(linkedSetOf()) { AndroidCollectionSource.forSensor(it.sensor) }, allowPartial = true,
            ) { authorization ->
                val accepted = data.filter { AndroidCollectionSource.forSensor(it.sensor) in authorization.acceptedSources }
                storageResolver.getPlatformStorage().connection.use { connection ->
                    val retained = PurgeCutoffBatches.retainPermitted(
                        connection, studyId, participantId, accepted, AndroidSensorSample::timestamp,
                    )
                    ParticipantPurgeCutoff.requireResolvedCutoff(accepted, retained, "android_sensor") { it.id.toString() }
                }
                val ingest = storageIngest(uploadRequest(studyId, participantId, randomDeviceId, settingsVersion, decisionSeq))
                webhookService.withStoredSubmission(ingest, studyId, participantId, ParticipantDataType.AndroidSensor) {
                    ingest
                        ?.sensorSamples(accepted, data.size)
                        ?: androidSensorDataUploadService.uploadWithExactReceipt(studyId, participantId, randomDeviceId, accepted)
                }
                val acceptedIds = accepted.mapTo(linkedSetOf()) { it.id }
                authorization.receipt(acceptedIds, data.mapTo(linkedSetOf()) { it.id } - acceptedIds)
            }
        }
        val receipt = withSensorWeekRetry(::attempt)
        auditService.logWithContext {
            action(AuditEventType.SENSOR_DATA_UPLOAD)
            resourceType("SensorData")
            studyId(studyId)
            success(true)
            accessedPHI(true)
            additionalData(mapOf("recordCount" to receipt.acceptedIds.size, "discardedCount" to receipt.discardedIds.size))
        }
        return receipt
    }

    override fun uploadAndroidUsageEventDataV4(
        @PathVariable(STUDY_ID) studyId: UUID,
        @PathVariable(PARTICIPANT_ID) participantId: String,
        sourceRandomDeviceId: String,
        @RequestBody data: ChronicleData,
        settingsVersion: Int?,
        decisionSeq: Long?,
    ): UploadReceipt {
        logParticipantAction("Android usage event upload received", studyId, participantId)
        validateParticipantId(participantId)
        // Legacy study ID resolution is needed as long as there are enrolled participants in legacy studies.
        val realStudyId = studyService.requireStudyId(studyId)
        val randomDeviceId = RandomDeviceIdUtils.deriveRandomDeviceId(realStudyId, participantId, sourceRandomDeviceId)
        // The upload recheck refuses a device that has not acknowledged consent.
        mobileUploadEnrollmentGate(realStudyId, participantId, randomDeviceId, "android usage event upload", decisionSeq = decisionSeq)
        val events = data.filterIsInstance<ChronicleUsageEvent>()
        val ids = events.map { it.clientEventId ?: throw UploadRowRejectedException("Usage event has no client event ID") }
        requireUploadRow(ids.toSet().size == ids.size) { "Duplicate usage client event IDs" }
        return try {
            val originalChronicle = StudySettings(studyService.getStudySettings(realStudyId)).originalChronicle()
            val receipt = collectionWriteOrReject(realStudyId, participantId, randomDeviceId, "android usage event upload") {
                val request = uploadRequest(realStudyId, participantId, randomDeviceId, settingsVersion, decisionSeq)
                participantCollectionAcknowledgmentService.withCollectionUploadRecheck(
                    request, uploadSources = setOf(AndroidCollectionSource.USAGE_EVENTS), allowPartial = true,
                ) { authorization ->
                    // Rows another data type owns, and types nobody owns yet, are not stored in App Usage.
                    val (permitted, denied) = events.partition {
                        AndroidUsageEventSources.admitsRow(it, authorization.acceptedSources, originalChronicle)
                    }
                    val accepted = permitted.map { AndroidUsageEventSources.storedFields(it, originalChronicle) }
                    val ingest = storageIngest(request)
                    val stored = ingest?.usageEvents(accepted, events.size)?.also {
                        appDataUploadService.recordUsageStats(realStudyId, participantId, accepted)
                    } ?: if (accepted.isEmpty()) emptySet() else appDataUploadService.uploadAndroidUsageEvents(
                        realStudyId, participantId, randomDeviceId, accepted,
                    )
                    webhookService.withStoredSubmission(ingest, realStudyId, participantId, ParticipantDataType.AndroidAppUsage) {
                        stored.size
                    }
                    val refused = if (ingest == null) ids.toSet() - stored else denied
                        .mapTo(linkedSetOf()) { checkNotNull(it.clientEventId) }
                    authorization.receipt(stored, refused).also { it.validateSubmitted(ids.toSet()) }
                }
            }
            auditService.logWithContext {
                action(AuditEventType.USAGE_DATA_UPLOAD)
                resourceType("UsageData")
                studyId(realStudyId)
                success(true)
                accessedPHI(true)
                phiFields(listOf("participantId", "usageEvents"))
                additionalData(mapOf("participantId" to participantId, "recordCount" to receipt.acceptedIds.size,
                    "discardedCount" to receipt.discardedIds.size))
            }
            receipt
        } catch (ex: Exception) {
            auditService.logWithContext {
                action(AuditEventType.USAGE_DATA_UPLOAD)
                resourceType("UsageData")
                studyId(realStudyId)
                success(false)
                additionalData(mapOf("participantId" to participantId))
            }
            throw ex
        }
    }

    @Timed
    @GetMapping(
        path = [STUDY_ID_PATH + SETTINGS_PATH],
        produces = [MediaType.APPLICATION_JSON_VALUE]
    )
    override fun getStudySettings(
        @PathVariable(STUDY_ID) studyId: UUID,
    ): Map<StudySettingType, StudySetting> {
        // The full settings endpoint requires authentication.
        // Mobile clients should use getAndroidSensorSettings() or getStudySensors() instead,
        // which return only the minimal sensor config needed for enrollment.
        ensureAuthenticated()
        ensureReadAccess(AclKey(studyId))
        val realStudyId = studyService.requireStudyId(studyId)
        val study = getStudyWithEtag(realStudyId)
        val settings = collectionSettingsForFeatures(study)
        auditService.logWithContext {
            action(AuditEventType.VIEW)
            resourceType("StudySettings")
            studyId(realStudyId)
            success(true)
        }
        return settings
    }

    @Timed
    @GetMapping(
        path = [STUDY_ID_PATH + SETTINGS_PATH + SETTING_TYPE_PATH],
        produces = [MediaType.APPLICATION_JSON_VALUE]
    )
    override fun getStudySetting(
        @PathVariable(STUDY_ID) studyId: UUID,
        @PathVariable(SETTING_TYPE) settingsKey: StudySettingType,
    ): StudySetting {
        ensureReadAccess(AclKey(studyId))
        // Both sections exactly as the devices read their own: the issued revision, effective, with consent epochs.
        if (settingsKey == StudySettingType.DataCollection) return deviceCollectionSettings(studyId, platform = null).setting
        val settings = getStudyWithEtag(studyId).settings
        val setting = when (settingsKey) {
            StudySettingType.AppUsageSurvey -> settings.appUsageSurvey()
            else -> settings.getValue(settingsKey)
        }
        logStudySettingView(studyId, settingsKey)
        return setting
    }

    private fun logStudySettingView(studyId: UUID, settingsKey: StudySettingType, platform: CollectionPlatform? = null) {
        auditService.logWithContext {
            action(AuditEventType.VIEW)
            resourceType("StudySettings")
            studyId(studyId)
            success(true)
            additionalData(mapOf("settingType" to settingsKey.name) + listOfNotNull(platform?.let { "platform" to it.name }))
        }
    }

    @Timed
    @GetMapping(
        path = [STUDY_ID_PATH + SETTINGS_PATH + COLLECTION_PATH + ANDROID_PATH],
        produces = [MediaType.APPLICATION_JSON_VALUE]
    )
    override fun getAndroidCollectionSettings(@PathVariable(STUDY_ID) studyId: UUID): AndroidCollectionSettings =
        deviceCollectionSettings(studyId, CollectionPlatform.android).let { snapshot ->
            snapshot.setting.androidProjection()
                .copy(silentAfterHours = snapshot.silentAfterHours, originalChronicle = snapshot.originalChronicle)
        }

    @Timed
    @GetMapping(
        path = [STUDY_ID_PATH + SETTINGS_PATH + COLLECTION_PATH + IOS_PATH],
        produces = [MediaType.APPLICATION_JSON_VALUE]
    )
    override fun getIosCollectionSettings(@PathVariable(STUDY_ID) studyId: UUID): IosCollectionSettings =
        deviceCollectionSettings(studyId, CollectionPlatform.ios).let { snapshot ->
            snapshot.setting.iosProjection()
                .copy(silentAfterHours = snapshot.silentAfterHours, originalChronicle = snapshot.originalChronicle)
        }

    /**
     * The study's issued collection settings, with each source's consent epoch: a device reads its platform's
     * projection without a credential (pure configuration), a researcher both sections. The ETag is the settings revision.
     * The snapshot also carries the SilenceForm length and the Original Chronicle switch, which the device projections
     * send as `silentAfterHours` and `originalChronicle`.
     */
    private fun deviceCollectionSettings(studyId: UUID, platform: CollectionPlatform?) =
        (participantCollectionAcknowledgmentService.collectionSettingsSnapshotForDevice(studyId)
            ?: throw ResponseStatusException(HttpStatus.NOT_FOUND, Messages.get("error.study.notFound"))).let { snapshot ->
            setSettingsRevisionEtag(snapshot.revision)
            logStudySettingView(studyId, StudySettingType.DataCollection, platform)
            snapshot
        }



    @Timed
    @GetMapping(
        path = [STUDY_ID_PATH + PARTICIPANTS_PATH],
        produces = [MediaType.APPLICATION_JSON_VALUE]
    )
    override fun getStudyParticipants(
        @PathVariable(STUDY_ID) studyId: UUID,
        @RequestParam(defaultValue = "100") limit: Int,
        @RequestParam(defaultValue = "0") offset: Int,
    ): Iterable<Participant> {
        val safeLimit = PaginationDefaults.clampLimit(limit)
        val safeOffset = PaginationDefaults.clampOffset(offset)

        ensureAuthenticated()
        ensureReadAccess(AclKey(studyId))
        // Read once: the service's iterable runs its query again on every iteration.
        val listed = studyService.getStudyParticipants(studyId, safeLimit, safeOffset).toList()
        val consent = participantCollectionAcknowledgmentService.consentStates(studyId, listed.map { it.participantId })
        val participants = listed.map { participant -> participant.copy(consentState = consent[participant.participantId]) }
        auditService.logWithContext {
            action(AuditEventType.PARTICIPANT_DATA_ACCESS)
            resourceType("Participant")
            studyId(studyId)
            success(true)
            accessedPHI(true)
            phiFields(listOf("participantId", "participantData"))
            additionalData(mapOf("participantCount" to participants.size))
        }
        return participants
    }

    @Timed
    @GetMapping(
        produces = [MediaType.APPLICATION_JSON_VALUE]
    )
    override fun getAllStudies(
        @RequestParam(defaultValue = "100") limit: Int,
        @RequestParam(defaultValue = "0") offset: Int,
    ): Iterable<Study> {
        val safeLimit = PaginationDefaults.clampLimit(limit)
        val safeOffset = PaginationDefaults.clampOffset(offset)

        ensureAuthenticated()
        val studyAclKeys = authorizationManager.listAuthorizedObjectsOfType(
            Principals.getCurrentPrincipals(),
            SecurableObjectType.Study,
            EnumSet.of(Permission.READ)
        )
        // The list pages in memory over one Hazelcast getAll(), so it refuses an ID set it would have to cut short.
        val studyIds = studyAclKeys.mapTo(mutableSetOf()) { it.first() }
        require(studyIds.size <= PaginationDefaults.MAX_BULK_IDS) {
            "More than ${PaginationDefaults.MAX_BULK_IDS} studies are readable; list them per organization"
        }
        val studies = studyService.getStudies(studyIds)

        recordReadEvents(studies.map {
            AuditableEvent(
                aclKey = AclKey(it.id),
                eventType = AuditEventType.GET_ALL_STUDIES,
                study = it.id,
                description = "Loaded all accessible studies."
            )
        })

        auditService.logWithContext {
            action(AuditEventType.LIST)
            resourceType("Study")
            success(true)
            additionalData(mapOf("studyCount" to studies.count()))
        }

        // Pagination applied in-memory because getAllStudies fetches from Hazelcast cache
        // (studies.getAll), which does not support SQL LIMIT/OFFSET.
        // Stable order, so consecutive offsets never repeat or skip a study.
        return studies.sortedBy { it.id }.drop(safeOffset).take(safeLimit)
    }

    @Timed
    @GetMapping(
        path = [STUDY_ID_PATH + PARTICIPANTS_PATH + STATS_PATH],
        produces = [MediaType.APPLICATION_JSON_VALUE]
    )
    override fun getParticipantStats(
        @PathVariable(STUDY_ID) studyId: UUID,
        @RequestParam(defaultValue = "100") limit: Int,
        @RequestParam(defaultValue = "0") offset: Int,
    ): Map<String, ParticipantStats> {
        val safeLimit = PaginationDefaults.clampLimit(limit)
        val safeOffset = PaginationDefaults.clampOffset(offset)

        ensureReadAccess(AclKey(studyId))
        val stats = studyService.getStudyParticipantStats(studyId, safeLimit, safeOffset)
        auditService.logWithContext {
            action(AuditEventType.PARTICIPANT_DATA_ACCESS)
            resourceType("Participant")
            studyId(studyId)
            success(true)
            accessedPHI(true)
            phiFields(listOf("participantId", "participantStats"))
            additionalData(mapOf("participantCount" to stats.size))
        }
        return stats
    }

    @Timed
    @GetMapping(
        path = [STUDY_ID_PATH + PARTICIPANTS_PATH + IOS_PATH + UPLOAD_STATUS_PATH],
        produces = [MediaType.APPLICATION_JSON_VALUE]
    )
    override fun getIosUploadStatus(
        @PathVariable(STUDY_ID) studyId: UUID,
        @RequestParam(defaultValue = "100") limit: Int,
        @RequestParam(defaultValue = "0") offset: Int,
    ): Map<String, IosUploadStatus> {
        ensureReadAccess(AclKey(studyId))
        val status = loadIosUploadStatus(studyId, PaginationDefaults.clampLimit(limit), PaginationDefaults.clampOffset(offset))
        auditService.logWithContext {
            action(AuditEventType.PARTICIPANT_DATA_ACCESS)
            resourceType("ScreenTimeData")
            studyId(studyId)
            success(true)
            accessedPHI(true)
            phiFields(listOf("participantId", "iosUploadStatus"))
            additionalData(mapOf("participantCount" to status.size))
        }
        return status
    }

    private fun loadIosUploadStatus(studyId: UUID, limit: Int, offset: Int): Map<String, IosUploadStatus> {
        val result = linkedMapOf<String, IosUploadStatus>()
        storageResolver.getPlatformStorage().connection.use { conn ->
            val sql = if (StorageLayout.isModern(conn)) {
                MODERN_IOS_UPLOAD_STATUS_SQL
            } else GET_IOS_UPLOAD_STATUS_SQL
            conn.prepareStatement(sql).use { ps ->
                ps.setObject(1, studyId)
                ps.setInt(2, limit)
                ps.setInt(3, offset)
                ps.executeQuery().use { rs -> readIosUploadStatusRows(rs, result) }
            }
        }
        return result
    }


    @Timed
    @GetMapping(
        path = [STUDY_ID_PATH + PARTICIPANTS_PATH + ANDROID_PATH + DIAGNOSTICS_PATH],
        produces = [MediaType.APPLICATION_JSON_VALUE],
    )
    override fun getAndroidDiagnostics(
        @PathVariable(STUDY_ID) studyId: UUID,
        @RequestParam(value = "participantId", required = false) participantId: String?,
        @RequestParam(value = "randomDeviceId", required = false) randomDeviceId: UUID?,
        @RequestParam(value = "from", required = false)
        @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) fromDay: LocalDate?,
        @RequestParam(value = "to", required = false)
        @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) toDay: LocalDate?,
        @RequestParam(value = "moduleFamily", required = false) moduleFamily: String?,
        @RequestParam(value = "issueCode", required = false) issueCode: String?,
        @RequestParam(value = "cursor", required = false) cursor: String?,
        @RequestParam(value = "limit", defaultValue = "50") limit: Int,
    ): AndroidDiagnosticsPage {
        ensureReadAccess(AclKey(studyId))
        val page = uploadDiagnosticsQueryService.getPage(
            studyId = studyId,
            participantId = participantId,
            randomDeviceId = randomDeviceId,
            fromDay = fromDay,
            toDay = toDay,
            moduleFamily = moduleFamily,
            issueCode = issueCode,
            cursor = cursor,
            limit = limit,
        )
        auditService.logWithContext {
            action(AuditEventType.PARTICIPANT_DATA_ACCESS)
            resourceType("UploadDiagnostics")
            studyId(studyId)
            success(true)
            accessedPHI(true)
            phiFields(listOf("participantId", "randomDeviceId", "uploadDiagnostics"))
            additionalData(mapOf("rowCount" to page.items.size))
        }
        return page
    }

    @Timed
    @GetMapping(
        path = [STUDY_ID_PATH + PARTICIPANTS_PATH + ANDROID_PATH + DIAGNOSTICS_PATH + QUARANTINED_PATH],
        produces = [MediaType.APPLICATION_JSON_VALUE],
    )
    override fun getAndroidQuarantinedRows(@PathVariable(STUDY_ID) studyId: UUID): AndroidQuarantineSummary {
        ensureReadAccess(AclKey(studyId))
        val summary = uploadDiagnosticsQueryService.quarantinedRows(studyId)
        auditService.logWithContext {
            action(AuditEventType.PARTICIPANT_DATA_ACCESS)
            resourceType("UploadDiagnostics")
            studyId(studyId)
            success(true)
            accessedPHI(true)
            phiFields(listOf("participantId", "randomDeviceId", "uploadDiagnostics"))
            additionalData(mapOf("rowCount" to summary.entries.size))
        }
        return summary
    }

    private fun readIosUploadStatusRows(
        rs: java.sql.ResultSet,
        result: MutableMap<String, IosUploadStatus>
    ) {
        while (rs.next()) {
            val participantId = rs.getString("participant_id")
            result[participantId] = IosUploadStatus(
                participantId = participantId,
                committedRows = rs.getLong("committed_rows"),
                lastCommittedAt = rs.getObject("last_committed_at", OffsetDateTime::class.java),
                lastObservationEndAt = rs.getObject("last_observation_end_at", OffsetDateTime::class.java),
            )
        }
    }

    private fun logParticipantAction(message: String, studyId: UUID, participantId: String) {
        logger.info(
            "{} for studyId={}, participantRef={}",
            message,
            studyId,
            LogSanitizer.stableFingerprint(participantId, "participant")
        )
    }



    override fun getParticipantsData(
        studyId: UUID,
        dataType: ParticipantDataType,
        participantIds: Set<String>,
        startDateTime: OffsetDateTime?,
        endDateTime: OffsetDateTime?,
    ): Iterable<Map<String, Any>> = participantsData(
        studyId, dataType, participantIds, SynchronousExportLimits.validate(participantIds, startDateTime, endDateTime),
    )

    private fun participantsData(
        studyId: UUID,
        dataType: ParticipantDataType,
        participantIds: Set<String>,
        window: SynchronousExportWindow,
        typed: Boolean = false,
    ): Iterable<Map<String, Any>> {
        val startDateTime = window.start
        val endDateTime = window.end
        ensureReadAccess(AclKey(studyId))
        return when (dataType) {
            ParticipantDataType.AppUsageSurvey -> downloadService.getParticipantsAppUsageSurveyData(
                studyId,
                participantIds,
                startDateTime,
                endDateTime,
                StudySettings(studyService.getStudySettings(studyId)).timeZone(),
                typed,
            )

            ParticipantDataType.AndroidChronicleDiagnostics -> downloadService.getParticipantsUploadDiagnosticsData(
                studyId,
                participantIds,
                startDateTime,
                endDateTime,
                StudySettings(studyService.getStudySettings(studyId)).timeZone(),
                typed,
            )

            ParticipantDataType.AndroidAppUsage -> downloadService.getParticipantsUsageEventsData(
                studyId, participantIds, startDateTime, endDateTime, typed,
            )

            ParticipantDataType.AndroidSensor -> downloadService.getParticipantsAndroidSensorData(
                studyId, participantIds, startDateTime, endDateTime, typed = typed,
            )

            ParticipantDataType.AndroidCombinedUsage,
            ParticipantDataType.AndroidOriginalChronicleUsage,
            ParticipantDataType.StudyDates,
            ParticipantDataType.EnrolledDevices,
            ParticipantDataType.DeviceSharing,
            ParticipantDataType.ParticipantHistory,
            ParticipantDataType.StudyTeamNotes,
            ParticipantDataType.ServerAvailability -> serverMadeData(studyId, dataType, participantIds, window, typed)

            else -> downloadService.getParticipantsCollectionData(
                studyId, participantIds, dataType, startDateTime, endDateTime, typed,
            )
        }
    }

    private val serverMadeExports by lazy { ServerMadeExports(storageResolver) }

    /** The downloads the server puts together from several tables (contract section 3). */
    private fun serverMadeData(
        studyId: UUID, dataType: ParticipantDataType, participantIds: Set<String>, window: SynchronousExportWindow, typed: Boolean,
    ): Iterable<Map<String, Any>> {
        val settings = StudySettings(studyService.getStudySettings(studyId))
        val scope = ServerMadeExports.Scope(studyId, participantIds, window.start, window.end, settings.timeZone())
        return when (dataType) {
            ParticipantDataType.AndroidCombinedUsage -> serverMadeExports.combinedUsage(scope, typed)
            ParticipantDataType.AndroidOriginalChronicleUsage -> {
                if (!settings.originalChronicle()) {
                    throw ResponseStatusException(HttpStatus.NOT_FOUND, Messages.get("error.study.originalChronicleOff"))
                }
                serverMadeExports.originalChronicleUsage(scope,
                    AndroidCollectionSource.USAGE_EVENTS_ACTIVITY_CLASS in settings.collection().android.effectiveEnabledSources())
            }
            ParticipantDataType.StudyDates -> serverMadeExports.studyDates(scope)
            ParticipantDataType.EnrolledDevices -> serverMadeExports.enrolledDevices(scope, typed)
            ParticipantDataType.DeviceSharing -> serverMadeExports.deviceSharing(scope, typed)
            ParticipantDataType.ParticipantHistory -> serverMadeExports.participantHistory(scope, typed)
            ParticipantDataType.StudyTeamNotes -> serverMadeExports.studyTeamNotes(scope, typed)
            ParticipantDataType.ServerAvailability -> serverMadeExports.serverAvailability(scope, typed)
            else -> error("$dataType is not a server-made download")
        }
    }

    private fun getParticipantsDataWithSensorFilter(
        studyId: UUID, request: SynchronousExportRequest, window: SynchronousExportWindow, typed: Boolean,
    ): Iterable<Map<String, Any>> {
        if (request.dataType == ParticipantDataType.AndroidSensor && !request.sensorTypes.isNullOrEmpty()) {
            ensureReadAccess(AclKey(studyId))
            return downloadService.getParticipantsAndroidSensorData(
                studyId, request.participantId, window.start, window.end, request.sensorTypes, typed,
            )
        }
        return participantsData(studyId, request.dataType, request.participantId, window, typed)
    }

    @PatchMapping(
        path = [STUDY_ID_PATH + PARTICIPANT_PATH + PARTICIPANT_ID_PATH + STATUS_PATH]
    )
    @ResponseStatus(HttpStatus.NO_CONTENT)
    override fun updateParticipationStatus(
        @PathVariable(STUDY_ID) studyId: UUID,
        @PathVariable(PARTICIPANT_ID) participantId: String,
        @RequestParam(PARTICIPATION_STATUS) participationStatus: ParticipationStatus,
        @RequestHeader(EditRevisionApi.IF_MATCH, required = false) revision: String?,
    ) {
        ensureWriteAccess(AclKey(studyId))
        participationStatus.requireWritable()
        val expectedRevision = parseStatusRevisionPrecondition(revision)
        try {
            // The service owns "already in force" and the audit row of a change; an unchanged status writes neither.
            studyService.updateParticipationStatus(studyId, participantId, participationStatus, expectedRevision)
        } catch (ex: Exception) {
            auditService.logWithContext {
                action(if (participationStatus == ParticipationStatus.NOT_ENROLLED) AuditEventType.PARTICIPANT_WITHDRAW
                    else AuditEventType.UPDATE_PARTICIPATION_STATUS)
                resourceType("Participant")
                studyId(studyId)
                success(false)
                additionalData(mapOf("participantId" to participantId))
            }
            throw ex
        }
    }

    /**
     * ConcurrentEditFilter locks the row and sets the ETag; this reads the snapshot on its pinned connection.
     * The explicit charset keeps the Content-Type the filter served before this handler existed.
     */
    @GetMapping(
        path = [STUDY_ID_PATH + PARTICIPANT_PATH + PARTICIPANT_ID_PATH + StudyApi.ANNOTATIONS_PATH],
        produces = [MediaType.APPLICATION_JSON_VALUE + ";charset=UTF-8"]
    )
    public fun getParticipantAnnotations(
        @PathVariable(STUDY_ID) studyId: UUID,
        @PathVariable(PARTICIPANT_ID) participantId: String,
    ): String {
        ensureReadAccess(AclKey(studyId))
        val json = studyService.getParticipantAnnotations(studyId, participantId)
            ?: throw NoSuchElementException("Resource not found")
        auditService.logWithContext {
            action(AuditEventType.PARTICIPANT_DATA_ACCESS)
            resourceType("ParticipantAnnotations")
            studyId(studyId)
            success(true)
            accessedPHI(true)
            phiFields(listOf("participantId", "participantTags"))
            additionalData(mapOf("participantId" to participantId))
        }
        return json
    }

    @GetMapping(
        path = [STUDY_ID_PATH + PARTICIPANT_PATH + PARTICIPANT_ID_PATH + StudyApi.NOTES_PATH],
        produces = [MediaType.APPLICATION_JSON_VALUE],
    )
    override fun getStudyTeamNotes(
        @PathVariable(STUDY_ID) studyId: UUID,
        @PathVariable(PARTICIPANT_ID) participantId: String,
    ): List<StudyTeamNote> = studyTeamNotes(studyId, participantId, "list", write = false) { notes ->
        notes.list(studyId, participantId)
    }

    @PostMapping(
        path = [STUDY_ID_PATH + PARTICIPANT_PATH + PARTICIPANT_ID_PATH + StudyApi.NOTES_PATH],
        consumes = [MediaType.APPLICATION_JSON_VALUE],
        produces = [MediaType.APPLICATION_JSON_VALUE],
    )
    override fun createStudyTeamNote(
        @PathVariable(STUDY_ID) studyId: UUID,
        @PathVariable(PARTICIPANT_ID) participantId: String,
        @Valid @RequestBody note: StudyTeamNoteRequest,
    ): StudyTeamNote = studyTeamNotes(studyId, participantId, "create", write = true) { notes ->
        notes.create(studyId, participantId, note, Principals.getCurrentUser().id)
    }

    @PutMapping(
        path = [STUDY_ID_PATH + PARTICIPANT_PATH + PARTICIPANT_ID_PATH + StudyApi.NOTES_PATH + StudyApi.NOTE_ID_PATH],
        consumes = [MediaType.APPLICATION_JSON_VALUE],
        produces = [MediaType.APPLICATION_JSON_VALUE],
    )
    override fun updateStudyTeamNote(
        @PathVariable(STUDY_ID) studyId: UUID,
        @PathVariable(PARTICIPANT_ID) participantId: String,
        @PathVariable(StudyApi.NOTE_ID) noteId: UUID,
        @Valid @RequestBody note: StudyTeamNoteRequest,
    ): StudyTeamNote = studyTeamNotes(studyId, participantId, "edit", write = true) { notes ->
        notes.update(studyId, participantId, noteId, note, Principals.getCurrentUser().id)
            ?: throw ResponseStatusException(HttpStatus.NOT_FOUND, Messages.get("error.study.noteNotFound"))
    }

    @DeleteMapping(
        path = [STUDY_ID_PATH + PARTICIPANT_PATH + PARTICIPANT_ID_PATH + StudyApi.NOTES_PATH + StudyApi.NOTE_ID_PATH],
        produces = [MediaType.APPLICATION_JSON_VALUE],
    )
    override fun deleteStudyTeamNote(
        @PathVariable(STUDY_ID) studyId: UUID,
        @PathVariable(PARTICIPANT_ID) participantId: String,
        @PathVariable(StudyApi.NOTE_ID) noteId: UUID,
    ): OK = studyTeamNotes(studyId, participantId, "delete", write = true) { notes ->
        if (!notes.delete(studyId, participantId, noteId)) {
            throw ResponseStatusException(HttpStatus.NOT_FOUND, Messages.get("error.study.noteNotFound"))
        }
        OK("Deleted the note")
    }

    /**
     * Runs [operation] on the study team notes of one participant: read permission to list, write permission to
     * change. The notes live only in the PG19 storage layout.
     */
    private fun <T> studyTeamNotes(
        studyId: UUID,
        participantId: String,
        operation: String,
        write: Boolean,
        block: (StudyTeamNotesRepository) -> T,
    ): T {
        if (write) ensureWriteAccess(AclKey(studyId)) else ensureReadAccess(AclKey(studyId))
        validateParticipantId(participantId)
        return try {
            val result = storageResolver.getPlatformStorage().connection.use { connection ->
                if (!StorageLayout.isModern(connection)) {
                    throw ResponseStatusException(
                        HttpStatus.NOT_IMPLEMENTED,
                        Messages.format("error.server.storageLayoutRequired", "study_team_notes"),
                    )
                }
                val notes = StudyTeamNotesRepository(connection)
                if (!notes.participantExists(studyId, participantId)) {
                    throw ResponseStatusException(HttpStatus.NOT_FOUND, Messages.get("error.study.participantNotFound"))
                }
                block(notes)
            }
            auditService.logWithContext {
                action(if (write) AuditEventType.UPDATE else AuditEventType.PARTICIPANT_DATA_ACCESS)
                resourceType("StudyTeamNotes")
                studyId(studyId)
                success(true)
                accessedPHI(true)
                phiFields(listOf("participantId", "studyTeamNotes"))
                additionalData(mapOf("participantId" to participantId, "operation" to operation))
            }
            result
        } catch (ex: Exception) {
            auditService.logWithContext {
                action(if (write) AuditEventType.UPDATE else AuditEventType.PARTICIPANT_DATA_ACCESS)
                resourceType("StudyTeamNotes")
                studyId(studyId)
                success(false)
                additionalData(mapOf("participantId" to participantId, "operation" to operation))
            }
            throw ex
        }
    }

    @PatchMapping(
        path = [STUDY_ID_PATH + PARTICIPANT_PATH + PARTICIPANT_ID_PATH + StudyApi.ANNOTATIONS_PATH],
        consumes = [MediaType.APPLICATION_JSON_VALUE]
    )
    override fun updateParticipantAnnotations(
        @PathVariable(STUDY_ID) studyId: UUID,
        @PathVariable(PARTICIPANT_ID) participantId: String,
        @Valid @RequestBody annotations: ParticipantAnnotationsUpdate,
        @RequestHeader(EditRevisionApi.IF_MATCH) revision: String,
    ): OK {
        ensureWriteAccess(AclKey(studyId))
        return try {
            studyService.updateParticipantAnnotations(studyId, participantId, annotations)
            auditService.logWithContext {
                action(AuditEventType.UPDATE)
                resourceType("Participant")
                studyId(studyId)
                success(true)
                accessedPHI(true)
                phiFields(listOf("participantId", "annotations"))
                additionalData(mapOf("participantId" to participantId))
            }
            OK("Successfully updated participant annotations")
        } catch (ex: Exception) {
            auditService.logWithContext {
                action(AuditEventType.UPDATE)
                resourceType("Participant")
                studyId(studyId)
                success(false)
                additionalData(mapOf("participantId" to participantId))
            }
            throw ex
        }
    }

    @Timed
    @GetMapping(
        path = [STUDY_ID_PATH + PARTICIPANTS_PATH + DATA_PATH],
        produces = [MediaType.APPLICATION_JSON_VALUE, CustomMediaType.TEXT_CSV_VALUE, ChronicleServerUtil.PARQUET]
    )
    public fun getParticipantsData(
        @PathVariable(STUDY_ID) studyId: UUID,
        @Valid @ModelAttribute request: SynchronousExportRequest,
        response: HttpServletResponse,
    ): Iterable<Map<String, Any>>? {
        check(request.responseType in setOf(FileType.csv, FileType.json, FileType.parquet)) {
            "Requested file type must be json or CSV."
        }
        val window = SynchronousExportLimits.validate(request.participantId, request.startDate, request.endDate)
        val typed = SynchronousExportLimits.usesTypedProjection(request.schemaVersion, request.responseType)
        fun prepareResponse() {
            ChronicleServerUtil.setDownloadContentType(response, request.responseType)
            ChronicleServerUtil.setContentDisposition(response,
                request.fileName ?: "${request.dataType}_${LocalDate.now().format(DateTimeFormatter.BASIC_ISO_DATE)}",
                request.responseType)
            auditParticipantDownload(studyId, request.dataType, request.participantId.size, request.responseType)
        }
        if (request.responseType == FileType.parquet) {
            ensureReadAccess(AclKey(studyId))
            if (request.dataType != ParticipantDataType.AndroidSensor) throw ResponseStatusException(HttpStatus.NOT_ACCEPTABLE)
            try {
                downloadService.downloadSensorParquet(studyId, request.participantId, window.start, window.end, request.sensorTypes) {
                    prepareResponse()
                    response.outputStream
                }
            } catch (_: SensorParquetUnavailable) {
                throw ResponseStatusException(HttpStatus.NOT_ACCEPTABLE)
            }
            return null
        }
        val data = getParticipantsDataWithSensorFilter(studyId, request, window, typed)
        prepareResponse()
        // CSV and JSON both stream from the cursor (PostgresDownload*HttpMessageConverter); no size is refused.
        return data
    }

    /** Browser form POST of [getParticipantsData]; the token resolver checks its CSRF form field. */
    @Timed
    @PostMapping(
        path = [STUDY_ID_PATH + PARTICIPANTS_PATH + DATA_PATH],
        produces = [MediaType.APPLICATION_JSON_VALUE, CustomMediaType.TEXT_CSV_VALUE, ChronicleServerUtil.PARQUET]
    )
    public fun postParticipantsData(
        @PathVariable(STUDY_ID) studyId: UUID,
        @Valid @ModelAttribute request: SynchronousExportRequest,
        response: HttpServletResponse,
    ): Iterable<Map<String, Any>>? = getParticipantsData(studyId, request, response)

    private fun auditParticipantDownload(
        studyId: UUID, dataType: ParticipantDataType, participantCount: Int, fileType: FileType,
    ) {
        recordReadEvent(
            AuditableEvent(
                aclKey = AclKey(studyId),
                securablePrincipalId = Principals.getCurrentSecurablePrincipal().id,
                principal = Principals.getCurrentUser(),
                eventType = AuditEventType.DOWNLOAD_PARTICIPANTS_DATA,
                description = dataType.toString(),
                study = studyId
            )
        )

        auditService.auditDownload {
            resourceType("ParticipantData")
            studyId(studyId)
            accessedPHI(true)
            phiFields(listOf("participantId", "participantData"))
            additionalData(mapOf(
                "dataType" to dataType.name,
                "participantCount" to participantCount,
                "fileType" to fileType.name
            ))
        }

    }


    @Timed
    @GetMapping(
        path = [STUDY_ID_PATH + PARTICIPANT_PATH + PARTICIPANT_ID_PATH + VERIFY_PATH]
    )
    override fun isKnownParticipant(
        @PathVariable(STUDY_ID) studyId: UUID,
        @PathVariable(PARTICIPANT_ID) participantId: String,
    ): Boolean {
        ensureReadAccess(AclKey(studyId))
        val result = enrollmentService.isKnownParticipant(studyId, participantId)
        auditService.logWithContext {
            action(AuditEventType.VIEW)
            resourceType("Participant")
            studyId(studyId)
            success(true)
            accessedPHI(true)
            phiFields(listOf("participantId"))
            additionalData(mapOf("participantId" to participantId, "isKnown" to result))
        }
        return result
    }

    /**
     * Ensures that study id provided is for a valid study.
     *
     */
    private fun ensureValidStudy(studyId: UUID): Boolean {
        return studyService.isValidStudy(studyId)
    }

}
