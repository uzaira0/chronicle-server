package com.openlattice.chronicle.services.enrollment

import com.openlattice.chronicle.storage.MODERN_STUDY_COLUMNS
import com.openlattice.chronicle.storage.ConsentCopyWait
import com.openlattice.chronicle.storage.StorageLayout
import com.fasterxml.jackson.databind.MapperFeature
import com.fasterxml.jackson.databind.SerializationFeature
import com.geekbeast.mappers.mappers.ObjectMappers
import com.openlattice.chronicle.collection.AndroidCollectionSettings
import com.openlattice.chronicle.collection.CollectionPlatform
import com.openlattice.chronicle.collection.CollectionSettings
import com.openlattice.chronicle.collection.CollectionSource
import com.openlattice.chronicle.collection.IosCollectionSettings
import com.openlattice.chronicle.services.studies.validateClientSupportedCollectionPolicy
import com.openlattice.chronicle.services.studies.collectionSettingsForFeatures
import com.openlattice.chronicle.i18n.Messages
import com.openlattice.chronicle.services.participantaccess.EnrollmentAccessCodeScope
import com.openlattice.chronicle.services.participantaccess.EnrollmentAttemptBinding
import com.openlattice.chronicle.services.participantaccess.EnrollmentRefusal
import com.openlattice.chronicle.services.participantaccess.ParticipantFormAccessService
import com.openlattice.chronicle.services.apikeys.ApiKeyService
import com.openlattice.chronicle.services.studies.StudyService
import com.openlattice.chronicle.postgres.ResultSetAdapters
import com.openlattice.chronicle.study.EnrollmentManifest
import com.openlattice.chronicle.study.EnrollmentPreviewResponse
import com.openlattice.chronicle.study.StudyParticipantPolicy
import com.openlattice.chronicle.study.Study
import com.openlattice.chronicle.study.StudySettingType
import com.openlattice.chronicle.sources.AndroidDevice
import com.openlattice.chronicle.sources.IOSDevice
import com.openlattice.chronicle.sources.SourceDevice
import com.openlattice.chronicle.util.RandomDeviceIdUtils
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException
import java.net.URI
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.sql.Connection
import java.util.HexFormat
import java.util.UUID

/** Builds and digest-binds the authoritative disclosure shown before device enrollment. */
public open class EnrollmentManifestService(
    private val studyService: StudyService,
    private val participantFormAccessService: ParticipantFormAccessService,
    configuredPublicOrigin: String,
    private val consentCopyWait: ConsentCopyWait = ConsentCopyWait(),
    private val lockedStudyLoader: (Connection, UUID) -> Study = ::loadLockedStudy,
) {
    private val publicOrigin: String = canonicalHttpsRootOrigin(configuredPublicOrigin)

    /** The manifest an enrolling device of [platform] reviews: that platform's collection projection only. */
    public open fun getPreview(
        studyId: UUID,
        participantId: String,
        enrollmentCode: String,
        platform: CollectionPlatform,
    ): EnrollmentPreviewResponse {
        val scope = participantFormAccessService.resolveEnrollmentAccessCode(
            enrollmentCode,
            studyId,
            participantId,
        ) ?: throw invalidEnrollmentCredential()
        return previewFor(scope, platform)
    }

    /**
     * Binds a public invitation to one canonical request. Exact retries are authorized by the
     * durable receipt; any changed header, device body, disclosure, or proposed key is rejected.
     * The enrolling device's platform ([sourceDevice]) chooses the manifest it must have reviewed.
     */
    @Suppress("LongParameterList")
    public open fun authorizeEnrollmentAttempt(
        studyId: UUID,
        participantId: String,
        enrollmentCode: String,
        acceptedManifestDigest: String,
        enrollmentAttemptId: String,
        sourceRandomDeviceId: String,
        sourceDevice: SourceDevice,
        proposedApiKey: String,
    ): EnrollmentAuthorization {
        val parsedAttempt = parseEnrollmentAttempt(
            acceptedManifestDigest,
            enrollmentAttemptId,
            sourceRandomDeviceId,
            proposedApiKey,
        ) ?: return EnrollmentAuthorization.REFUSED
        val scope = participantFormAccessService.resolveEnrollmentAccessCodeForRequest(
            enrollmentCode,
            studyId,
            participantId,
        ) ?: return refusal(enrollmentCode, studyId, participantId, parsedAttempt.attemptId)
        val platform = collectionPlatformOf(sourceDevice)
        val committedBinding = scope.committedBinding
        val acceptedEvidence = if (committedBinding == null) {
            val acceptedPreview = previewFor(scope, platform)
            if (!secureDigestEquals(acceptedPreview.manifestDigest, acceptedManifestDigest)) {
                return EnrollmentAuthorization.STUDY_CHANGED
            }
            consentEvidence(acceptedPreview)
        } else null
        val binding = EnrollmentAttemptBinding(
            attemptId = parsedAttempt.attemptId,
            studyId = studyId,
            participantId = participantId,
            sourceDeviceHash = EnrollmentAttemptDigest.sha256Text(sourceRandomDeviceId),
            randomDeviceId = RandomDeviceIdUtils.deriveRandomDeviceId(studyId, participantId, sourceRandomDeviceId),
            manifestDigest = acceptedManifestDigest,
            requestHash = EnrollmentAttemptDigest.canonicalSourceDeviceHash(sourceDevice),
            proposedApiKeyHash = parsedAttempt.proposedKeyHash,
            enrollmentSettingsVersion = committedBinding?.enrollmentSettingsVersion ?: acceptedEvidence?.settingsVersion,
            enrollmentDisclosureVersion = committedBinding?.enrollmentDisclosureVersion ?: acceptedEvidence?.disclosureVersion,
            enrollmentEnabledSources = committedBinding?.enrollmentEnabledSources ?: acceptedEvidence?.enabledSources,
            enrollmentRequiredSources = committedBinding?.enrollmentRequiredSources ?: acceptedEvidence?.requiredSources,
        )
        var studyChanged = false
        // The first call binds the attempt; each retry while the consent copy is pending is an exact replay.
        val authorized = consentCopyWait.await {
            participantFormAccessService.authorizeEnrollmentAttempt(
                enrollmentCode,
                studyId,
                participantId,
                binding,
            ) { connection, scope ->
                if (acceptedEvidence == null) false else {
                    val lockedPreview = previewFor(scope, platform, lockedStudyLoader(connection, scope.studyId))
                    (secureDigestEquals(lockedPreview.manifestDigest, acceptedManifestDigest) &&
                        consentEvidence(lockedPreview) == acceptedEvidence).also { studyChanged = !it }
                }
            }
        }
        return when {
            authorized -> EnrollmentAuthorization.AUTHORIZED
            studyChanged -> EnrollmentAuthorization.STUDY_CHANGED
            else -> refusal(enrollmentCode, studyId, participantId, parsedAttempt.attemptId)
        }
    }

    /**
     * Why the invitation does not admit this attempt: a cancel ended it, another attempt already used the code (the
     * likely cause when a phone retries with a fresh attempt), or the credential is invalid, revoked or expired.
     */
    private fun refusal(enrollmentCode: String, studyId: UUID, participantId: String, attemptId: UUID): EnrollmentAuthorization =
        when (participantFormAccessService.enrollmentRefusal(enrollmentCode, studyId, participantId, attemptId)) {
            EnrollmentRefusal.CANCELLED -> EnrollmentAuthorization.CANCELLED
            EnrollmentRefusal.CODE_ALREADY_USED -> EnrollmentAuthorization.CODE_ALREADY_USED
            null -> EnrollmentAuthorization.REFUSED
        }

    private fun parseEnrollmentAttempt(
        acceptedManifestDigest: String,
        enrollmentAttemptId: String,
        sourceRandomDeviceId: String,
        proposedApiKey: String,
    ): ParsedEnrollmentAttempt? {
        if (!EnrollmentManifestDigest.isDigest(acceptedManifestDigest) || sourceRandomDeviceId.isBlank()) return null
        val attemptId = EnrollmentAttemptDigest.parseCanonicalUuid(enrollmentAttemptId) ?: return null
        val proposedKeyHash = ApiKeyService.proposedMobileApiKeyHash(proposedApiKey) ?: return null
        return ParsedEnrollmentAttempt(attemptId, proposedKeyHash)
    }

    private fun previewFor(scope: EnrollmentAccessCodeScope, platform: CollectionPlatform): EnrollmentPreviewResponse =
        previewFor(scope, platform, studyService.getStudy(scope.studyId))

    private fun previewFor(scope: EnrollmentAccessCodeScope, platform: CollectionPlatform, study: Study): EnrollmentPreviewResponse {
        val policy = (study.settings[StudySettingType.ParticipantPolicy] as? StudyParticipantPolicy)
            ?.validate()
            ?: throw incompleteEnrollmentConfiguration("participant policy")
        val studySettings = collectionSettingsForFeatures(study.settings, study.modules.keys.map { it.name }.toSet(
            ))[StudySettingType.DataCollection] as? CollectionSettings
            ?: throw incompleteEnrollmentConfiguration("versioned DataCollection settings")
        validateClientSupportedCollectionPolicy(studySettings)
        // Enrollment seeds the same study-wide options as a settings refresh, including on the locked recheck.
        val hours = study.settings.silenceForm().silentAfterHours
        val original = study.settings.originalChronicle()
        val collectionSettings = when (val projection = studySettings.projection(platform)) {
            is AndroidCollectionSettings -> projection.copy(silentAfterHours = hours, originalChronicle = original)
            is IosCollectionSettings -> projection.copy(silentAfterHours = hours, originalChronicle = original)
        }
        val manifest = EnrollmentManifest(
            serverOrigin = publicOrigin,
            studyId = scope.studyId,
            participantId = scope.participantId,
            studyTitle = study.title,
            studyDescription = study.description,
            participantPolicy = policy,
            collectionSettings = collectionSettings,
            settingsVersion = collectionSettings.settingsVersion,
            issuedAt = scope.issuedAt,
            expiresAt = scope.expiresAt,
            withdrawalMode = study.settings.withdrawal().mode,
        )
        return EnrollmentPreviewResponse(manifest, EnrollmentManifestDigest.compute(manifest))
    }

    private fun consentEvidence(preview: EnrollmentPreviewResponse): EnrollmentConsentEvidence {
        val sources = preview.manifest.collectionSettings.sources
        return EnrollmentConsentEvidence(
            settingsVersion = preview.manifest.settingsVersion,
            disclosureVersion = preview.manifest.participantPolicy.version,
            enabledSources = sources.filterValues { it.enabled }.keys.toCollection(LinkedHashSet()),
            requiredSources = sources.filter { (source, setting) -> source.consentGated && setting.enabled && setting.required }
                .keys.toCollection(LinkedHashSet()),
        )
    }

    /** The platform whose sources an enrolling device decides: its device class, never a header. */
    private fun collectionPlatformOf(sourceDevice: SourceDevice): CollectionPlatform = when (sourceDevice) {
        is AndroidDevice -> CollectionPlatform.android
        is IOSDevice -> CollectionPlatform.ios
        else -> throw IllegalArgumentException("${sourceDevice.javaClass.simpleName} is not a supported device")
    }

    private fun secureDigestEquals(first: String, second: String): Boolean = MessageDigest.isEqual(
        first.toByteArray(StandardCharsets.US_ASCII),
        second.toByteArray(StandardCharsets.US_ASCII),
    )

    private fun invalidEnrollmentCredential(): ResponseStatusException =
        ResponseStatusException(HttpStatus.UNAUTHORIZED, Messages.get("error.enrollment.credentialInvalid"))

    private fun incompleteEnrollmentConfiguration(missing: String): ResponseStatusException =
        ResponseStatusException(
            HttpStatus.CONFLICT,
            Messages.format("error.enrollment.configurationMissing", missing),
        )

    private fun canonicalHttpsRootOrigin(configured: String): String {
        val parsed = runCatching { URI(configured.trim()) }.getOrNull()
        require(
            parsed != null &&
                parsed.isAbsolute &&
                parsed.scheme.equals("https", ignoreCase = true) &&
                !parsed.host.isNullOrBlank() &&
                parsed.userInfo == null &&
                (parsed.path.isNullOrEmpty() || parsed.path == "/") &&
                (parsed.port == -1 || parsed.port in 1..65535) &&
                parsed.query == null &&
                parsed.fragment == null,
        ) {
            "Chronicle public base URL must be an HTTPS root origin without credentials, path, query, or fragment"
        }
        return URI(
            "https",
            null,
            parsed.host.lowercase(),
            parsed.port,
            null,
            null,
            null,
        ).toASCIIString()
    }
}

private data class EnrollmentConsentEvidence(
    val settingsVersion: Int,
    val disclosureVersion: String,
    val enabledSources: Set<CollectionSource>,
    val requiredSources: Set<CollectionSource>,
)

private data class ParsedEnrollmentAttempt(
    val attemptId: UUID,
    val proposedKeyHash: String,
)

internal object EnrollmentAttemptDigest {
    private val canonicalUuid = Regex(
        "^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$",
    )
    @Suppress("DEPRECATION")
    private val mapper = ObjectMappers.getJsonMapper().copy().apply {
        configure(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY, true)
        configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true)
        configure(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS, false)
    }

    fun parseCanonicalUuid(value: String): UUID? =
        value.takeIf(canonicalUuid::matches)?.let { runCatching { UUID.fromString(it) }.getOrNull() }

    fun sha256Text(value: String): String = sha256(value.toByteArray(StandardCharsets.UTF_8))

    fun canonicalSourceDeviceHash(sourceDevice: SourceDevice): String = sha256(mapper.writeValueAsBytes(sourceDevice))

    private fun sha256(bytes: ByteArray): String = HexFormat.of().formatHex(
        MessageDigest.getInstance("SHA-256").digest(bytes),
    )
}

internal fun loadLockedStudy(connection: Connection, studyId: UUID): Study {
    // ResultSetAdapters.study expects the organization_ids projection used by StudyService queries.
    // Enrollment manifests do not consume organization membership, so project a typed empty set while
    // retaining a row lock on the authoritative studies row.
    val columns = if (StorageLayout.isModern(connection)) MODERN_STUDY_COLUMNS else "studies.*"
    val sql = """
        SELECT $columns, ARRAY[]::uuid[] AS organization_ids
        FROM studies
        WHERE study_id = ?
        FOR SHARE OF studies
    """.trimIndent()
    return connection.prepareStatement(sql).use { statement ->
        statement.setObject(1, studyId)
        statement.executeQuery().use { resultSet ->
            if (!resultSet.next()) {
                throw ResponseStatusException(HttpStatus.CONFLICT, Messages.get("error.enrollment.configurationUnavailable"))
            }
            ResultSetAdapters.study(resultSet)
        }
    }
}

/** Canonical JSON SHA-256 contract; clients store and echo this server-issued digest. */
internal object EnrollmentManifestDigest {
    private val digestPattern = Regex("^[0-9a-f]{64}$")
    @Suppress("DEPRECATION")
    private val mapper = ObjectMappers.getJsonMapper().copy().apply {
        configure(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY, true)
        configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true)
        configure(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS, false)
    }

    fun compute(manifest: EnrollmentManifest): String = HexFormat.of().formatHex(
        MessageDigest.getInstance("SHA-256").digest(mapper.writeValueAsBytes(canonicalizeSets(manifest))),
    )

    fun isDigest(value: String): Boolean = digestPattern.matches(value)

    /** Jackson preserves Set iteration order, so normalize only fields whose contract is explicitly set-valued. */
    private fun canonicalizeSets(manifest: EnrollmentManifest): EnrollmentManifest =
        manifest.copy(collectionSettings = when (val settings = manifest.collectionSettings) {
            is AndroidCollectionSettings -> settings.copy(sources = settings.sources.entries
                .sortedBy { (source, _) -> source.id }
                .associate { (source, setting) ->
                    source to setting.copy(
                        healthConnectRecordTypes = setting.healthConnectRecordTypes
                            ?.sortedBy { recordType -> recordType.id }?.toCollection(LinkedHashSet()),
                        sensorPolicy = setting.sensorPolicy?.let { policy ->
                            policy.copy(sensors = policy.sensors.sortedBy { sensor -> sensor.name }.toCollection(LinkedHashSet()))
                        },
                    )
                })
            is IosCollectionSettings -> settings.copy(sources = settings.sources.entries
                .sortedBy { (source, _) -> source.id }
                .associate { (source, setting) ->
                    source to setting.copy(
                        healthKitQuantityTypes = setting.healthKitQuantityTypes
                            ?.sortedBy { type -> type.identifier }?.toCollection(LinkedHashSet()),
                    )
                })
        })
}

/**
 * An enroll request's verdict. STUDY_CHANGED: the study the participant reviewed is no longer the study (the digest
 * differs); the invitation stays live, so opening it again shows the current study. CANCELLED: a cancel (dashboard or
 * phone) ended this attempt; the participant stays as they were.
 */
public enum class EnrollmentAuthorization { AUTHORIZED, REFUSED, CODE_ALREADY_USED, STUDY_CHANGED, CANCELLED }

/** An enroll answered with an `EnrollmentAttemptContracts` code the phone acts on. */
public class EnrollmentAttemptEndedException(status: HttpStatus, reason: String, public val code: String) :
    ResponseStatusException(status, reason)
