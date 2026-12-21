package com.openlattice.chronicle.services.studies

import com.openlattice.chronicle.android.DiscardedRow
import com.openlattice.chronicle.android.UploadReceipt
import com.openlattice.chronicle.collection.sourceDecisionSurvives
import com.openlattice.chronicle.storage.CollectionDecisionHistory
import com.openlattice.chronicle.storage.CollectionDecisionRepository
import com.openlattice.chronicle.storage.CollectionHistoryIncomplete
import com.openlattice.chronicle.storage.DeviceCollectionSettingsSnapshot
import com.openlattice.chronicle.storage.DeletionStudyFence
import com.openlattice.chronicle.storage.ParticipantCollectionGate
import com.openlattice.chronicle.collection.ParticipantConsentState
import com.openlattice.chronicle.storage.decodeCollectionSources
import com.openlattice.chronicle.storage.encodeCollectionSources

import com.openlattice.chronicle.collection.AndroidCollectionAcknowledgment
import com.openlattice.chronicle.collection.AndroidFlavour
import com.openlattice.chronicle.collection.IosBuild
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.collection.DeviceCollectionCapability
import com.openlattice.chronicle.collection.IosCollectionAcknowledgment
import com.openlattice.chronicle.collection.IosCollectionSource
import com.openlattice.chronicle.collection.CollectionAcknowledgmentEntry
import com.openlattice.chronicle.collection.CollectionPlatform
import com.openlattice.chronicle.collection.CollectionSettings
import com.openlattice.chronicle.collection.CollectionSource
import com.openlattice.chronicle.collection.HealthConnectRecordType
import com.openlattice.chronicle.collection.ConsentTrigger
import com.openlattice.chronicle.collection.PlatformCollectionAcknowledgment
import com.openlattice.chronicle.services.enrollment.loadLockedStudy
import com.openlattice.chronicle.services.participantaccess.lockDeviceEvidence
import com.openlattice.chronicle.sources.SourceDeviceType
import com.openlattice.chronicle.storage.ChroniclePostgresTables.Companion.PARTICIPANT_COLLECTION_ACKNOWLEDGMENT
import com.openlattice.chronicle.storage.PostgresColumns.Companion.ACKNOWLEDGED_AT
import com.openlattice.chronicle.storage.PostgresColumns.Companion.ACKNOWLEDGED_MODULES
import com.openlattice.chronicle.storage.PostgresColumns.Companion.APP_VERSION
import com.openlattice.chronicle.storage.PostgresColumns.Companion.AUDIT_ENTRY_ID
import com.openlattice.chronicle.storage.PostgresColumns.Companion.COLLECTION_BUILD
import com.openlattice.chronicle.storage.PostgresColumns.Companion.COLLECTION_PLATFORM
import com.openlattice.chronicle.storage.PostgresColumns.Companion.COLLECTION_TRIGGER
import com.openlattice.chronicle.storage.PostgresColumns.Companion.DECISION_SEQ
import com.openlattice.chronicle.storage.PostgresColumns.Companion.DECLINED_MODULES
import com.openlattice.chronicle.storage.PostgresColumns.Companion.DISCLOSURE_VERSION
import com.openlattice.chronicle.storage.PostgresColumns.Companion.EVIDENCE_ACCESS_CODE_ID
import com.openlattice.chronicle.storage.PostgresColumns.Companion.EVIDENCE_API_KEY_ID
import com.openlattice.chronicle.storage.PostgresColumns.Companion.MANIFEST_DIGEST
import com.openlattice.chronicle.storage.PostgresColumns.Companion.PARTICIPANT_ID
import com.openlattice.chronicle.storage.PostgresColumns.Companion.RECORDED_AT
import com.openlattice.chronicle.storage.PostgresColumns.Companion.SETTINGS_VERSION
import com.openlattice.chronicle.storage.PostgresColumns.Companion.SOURCE_RANDOM_DEVICE_ID
import com.openlattice.chronicle.storage.PostgresColumns.Companion.STUDY_ID
import com.openlattice.chronicle.storage.PostgresColumns.Companion.UNAVAILABLE_MODULES
import com.openlattice.chronicle.storage.PinnedPlatformConnection
import com.openlattice.chronicle.storage.MobileCoverage
import com.openlattice.chronicle.storage.withTransaction
import com.openlattice.chronicle.storage.StorageResolver
import com.openlattice.chronicle.storage.rls.RLSConnectionCustomizer
import com.openlattice.chronicle.study.StudyParticipantPolicy
import com.openlattice.chronicle.study.StudySettingType
import com.openlattice.chronicle.util.RandomDeviceIdUtils
import com.openlattice.chronicle.util.LogSanitizer
import org.slf4j.LoggerFactory
import java.nio.charset.StandardCharsets
import java.sql.Connection
import java.sql.ResultSet
import java.time.Duration
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import com.openlattice.chronicle.storage.StorageLayout
import com.openlattice.chronicle.storage.prepareCredentialStatement
import java.security.MessageDigest
import com.openlattice.chronicle.storage.ParticipantPurgeCutoff
import java.util.HexFormat
import java.util.Base64
import java.util.UUID

/** Server-derived evidence used to validate one participant collection decision. */
public data class CollectionAcknowledgmentAuthority(
    val accessCodeId: UUID,
    val apiKeyId: UUID,
    val enrollmentManifestDigest: String,
    val enrollmentSettingsVersion: Int,
    val enrollmentDisclosureVersion: String,
    val enrollmentEnabledSources: Set<CollectionSource>,
    val enrollmentRequiredSources: Set<CollectionSource>,
    val latestSettingsVersion: Int,
    val immutableDisclosureVersion: String,
    val decisionSettingsVersion: Int,
    /** Enabled sources of both platforms at the cited revision; a decision names only its own platform's. */
    val decisionEnabledSources: Set<CollectionSource>,
    val decisionRequiredSources: Set<CollectionSource>,
    /** The enrolled device's platform, null when enrollment recorded no device; a decision names only its sources. */
    val devicePlatform: CollectionPlatform?,
)

/** Raised when the atomic recheck finds collection halted after the cheap upload gate passed. */
public class CollectionHaltedException(
    public val studyId: UUID,
    public val participantId: String,
    public val randomDeviceId: UUID,
) : RuntimeException("Required collection consent is unresolved")

/** The batch must wait for the acknowledgment it cites before any rows or fields can be settled. */
public class CollectionDecisionPendingException : RuntimeException("Collection decision has not been recorded")

/**
 * The acknowledgment itself can never be accepted: its evidence contradicts the enrollment receipt, the issued settings
 * ledger or the decision already recorded under its sequence. Its 400 carries the ack-rejected code, the only refusal
 * the phone answers by dropping the queued acknowledgment; every other failure (request, study, enrollment or server
 * state) is a plain [IllegalArgumentException] and keeps it queued.
 */
public class CollectionAcknowledgmentRejectedException(message: String) : IllegalArgumentException(message)

/** [require] for a rule of the acknowledgment's own evidence. */
private inline fun requireAcceptable(value: Boolean, lazyMessage: () -> String) {
    if (!value) throw CollectionAcknowledgmentRejectedException(lazyMessage())
}

internal typealias IssuedCollectionDecisionState = com.openlattice.chronicle.collection.IssuedCollectionDecisionState
internal typealias IssuedCollectionDecision = com.openlattice.chronicle.collection.IssuedCollectionDecision

/** Internal only. The stored revision contains the complete study configuration. */
internal class RecordedAcknowledgment(
    val entry: CollectionAcknowledgmentEntry,
    val receipt: CollectionAcknowledgmentReceipt?,
    val revision: PublishedCollectionRevision?,
    val recoveryToken: String? = null,
    val retryReceiptSha256: String? = null,
)

private data class AcknowledgmentPersistenceContext(
    val studyId: UUID,
    val participantId: String,
    val sourceRandomDeviceId: String,
    val randomDeviceId: UUID,
    val apiKeyId: UUID,
    val entryId: UUID = UUID.randomUUID(),
    val recordedAt: OffsetDateTime = OffsetDateTime.now(),
)

/**
 * Persists an append-only consent trail only after comparing client evidence with the exact
 * authenticated key's enrollment receipt, an immutable issued settings revision, and the locked latest study state.
 */
public open class ParticipantCollectionAcknowledgmentService(
    private val storageResolver: StorageResolver,
    private val authorityLoader: (
        Connection,
        UUID,
        String,
        UUID,
        UUID,
        Int,
    ) -> CollectionAcknowledgmentAuthority = ::loadCollectionAcknowledgmentAuthority,
    private val enrollmentReplayLoader: (
        Connection,
        UUID,
        UUID,
    ) -> CollectionAcknowledgmentEntry? = ::loadEnrollmentAcknowledgment,
) {
    internal companion object {
        private val logger = LoggerFactory.getLogger(ParticipantCollectionAcknowledgmentService::class.java)

        internal val ACK_COLUMNS = listOf(
            AUDIT_ENTRY_ID, STUDY_ID, PARTICIPANT_ID, SOURCE_RANDOM_DEVICE_ID,
            ACKNOWLEDGED_MODULES, ACKNOWLEDGED_AT, RECORDED_AT, APP_VERSION,
            SETTINGS_VERSION, DECLINED_MODULES, UNAVAILABLE_MODULES,
            COLLECTION_TRIGGER, DISCLOSURE_VERSION, MANIFEST_DIGEST, DECISION_SEQ,
            COLLECTION_PLATFORM, COLLECTION_BUILD,
        ).joinToString(", ") { it.name }

        internal fun acknowledgmentColumns(modern: Boolean): String = if (modern) {
            ACK_COLUMNS.replace(RECORDED_AT.name, "received_at AS recorded_at") +
                ", acknowledged_ns, acknowledged_offset_seconds"
        } else "$ACK_COLUMNS, NULL AS acknowledged_ns, NULL AS acknowledged_offset_seconds"

        private fun insertAckSql(modern: Boolean, signed: Boolean, recovered: Boolean): String = """
            INSERT INTO ${PARTICIPANT_COLLECTION_ACKNOWLEDGMENT.name} (
                ${if (modern) ACK_COLUMNS.replace(RECORDED_AT.name, "received_at") else ACK_COLUMNS},
                ${EVIDENCE_ACCESS_CODE_ID.name}, ${EVIDENCE_API_KEY_ID.name}
                ${if (modern) ", acknowledged_ns, acknowledged_offset_seconds, receipt_provenance" else ""}
                ${if (signed) ", signing_key_id, signing_generation, receipt_signature" else ""}
            ) VALUES (?, ?, ?, ?, ?::jsonb, ?, ?, ?, ?, ?::jsonb, ?::jsonb, ?, ?, ?, ?, ?, ?, ?, ?
                ${if (recovered) ", ?, ?, 3, ?, ?, ?" else if (signed) ", ?, ?, 2, ?, ?, ?" else if (modern) ", ?, ?, 1" else ""})
            ${if (modern) "RETURNING ${acknowledgmentColumns(modern)}" else ""}
        """.trimIndent()

        private fun selectAckBySeqSql(modern: Boolean): String = """
            SELECT ${acknowledgmentColumns(modern)} FROM ${PARTICIPANT_COLLECTION_ACKNOWLEDGMENT.name}
            WHERE ${EVIDENCE_API_KEY_ID.name} = ? AND ${DECISION_SEQ.name} = ?
        """.trimIndent()

        private val NEXT_DECISION_SEQ_SQL = """
            SELECT COALESCE(max(${DECISION_SEQ.name}), 0) + 1 FROM ${PARTICIPANT_COLLECTION_ACKNOWLEDGMENT.name}
            WHERE ${EVIDENCE_API_KEY_ID.name} = ?
        """.trimIndent()

        private fun selectAckHistorySql(modern: Boolean): String = """
            SELECT ${acknowledgmentColumns(modern)}
            FROM ${PARTICIPANT_COLLECTION_ACKNOWLEDGMENT.name}
            WHERE ${STUDY_ID.name} = ?
            ORDER BY ${RECORDED_AT.name} DESC
            LIMIT ? OFFSET ?
        """.trimIndent()
    }

    public fun collectionSettingsForDevice(studyId: UUID): CollectionSettings? =
        storageResolver.getPlatformStorage().connection.use { connection ->
            RLSConnectionCustomizer.withAdminContext(connection) { CollectionSettingsRepository(connection).forDevice(studyId) }
        }

    /** Only the already-public collection projection leaves this existing privileged repository scope. */
    internal fun collectionSettingsSnapshotForDevice(studyId: UUID): DeviceCollectionSettingsSnapshot? =
        storageResolver.getPlatformStorage().connection.use { connection ->
            RLSConnectionCustomizer.withAdminContext(connection) {
                CollectionSettingsRepository(connection).forDeviceSnapshot(studyId)
            }
        }

    /** Each participant's consent standing, read by the gate that admits their uploads. */
    public open fun consentStates(studyId: UUID, participantIds: Collection<String>): Map<String, ParticipantConsentState> =
        storageResolver.getPlatformStorage().connection.use { connection ->
            RLSConnectionCustomizer.withAdminContext(connection) {
                val gate = ParticipantCollectionGate(connection)
                participantIds.mapNotNull { id -> gate.consentState(studyId, id)?.let { id to it } }.toMap()
            }
        }

    public fun recordAcknowledgment(
        studyId: UUID,
        participantId: String,
        sourceRandomDeviceId: String,
        apiKeyId: UUID,
        acknowledgment: PlatformCollectionAcknowledgment,
    ): CollectionAcknowledgmentEntry =
        recordDecision(studyId, participantId, sourceRandomDeviceId, apiKeyId, acknowledgment, includeRecovery = false).entry

    /** Acquire the activated signer inside the transaction. A retry never signs again. */
    internal fun recordDecision(
        studyId: UUID,
        participantId: String,
        sourceRandomDeviceId: String,
        apiKeyId: UUID,
        acknowledgment: PlatformCollectionAcknowledgment,
        includeRecovery: Boolean,
        provider: ((Connection) -> CollectionAcknowledgmentSigningBundle)? = ReceiptAuthority::current,
    ): RecordedAcknowledgment {
        val requestedSettingsVersion = requireAuthoritativeEvidence(acknowledgment)
        val context = AcknowledgmentPersistenceContext(
            studyId = studyId,
            participantId = participantId,
            sourceRandomDeviceId = sourceRandomDeviceId,
            randomDeviceId = RandomDeviceIdUtils.deriveRandomDeviceId(studyId, participantId, sourceRandomDeviceId),
            apiKeyId = apiKeyId,
        )
        val result = persistAcknowledgment(context, acknowledgment, requestedSettingsVersion, includeRecovery, provider)
        logger.info(
            "Recorded {} collection decision {} for study {} with {} accepted, {} declined, {} unavailable",
            acknowledgment.platform,
            LogSanitizer.stableFingerprint(result.entry.id.toString(), prefix = "acknowledgment"),
            LogSanitizer.stableFingerprint(studyId.toString(), prefix = "study"),
            acknowledgment.acknowledgedSources.size,
            acknowledgment.declinedSources.size,
            acknowledgment.unavailableSources.size,
        )
        return result
    }

    /**
     * Returns whether this enrollment generation has explicitly declined a currently required
     * source. The same
     * per-device advisory lock used by acknowledgment persistence gives the upload gate a
     * deterministic ordering point.
     */
    public open fun isCollectionHalted(
        studyId: UUID,
        participantId: String,
        randomDeviceId: UUID,
        beforeUpload: Boolean = false,
    ): Boolean = withLockedDeviceEvidence(studyId, randomDeviceId) { connection ->
        currentlyConsentedSources(connection, studyId, participantId, randomDeviceId, emptySet(), beforeUpload) == null
    }

    /**
     * Runs [write] with the upload's authorization, atomically with the halt predicate. The one upload rule: a batch
     * is judged by the settings revision ([settingsVersion]) and the decision sequence
     * the phone stamped at capture, never by a time. A batch without them is judged at the latest revision by every
     * recorded decision. A standing required decline, an unissued revision or an unavailable participant refuses the
     * whole write ([CollectionHaltedException], 403). An unrecorded sequence defers the whole batch
     * ([CollectionDecisionPendingException], 400 DECISION_UNKNOWN) before any source can be accepted or discarded.
     * A gap affecting a required or uploaded source defers even known captures with a retryable 503.
     * With [allowPartial] false the write is refused unless every source is accepted. Every upload names its own
     * sources in [uploadSources]; a source of another platform than the device decided on is never accepted.
     *
     * [isCollectionHalted] is a cheap fast-fail that commits and releases its lock before the caller writes. This
     * opens one transaction, takes the per-device advisory lock that [persistAcknowledgment] also takes, evaluates the
     * rule on that connection, and pins the connection so [write] joins the same transaction. A settings revision must
     * `UPDATE studies`, which blocks on the `FOR SHARE` row lock taken while reading the latest settings.
     */
    public open fun <T> withCollectionUploadRecheck(
        request: CollectionUploadRequest, uploadSources: Set<CollectionSource>, allowPartial: Boolean,
        allowQueuedCaptures: Boolean = true,
        write: (CollectionUploadAuthorization) -> T,
    ): T = uploadRecheck(request, uploadSources, allowPartial, allowQueuedCaptures,
        admits = { allowPartial || it.acceptedSources.containsAll(uploadSources) }, write)

    /**
     * An operational report that belongs to several sources at once (the hardware-sensor list belongs to every hardware
     * sensor): written, under the same atomic rules as [withCollectionUploadRecheck], when the device accepts at least
     * one of [anyOf]; refused ([CollectionHaltedException]) when it accepts none of them.
     */
    public open fun <T> withAnySourceUploadRecheck(
        request: CollectionUploadRequest, anyOf: Set<CollectionSource>, allowQueuedCaptures: Boolean,
        write: (CollectionUploadAuthorization) -> T,
    ): T = uploadRecheck(request, anyOf, allowPartial = false, allowQueuedCaptures,
        admits = { authorization -> authorization.acceptedSources.any { it in anyOf } }, write)

    private fun <T> uploadRecheck(
        request: CollectionUploadRequest, uploadSources: Set<CollectionSource>, allowPartial: Boolean,
        allowQueuedCaptures: Boolean,
        admits: (CollectionUploadAuthorization) -> Boolean,
        write: (CollectionUploadAuthorization) -> T,
    ): T = withCollectionWrite(request.studyId, request.randomDeviceId) { connection ->
        val (studyId, participantId, randomDeviceId) = request
        val halted = { CollectionHaltedException(studyId, participantId, randomDeviceId) }
        val authorization = RLSConnectionCustomizer.withRestoredAdminTransactionContext(connection) {
            if (request.apiKeyId != null && !isLiveUploadKey(connection, request)) throw halted()
            if (!ParticipantCollectionGate(connection).isUploadActive(studyId, participantId, allowQueuedCaptures)) {
                throw halted()
            }
            val settings = CollectionSettingsRepository(connection)
            val latest = settings.latest(studyId) ?: throw halted()
            val revisions = settings.through(studyId, latest.settingsVersion)
            // The device lock and idx_api_keys_active_mobile keep this history on the one live key checked above.
            val history = CollectionDecisionRepository(connection).history(studyId, participantId, randomDeviceId)
            val captured = request.captureSettings(latest, revisions, history, uploadSources)
            if (collectionIsHalted(latest, revisions, history.platforms, history.current())) throw halted()
            val decisions = history.current(request.decisionSeq)
            val result = collectionUploadAuthorization(captured, revisions, history.platforms, decisions, uploadSources)
            if (allowPartial && request.discardedRowSources(result.discardedSources).isNotEmpty() && StorageLayout.isModern(connection)) {
                result.proveDiscards(request, captured, revisions, history)
            } else {
                if (allowPartial && history.isEmpty()) throw halted()
                result
            }
        }
        if (!admits(authorization)) throw halted()
        write(authorization)
    }

    private fun isLiveUploadKey(connection: Connection, request: CollectionUploadRequest): Boolean =
        connection.prepareCredentialStatement("""
            SELECT 1 FROM api_keys
            WHERE key_id = ? AND study_id = ? AND participant_id = ? AND random_device_id = ?
              AND NOT revoked AND expires_at > now()
        """.trimIndent()).use { statement ->
            statement.setObject(1, request.apiKeyId)
            statement.setObject(2, request.studyId)
            statement.setString(3, request.participantId)
            statement.setObject(4, request.randomDeviceId)
            statement.executeQuery().use { it.next() }
        }

    public open fun <T> withHealthUploadRecheck(request: CollectionUploadRequest, write: (AuthorizedHealthScope) -> T): T =
        withCollectionUploadRecheck(request, setOf(AndroidCollectionSource.HEALTH_CONNECT), allowPartial = false) { authorization ->
            write(AuthorizedHealthScope(request.studyId, request.participantId, request.randomDeviceId, authorization.healthConnectRecordTypes))
        }

    private fun <T> withCollectionWrite(studyId: UUID, randomDeviceId: UUID, write: (Connection) -> T): T {
        val dataSource = storageResolver.getPlatformStorage()
        return dataSource.connection.use { connection ->
            connection.withTransaction {
                DeletionStudyFence.shared(connection, studyId)
                lockDeviceEvidence(connection, randomDeviceId)
                PinnedPlatformConnection.committing(dataSource, connection) {
                    MobileCoverage.afterUpload(dataSource)
                    write(connection)
                }
            }
        }
    }

    private fun persistAcknowledgment(
        context: AcknowledgmentPersistenceContext,
        acknowledgment: PlatformCollectionAcknowledgment,
        requestedSettingsVersion: Int,
        includeRecovery: Boolean,
        provider: ((Connection) -> CollectionAcknowledgmentSigningBundle)?,
    ): RecordedAcknowledgment = withLockedDeviceEvidence(context.studyId, context.randomDeviceId, acknowledgment = true) { connection ->
        val authority = authorityLoader(
            connection,
            context.studyId,
            context.participantId,
            context.randomDeviceId,
            context.apiKeyId,
            requestedSettingsVersion,
        )
        validateAcknowledgment(acknowledgment, authority)
        val signer = if (provider != null && StorageLayout.isModern(connection)) provider(connection) else null
        // The phone's decision sequence identifies a retried acknowledgment; a client that sends none gets the next.
        val existing = acknowledgment.decisionSeq?.let { loadAcknowledgmentBySeq(connection, authority.apiKeyId, it) }
            ?: if (acknowledgment.trigger == ConsentTrigger.ENROLLMENT) {
                enrollmentReplayLoader(connection, authority.accessCodeId, authority.apiKeyId)
            } else {
                null
            }
        val entry = if (existing != null) {
            validateExactReplay(
                existing, context.studyId, context.participantId, context.sourceRandomDeviceId, acknowledgment,
                connection,
            )
            existing
        } else {
            val decisionSeq = acknowledgment.decisionSeq ?: nextDecisionSeq(connection, authority.apiKeyId)
            insertAcknowledgment(connection, context, acknowledgment, decisionSeq, authority, signer)
        }
        if (signer == null) RecordedAcknowledgment(entry, null, null)
        else verifiedDecision(connection, entry, authority, signer, includeRecovery)
    }

    private fun verifiedDecision(
        connection: Connection,
        entry: CollectionAcknowledgmentEntry,
        authority: CollectionAcknowledgmentAuthority,
        signer: CollectionAcknowledgmentSigningBundle,
        includeRecovery: Boolean,
    ): RecordedAcknowledgment = connection.prepareStatement("""
        SELECT signing_key_id, signing_generation, receipt_signature
        FROM public.participant_collection_acknowledgment
        WHERE id = ? AND evidence_access_code_id = ? AND evidence_api_key_id = ? AND receipt_provenance IN (2, 3)
    """.trimIndent()).use { statement ->
        statement.setObject(1, entry.id)
        statement.setObject(2, authority.accessCodeId)
        statement.setObject(3, authority.apiKeyId)
        statement.executeQuery().use { rows ->
            if (!rows.next()) throw ReceiptAuthorityUnavailable()
            // A changed or missing publication must not produce a replacement proof.
            val revision = PublishedCollectionRevision.load(connection, entry)
            val digest = revision.digestFor(entry)
            val proof = CollectionAcknowledgmentReceipt(
                rows.getObject("signing_key_id", UUID::class.java), rows.getLong("signing_generation"), digest,
                Base64.getUrlEncoder().withoutPadding().encodeToString(rows.getBytes("receipt_signature")),
            )
            check(signer.verify(proof, entry, authority.accessCodeId, authority.apiKeyId, digest)) {
                "The recorded decision could not be verified"
            }
            val token = if (includeRecovery) {
                signer.recovery.seal(entry, proof, revision, authority.accessCodeId, authority.apiKeyId)
            } else null
            RecordedAcknowledgment(entry, proof, revision, token)
        }
    }

    /**
     * Repair one decision against an existing revision and its independent signature record.
     * Permission to retry requires a second check of the entire history after the repair.
     */
    internal fun restoreDecision(
        request: CollectionUploadRequest,
        token: String,
        platform: CollectionPlatform,
        provider: (Connection) -> CollectionAcknowledgmentSigningBundle = ReceiptAuthority::current,
    ): RecordedAcknowledgment = withLockedDeviceEvidence(request.studyId, request.randomDeviceId, acknowledgment = true) { connection ->
        val key = requireNotNull(request.apiKeyId)
        val seq = requireNotNull(request.decisionSeq)
        val version = requireNotNull(request.settingsVersion)
        require(StorageLayout.isModern(connection) && seq > 0 && isLiveUploadKey(connection, request))
        val authority = authorityLoader(connection, request.studyId, request.participantId, request.randomDeviceId, key, version)
        val signer = provider(connection)
        val original = signer.recovery.open(token, authority.accessCodeId, key)
        val entry = original.entry
        val expected = requireNotNull(original.receipt)
        requireAcceptable(authority.apiKeyId == key && entry.platform == platform &&
            entry.studyId == request.studyId && entry.participantId == request.participantId &&
            entry.decisionSeq == seq && entry.settingsVersion == version &&
            RandomDeviceIdUtils.deriveRandomDeviceId(entry.studyId, entry.participantId, entry.sourceRandomDeviceId) == request.randomDeviceId &&
            PublishedCollectionRevision.load(connection, entry).content == original.revision?.content) {
            "Decision receipt differs from the approved enrollment, sequence or revision"
        }
        val ack = entry.originalDecision()
        validateAcknowledgment(ack, authority)
        val signature = Base64.getUrlDecoder().decode(expected.signature)
        val commitment = MessageDigest.getInstance("SHA-256").digest(signature)
        requireAcceptable(MessageDigest.isEqual(commitment, ReceiptAuthority.decisionDigest(connection, entry))) {
            "Decision signature differs from the independent history"
        }
        val existing = loadAcknowledgmentBySeq(connection, key, seq)
        val stored = existing ?: insertAcknowledgment(connection, AcknowledgmentPersistenceContext(
            entry.studyId, entry.participantId, entry.sourceRandomDeviceId, request.randomDeviceId, key, entry.id, entry.recordedAt,
        ), ack, seq, authority, signer, expected)
        requireAcceptable(stored == entry) { "Conflicting collection decision" }
        val verified = verifiedDecision(connection, stored, authority, signer, false)
        requireAcceptable(verified.receipt == expected) { "Conflicting decision proof" }
        if (!canRetry(connection, request, authority, platform, signer)) verified
        else RecordedAcknowledgment(stored, expected, verified.revision, retryReceiptSha256 =
            HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(token.toByteArray(StandardCharsets.UTF_8))))
    }

    /** No payload or capture revision is supplied here. This admits an ordinary retry only.
     * The enrollment, participant, device, study and deletion locks remain held through commit.
     */
    private fun canRetry(
        db: Connection, request: CollectionUploadRequest, authority: CollectionAcknowledgmentAuthority,
        platform: CollectionPlatform, signer: CollectionAcknowledgmentSigningBundle,
    ): Boolean {
        val (study, participant) = request
        if (request.settingsVersion == null || request.decisionSeq == null || authority.devicePlatform != platform) return false
        if (!ParticipantCollectionGate(db).isUploadActive(study, participant, allowQueuedCaptures = false) ||
            ParticipantPurgeCutoff.load(db, study, participant) != null) return false
        val history = retryHistory(db, request, platform) ?: return false
        return matchesSignedHistory(db, request, authority, signer, history.acknowledgedSequences.size) &&
            retryKeyActive(db, authority.apiKeyId)
    }

    private fun retryHistory(
        db: Connection, request: CollectionUploadRequest, platform: CollectionPlatform,
    ): CollectionDecisionHistory? {
        val (study, participant, device) = request
        val version = checkNotNull(request.settingsVersion)
        val sequence = checkNotNull(request.decisionSeq)
        val settings = CollectionSettingsRepository(db)
        val latest = settings.latest(study) ?: return null
        val ledger = settings.through(study, latest.settingsVersion)
        val cited = ledger.singleOrNull { it.settingsVersion == version } ?: return null
        if (latest != ledger.lastOrNull() || ledger.withIndex().any { (i, item) -> item.settingsVersion != i + 1 }) return null
        val history = CollectionDecisionRepository(db).history(study, participant, device)
        val sequences = history.acknowledgedSequences
        val valid = history.platform == platform && history.acknowledgedVersions[sequence] == version &&
            sequences.all { it in 1L..sequences.size.toLong() } &&
            history.acknowledgedVersions.values.all { it in 1..latest.settingsVersion }
        return history.takeIf {
            valid && !collectionIsHalted(latest, ledger, history.platforms, history.current()) &&
                !collectionIsHalted(cited, ledger.take(version), history.platforms, history.current(sequence))
        }
    }

    private fun matchesSignedHistory(
        db: Connection, request: CollectionUploadRequest, authority: CollectionAcknowledgmentAuthority,
        signer: CollectionAcknowledgmentSigningBundle, expectedCount: Int,
    ): Boolean {
        val (study, participant) = request
        // Missing a later decision leaves a contiguous prefix. Compare the full signed set with the
        // independent head, including the row just repaired, without sending phone data to the socket.
        val local = MessageDigest.getInstance("SHA-256")
        local.update(authority.accessCodeId.toString().toByteArray())
        db.prepareStatement("""
            SELECT ${acknowledgmentColumns(true)}, evidence_api_key_id, evidence_access_code_id,
                   signing_key_id, signing_generation, receipt_signature
            FROM public.participant_collection_acknowledgment
            WHERE study_id = ? AND participant_id = ? ORDER BY id
        """.trimIndent()).use { sql ->
            sql.setObject(1, study)
            sql.setString(2, participant)
            sql.executeQuery().use { rows ->
                if (signedHistoryCount(db, rows, authority, signer, local) != expectedCount) return false
            }
        }
        val independent = ReceiptAuthority.retryHistory(db, study, participant) ?: return false
        return MessageDigest.isEqual(local.digest(), independent)
    }

    private fun retryKeyActive(db: Connection, apiKeyId: UUID): Boolean {
        // A key or study can expire during the authority request, after the transaction clock was set.
        return db.prepareCredentialStatement("""
            SELECT 1 FROM api_keys k LEFT JOIN study_limits l ON l.study_id = k.study_id
            WHERE k.key_id = ? AND NOT k.revoked AND k.expires_at > clock_timestamp()
              AND (l.study_ends_at IS NULL OR l.study_ends_at > clock_timestamp())
        """.trimIndent()).use { statement ->
            statement.setObject(1, apiKeyId)
            statement.executeQuery().use { it.next() }
        }
    }

    private fun loadAcknowledgmentBySeq(connection: Connection, apiKeyId: UUID, seq: Long): CollectionAcknowledgmentEntry? =
        connection.prepareStatement(selectAckBySeqSql(StorageLayout.isModern(connection))).use { statement ->
            statement.setObject(1, apiKeyId)
            statement.setLong(2, seq)
            statement.executeQuery().use { rows -> if (rows.next()) acknowledgmentEntry(rows) else null }
        }

    private fun nextDecisionSeq(connection: Connection, apiKeyId: UUID): Long =
        connection.prepareStatement(NEXT_DECISION_SEQ_SQL).use { statement ->
            statement.setObject(1, apiKeyId)
            statement.executeQuery().use { rows -> check(rows.next()); rows.getLong(1) }
        }

    private fun <T> withLockedDeviceEvidence(
        studyId: UUID, randomDeviceId: UUID, acknowledgment: Boolean = false, operation: (Connection) -> T,
    ): T {
        val dataSource = storageResolver.getPlatformStorage()
        return dataSource.connection.use { connection ->
            RLSConnectionCustomizer.withAdminContext(connection) {
                connection.withTransaction {
                    // The upload recheck's lock order: the deletion fence, then the device.
                    DeletionStudyFence.shared(connection, studyId)
                    lockDeviceEvidence(connection, randomDeviceId)
                    PinnedPlatformConnection.committing(dataSource, connection) {
                        if (acknowledgment) MobileCoverage.afterUpload(dataSource)
                        operation(connection)
                    }
                }
            }
        }
    }

    private fun insertAcknowledgment(
        connection: Connection,
        context: AcknowledgmentPersistenceContext,
        acknowledgment: PlatformCollectionAcknowledgment,
        decisionSeq: Long,
        authority: CollectionAcknowledgmentAuthority,
        signer: CollectionAcknowledgmentSigningBundle?,
        recovered: CollectionAcknowledgmentReceipt? = null,
    ): CollectionAcknowledgmentEntry {
        check(recovered == null || signer != null)
        val modern = StorageLayout.isModern(connection)
        check(signer == null || modern)
        return connection.prepareStatement(insertAckSql(modern, signer != null, recovered != null)).use { statement ->
            statement.setObject(1, context.entryId)
            statement.setObject(2, context.studyId)
            statement.setString(3, context.participantId)
            statement.setString(4, context.sourceRandomDeviceId)
            statement.setString(5, encodeCollectionSources(acknowledgment.acknowledgedSources))
            val at = acknowledgment.acknowledgedAt
            statement.setObject(6, if (modern) at.truncatedTo(ChronoUnit.MICROS) else at)
            if (modern) {
                statement.setInt(20, at.nano % 1000)
                statement.setInt(21, at.offset.totalSeconds)
            }
            if (signer != null) {
                val proof = recovered ?: run {
                    val received = normalizedTimestamp(connection, context.recordedAt)
                    val entry = CollectionAcknowledgmentEntry.from(acknowledgment, context.studyId, context.participantId,
                        context.sourceRandomDeviceId, received, context.entryId, decisionSeq)
                    val revision = PublishedCollectionRevision.load(connection, entry)
                    signer.sign(entry, authority.accessCodeId, authority.apiKeyId, revision.digestFor(entry))
                }
                statement.setObject(22, proof.signingKeyId)
                statement.setLong(23, proof.generation)
                statement.setBytes(24, Base64.getUrlDecoder().decode(proof.signature))
            }
            statement.setObject(7, context.recordedAt)
            statement.setString(8, acknowledgment.appVersion)
            statement.setInt(9, checkNotNull(acknowledgment.settingsVersion))
            statement.setString(10, encodeCollectionSources(acknowledgment.declinedSources))
            statement.setString(11, encodeCollectionSources(acknowledgment.unavailableSources))
            statement.setString(12, acknowledgment.trigger.name)
            statement.setString(13, acknowledgment.disclosureVersion)
            statement.setString(14, acknowledgment.manifestDigest)
            statement.setLong(15, decisionSeq)
            statement.setString(16, acknowledgment.platform.name)
            statement.setString(17, acknowledgment.buildName)
            statement.setObject(18, authority.accessCodeId)
            statement.setObject(19, authority.apiKeyId)
            if (modern) {
                // The first receipt and retries must use the same PostgreSQL-rounded server timestamp.
                statement.executeQuery().use { rows ->
                    check(rows.next()) { "Collection acknowledgment was not persisted" }
                    acknowledgmentEntry(rows)
                }
            } else {
                check(statement.executeUpdate() == 1) { "Collection acknowledgment was not persisted" }
                CollectionAcknowledgmentEntry.from(acknowledgment, context.studyId, context.participantId,
                    context.sourceRandomDeviceId, context.recordedAt, context.entryId, decisionSeq)
            }
        }
    }

    public fun getAcknowledgments(studyId: UUID, limit: Int, offset: Int): List<CollectionAcknowledgmentEntry> {
        return storageResolver.getPlatformStorage().connection.use { connection ->
            connection.transactionIsolation = Connection.TRANSACTION_REPEATABLE_READ
            connection.isReadOnly = true
            connection.autoCommit = false
            val history = connection.prepareStatement(selectAckHistorySql(StorageLayout.isModern(connection))).use { statement ->
                statement.setObject(1, studyId)
                statement.setInt(2, limit)
                statement.setInt(3, offset)
                statement.executeQuery().use { rows -> buildList { while (rows.next()) add(acknowledgmentEntry(rows)) } }
            }
            val consent = history.groupBy(CollectionAcknowledgmentEntry::participantId).mapValues { (participant, entries) ->
                entries.groupBy(CollectionAcknowledgmentEntry::sourceRandomDeviceId).mapValues { (sourceDevice, decisions) ->
                    val randomDeviceId = RandomDeviceIdUtils.deriveRandomDeviceId(studyId, participant, sourceDevice)
                    val platform = decisions.first().platform
                    currentlyConsentedSources(connection, studyId, participant, randomDeviceId,
                        CollectionSource.entries.filterTo(linkedSetOf()) { it.platform == platform }).orEmpty()
                }
            }
            // A device's current consent is of its own platform; an entry of another platform shows none.
            history.map { entry -> entry.copy(currentConsentedSources =
                consent.getValue(entry.participantId).getValue(entry.sourceRandomDeviceId)
                    .filterTo(linkedSetOf()) { it.platform == entry.platform }) }
        }
    }
}

private fun normalizedTimestamp(connection: Connection, at: OffsetDateTime): OffsetDateTime =
    // Normalize with the same JDBC binding as the insert, including a carry across midnight.
    connection.prepareStatement("SELECT ?::timestamptz").use { time ->
        time.setObject(1, at)
        time.executeQuery().use { rows -> check(rows.next()); rows.getObject(1, OffsetDateTime::class.java) }
    }

private fun CollectionUploadRequest.captureSettings(
    latest: CollectionSettings, revisions: List<CollectionSettings>, history: CollectionDecisionHistory,
    sources: Set<CollectionSource>,
): CollectionSettings {
    if (decisionSeq != null && decisionSeq !in history.acknowledgedSequences) throw CollectionDecisionPendingException()
    val captured = if (settingsVersion == null) latest
        else revisions.singleOrNull { it.settingsVersion == settingsVersion }
    if (captured == null) throw CollectionHaltedException(studyId, participantId, randomDeviceId)
    if (history.hasUnresolvedGap(latest) || history.hasUnresolvedGap(captured, decisionSeq, sources)) {
        throw CollectionHistoryIncomplete()
    }
    return captured
}

private fun signedHistoryCount(
    db: Connection, rows: ResultSet, authority: CollectionAcknowledgmentAuthority,
    signer: CollectionAcknowledgmentSigningBundle, local: MessageDigest,
): Int? {
    var count = 0
    val revisions = mutableMapOf<Int, PublishedCollectionRevision>()
    while (rows.next()) {
        val signature = rows.getBytes("receipt_signature")
        if (signature == null || rows.getObject("evidence_api_key_id") != authority.apiKeyId ||
            rows.getObject("evidence_access_code_id") != authority.accessCodeId) return null
        val entry = acknowledgmentEntry(rows)
        val issued = entry.settingsVersion ?: return null
        val revision = revisions.getOrPut(issued) { PublishedCollectionRevision.load(db, entry) }
        val digest = revision.digestFor(entry)
        val proof = CollectionAcknowledgmentReceipt(
            rows.getObject("signing_key_id", UUID::class.java), rows.getLong("signing_generation"), digest,
            Base64.getUrlEncoder().withoutPadding().encodeToString(signature),
        )
        if (!signer.verify(proof, entry, authority.accessCodeId, authority.apiKeyId, digest)) return null
        val commitment = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(signature))
        local.update("\n${entry.id}:$commitment".toByteArray())
        count++
    }
    return count
}

/** The sources the device's current decisions accept at the latest revision; null when collection is halted or closed. */
private fun currentlyConsentedSources(
    connection: Connection,
    studyId: UUID,
    participantId: String,
    randomDeviceId: UUID,
    uploadSources: Set<CollectionSource>,
    beforeUpload: Boolean = false,
): Set<CollectionSource>? {
    if (!ParticipantCollectionGate(connection).isActive(studyId, participantId, checkConsent = false)) return null
    val history = CollectionDecisionRepository(connection).history(studyId, participantId, randomDeviceId)
    val decisions = history.current()
    val latest = CollectionSettingsRepository(connection).latest(studyId) ?: return null
    val revisions = CollectionSettingsRepository(connection).through(studyId, latest.settingsVersion)
    // The atomic upload gate must distinguish a missing citation from a gap elsewhere in the history.
    if (history.hasUnresolvedGap(latest)) {
        if (!beforeUpload && uploadSources.isEmpty()) throw CollectionHistoryIncomplete()
        return if (beforeUpload) emptySet() else null
    }
    if (collectionIsHalted(latest, revisions, history.platforms, decisions)) return null
    return uploadSources.filterTo(linkedSetOf()) {
        !collectionIsHalted(latest, revisions, history.platforms, decisions, setOf(it))
    }
}

/** Who is uploading, and the settings version and decision sequence the phone stamped on the rows at capture. */
public data class CollectionUploadRequest(
    val studyId: UUID,
    val participantId: String,
    val randomDeviceId: UUID,
    val settingsVersion: Int?,
    val decisionSeq: Long?,
    val apiKeyId: UUID? = null,
) {
    /** Every upload carries whole rows of one data type; no column is redacted under another source. */
    internal fun discardedRowSources(discarded: Set<CollectionSource>): Set<CollectionSource> = discarded
}

public data class CollectionUploadAuthorization(
    val acceptedSources: Set<CollectionSource>,
    val discardedSources: Set<CollectionSource>,
    val settingsVersion: Int,
    val healthConnectRecordTypes: Set<HealthConnectRecordType>,
    internal val provedDecisionSeq: Long? = null,
) {
    internal fun receipt(accepted: Set<UUID>, discarded: Set<UUID>): UploadReceipt =
        UploadReceipt(accepted, discarded, settingsVersion,
            if (provedDecisionSeq != null) discarded.map { DiscardedRow(it, "NOT_CONSENTED") } else emptyList())
}


/** Reject the entire batch before the write callback if even one row lacks proof of an optional decline.
 * A partial acknowledgment can carry forward a prior choice, but only across an uninterrupted enabled run.
 */
internal fun CollectionUploadAuthorization.proveDiscards(
    request: CollectionUploadRequest,
    captured: CollectionSettings,
    revisions: List<CollectionSettings>,
    history: CollectionDecisionHistory,
): CollectionUploadAuthorization {
    val sequence = request.decisionSeq ?: throw CollectionDecisionPendingException()
    // A settings-only refresh advances the capture revision without issuing another decision.
    val citedVersion = history.acknowledgedVersions[sequence]
    val matchesRequest = request.apiKeyId != null && request.settingsVersion == captured.settingsVersion
    if (!matchesRequest || citedVersion == null || citedVersion !in 1..captured.settingsVersion) {
        throw CollectionDecisionPendingException()
    }
    val decisions = history.current(sequence)
    fun unproved(source: CollectionSource): Boolean {
        if (source.platform != history.platform || !source.consentGated || captured.effectiveSettings(source).required) return true
        val decision = decisions[source]
        return decision?.state != IssuedCollectionDecisionState.DECLINED || decision.settingsVersion > citedVersion ||
            !sourceDecisionSurvives(source, decision.settingsVersion, captured, revisions)
    }
    if (collectionIsHalted(captured, revisions, history.platforms, decisions) ||
        request.discardedRowSources(discardedSources).any(::unproved)) throw CollectionDecisionPendingException()
    return copy(provedDecisionSeq = sequence)
}

/**
 * Each source of a batch captured at revision [captured] under [decisions] (those in force at the batch's decision
 * sequence) is accepted where those decisions accept it at that revision, and discarded otherwise. A required decline
 * of the device's [platforms] in force at capture discards every source.
 */
internal fun collectionUploadAuthorization(
    captured: CollectionSettings,
    revisions: List<CollectionSettings>,
    platforms: Set<CollectionPlatform>,
    decisions: Map<out CollectionSource, IssuedCollectionDecision>,
    sources: Set<CollectionSource>,
): CollectionUploadAuthorization {
    val ledger = revisions.filter { it.settingsVersion <= captured.settingsVersion }
    val accepted = if (collectionIsHalted(captured, ledger, platforms, decisions)) emptySet()
        else sources.filterTo(linkedSetOf()) { !collectionIsHalted(captured, ledger, platforms, decisions, setOf(it)) }
    val healthRecords = if (AndroidCollectionSource.HEALTH_CONNECT in accepted) {
        captured.effectiveSettings(AndroidCollectionSource.HEALTH_CONNECT).healthConnectRecordTypes.orEmpty()
    } else emptySet()
    return CollectionUploadAuthorization(accepted, sources - accepted, captured.settingsVersion, healthRecords)
}

/** Evidence adapter; all decision validity and halt rules live in chronicle-models. */
internal fun collectionIsHalted(
    latestSettings: CollectionSettings,
    issuedRevisions: List<CollectionSettings>,
    platforms: Set<CollectionPlatform>,
    decisions: Map<out CollectionSource, IssuedCollectionDecision>,
    uploadSources: Set<CollectionSource> = emptySet(),
): Boolean = uploadSources.any { it.platform !in platforms } || com.openlattice.chronicle.collection.collectionIsHalted(
    latestSettings, issuedRevisions, platforms, decisions, uploadSources)

private fun requireAuthoritativeEvidence(acknowledgment: PlatformCollectionAcknowledgment): Int {
    val settingsVersion = acknowledgment.settingsVersion
        ?: throw CollectionAcknowledgmentRejectedException("settingsVersion must cite authoritative server state")
    acknowledgment.disclosureVersion
        ?: throw CollectionAcknowledgmentRejectedException("disclosureVersion must cite authoritative server state")
    acknowledgment.manifestDigest
        ?: throw CollectionAcknowledgmentRejectedException("manifestDigest must cite the enrollment receipt")
    return settingsVersion
}

private fun validateExactReplay(
    existing: CollectionAcknowledgmentEntry,
    studyId: UUID,
    participantId: String,
    sourceRandomDeviceId: String,
    acknowledgment: PlatformCollectionAcknowledgment,
    connection: Connection,
) {
    // Only the old layout discarded the phone's offset and sub-microsecond remainder.
    val sameTime = existing.acknowledgedAt == acknowledgment.acknowledgedAt ||
        (Duration.between(existing.acknowledgedAt, acknowledgment.acknowledgedAt).abs() < Duration.ofNanos(1_000) &&
            !StorageLayout.isModern(connection))
    requireAcceptable(
        sameTime && existing.recordedFor(studyId, participantId, sourceRandomDeviceId, acknowledgment) &&
            existing.recordsSameDecisionAs(acknowledgment),
    ) {
        "Collection acknowledgment already exists with different evidence"
    }
}

/** The stored acknowledgment was recorded for the same study, participant, phone, platform and build. */
private fun CollectionAcknowledgmentEntry.recordedFor(
    studyId: UUID,
    participantId: String,
    sourceRandomDeviceId: String,
    acknowledgment: PlatformCollectionAcknowledgment,
): Boolean = this.studyId == studyId &&
    this.participantId == participantId &&
    this.sourceRandomDeviceId == sourceRandomDeviceId &&
    platform == acknowledgment.platform &&
    build == acknowledgment.buildName

/** The stored acknowledgment carries the same decision and the same evidence for it. */
private fun CollectionAcknowledgmentEntry.recordsSameDecisionAs(acknowledgment: PlatformCollectionAcknowledgment): Boolean =
    acknowledgedSources == acknowledgment.acknowledgedSources &&
        declinedSources == acknowledgment.declinedSources &&
        unavailableSources == acknowledgment.unavailableSources &&
        trigger == acknowledgment.trigger &&
        appVersion == acknowledgment.appVersion &&
        settingsVersion == acknowledgment.settingsVersion &&
        disclosureVersion == acknowledgment.disclosureVersion &&
        manifestDigest == acknowledgment.manifestDigest &&
        (acknowledgment.decisionSeq == null || decisionSeq == acknowledgment.decisionSeq)

private fun CollectionAcknowledgmentEntry.originalDecision(): PlatformCollectionAcknowledgment = when (platform) {
    CollectionPlatform.android -> AndroidCollectionAcknowledgment(
        AndroidFlavour.valueOf(build), acknowledgedSources.mapTo(linkedSetOf()) { it as AndroidCollectionSource },
        acknowledgedAt, declinedSources.mapTo(linkedSetOf()) { it as AndroidCollectionSource },
        unavailableSources.mapTo(linkedSetOf()) { it as AndroidCollectionSource },
        trigger, appVersion, settingsVersion, disclosureVersion, manifestDigest, decisionSeq,
    )
    CollectionPlatform.ios -> IosCollectionAcknowledgment(
        IosBuild.valueOf(build), acknowledgedSources.mapTo(linkedSetOf()) { it as IosCollectionSource },
        acknowledgedAt, declinedSources.mapTo(linkedSetOf()) { it as IosCollectionSource },
        unavailableSources.mapTo(linkedSetOf()) { it as IosCollectionSource },
        trigger, appVersion, settingsVersion, disclosureVersion, manifestDigest, decisionSeq,
    )
}

private fun validateAcknowledgment(
    acknowledgment: PlatformCollectionAcknowledgment,
    authority: CollectionAcknowledgmentAuthority,
) {
    val settingsVersion = requireAuthoritativeEvidence(acknowledgment)
    val disclosureVersion = checkNotNull(acknowledgment.disclosureVersion)
    val manifestDigest = checkNotNull(acknowledgment.manifestDigest)
    requireAcceptable(secureAsciiEquals(manifestDigest, authority.enrollmentManifestDigest)) {
        "manifestDigest does not match the enrollment receipt"
    }
    requireAcceptable(authority.devicePlatform == null || authority.devicePlatform == acknowledgment.platform) {
        "A ${authority.devicePlatform?.name} device cannot report ${acknowledgment.platform.name} collection decisions"
    }
    // The model's constructor refuses these too, but a repeated JSON key can set a field after the constructor ran.
    acknowledgment.buildCapabilityError()?.let { error -> requireAcceptable(false) { error } }
    if (acknowledgment.trigger == ConsentTrigger.ENROLLMENT) {
        validateEnrollmentAcknowledgment(acknowledgment, authority, settingsVersion, disclosureVersion)
    } else {
        validatePostEnrollmentAcknowledgment(acknowledgment, authority, settingsVersion, disclosureVersion)
    }
}

/** Every required source in the enrollment receipt must be accepted; an unavailable one prevents enrollment. */
private fun validateEnrollmentAcknowledgment(
    acknowledgment: PlatformCollectionAcknowledgment,
    authority: CollectionAcknowledgmentAuthority,
    settingsVersion: Int,
    disclosureVersion: String,
) {
    requireAcceptable(settingsVersion == authority.enrollmentSettingsVersion) {
        "settingsVersion does not match the enrollment receipt"
    }
    requireAcceptable(disclosureVersion == authority.enrollmentDisclosureVersion) {
        "disclosureVersion does not match the enrollment receipt"
    }
    val partition = acknowledgment.decisionSources()
    requireAcceptable(partition == authority.enrollmentEnabledSources) {
        "Enrollment decision must partition the authoritative enabled source set"
    }
    val requiredUnavailable = authority.enrollmentRequiredSources.intersect(acknowledgment.unavailableSources)
    requireAcceptable(requiredUnavailable.isEmpty()) {
        val ids = requiredUnavailable.map { it.id }.sorted().joinToString(", ")
        "Required source(s) $ids cannot be collected on this device; it cannot enroll in this study"
    }
    requireAcceptable(acknowledgment.acknowledgedSources.containsAll(authority.enrollmentRequiredSources)) {
        "Every required source must be accepted at enrollment"
    }
}

private fun validatePostEnrollmentAcknowledgment(
    acknowledgment: PlatformCollectionAcknowledgment,
    authority: CollectionAcknowledgmentAuthority,
    settingsVersion: Int,
    disclosureVersion: String,
) {
    requireAcceptable(settingsVersion >= authority.enrollmentSettingsVersion) {
        "settingsVersion predates this device's enrollment receipt"
    }
    // A restored or lagging study projection is not evidence that this decision can never be accepted.
    require(settingsVersion <= authority.latestSettingsVersion) {
        "settingsVersion postdates the latest server-issued settings"
    }
    requireAcceptable(settingsVersion == authority.decisionSettingsVersion) {
        "settingsVersion does not match the server-issued decision revision"
    }
    requireAcceptable(disclosureVersion == authority.immutableDisclosureVersion) {
        "disclosureVersion does not match the immutable participant disclosure"
    }
    requireAcceptable(authority.decisionEnabledSources.containsAll(acknowledgment.decisionSources())) {
        "Decision contains a source that was not enabled by the cited settings revision"
    }
    val declinedRequired = acknowledgment.declinedSources.intersect(authority.decisionRequiredSources)
    if (declinedRequired.isNotEmpty()) {
        requireAcceptable(
            acknowledgment.trigger == ConsentTrigger.SETTINGS_CHANGE ||
                acknowledgment.trigger == ConsentTrigger.WITHDRAWAL,
        ) {
            "Required sources may be declined only through the collection-halt or withdrawal flow"
        }
    }
}

private fun PlatformCollectionAcknowledgment.decisionSources(): Set<CollectionSource> =
    acknowledgedSources + declinedSources + unavailableSources

/** The first decision the reporting build cannot make: a source it never collects, or one it always collects called unavailable. */
private fun PlatformCollectionAcknowledgment.buildCapabilityError(): String? {
    fun collects(source: CollectionSource): Boolean = when (this) {
        is AndroidCollectionAcknowledgment -> source is AndroidCollectionSource && DeviceCollectionCapability.collects(flavour, source)
        is IosCollectionAcknowledgment -> source is IosCollectionSource && DeviceCollectionCapability.collects(build, source)
    }
    fun mayBeUnavailable(source: CollectionSource): Boolean = when (this) {
        is AndroidCollectionAcknowledgment ->
            source is AndroidCollectionSource && DeviceCollectionCapability.mayBeUnavailable(flavour, source)
        is IosCollectionAcknowledgment -> source is IosCollectionSource && DeviceCollectionCapability.mayBeUnavailable(build, source)
    }
    (acknowledgedSources + declinedSources).sortedBy { it.id }.firstOrNull { !collects(it) }?.let { source ->
        return "The $buildName build does not collect ${source.id}; report it unavailable"
    }
    return unavailableSources.sortedBy { it.id }.firstOrNull { !mayBeUnavailable(it) }?.let { source ->
        "The $buildName build collects ${source.id} on every device; it cannot be unavailable"
    }
}

/** Enabled and required sources of both platforms' sections. */
private fun CollectionSettings.enabledSources(): Set<CollectionSource> =
    android.effectiveEnabledSources() + ios.effectiveEnabledSources()

private fun CollectionSettings.requiredSources(): Set<CollectionSource> =
    android.effectiveRequiredSources() + ios.effectiveRequiredSources()

private fun loadCollectionAcknowledgmentAuthority(
    connection: Connection,
    studyId: UUID,
    participantId: String,
    randomDeviceId: UUID,
    apiKeyId: UUID,
    requestedSettingsVersion: Int,
): CollectionAcknowledgmentAuthority {
    // An acknowledgment is admitted exactly when the participant's uploads are (pause, completion and
    // archive keep it; withdrawal, Mark not enrolled, a processing block and a deletion refuse it).
    ParticipantCollectionGate(connection).requireCollectionAvailable(studyId, participantId)
    val study = loadLockedStudy(connection, studyId)
    val latestSettings = collectionSettingsForFeatures(study.settings, study.modules.keys.map { it.name }.toSet()).collection()
    val immutablePolicy = (study.settings[StudySettingType.ParticipantPolicy] as? StudyParticipantPolicy)
        ?.validate()
        ?: throw IllegalArgumentException("Study participant policy is unavailable")
    val decisionSettings = CollectionSettingsRepository(connection).issued(studyId, requestedSettingsVersion)

    val receipt = loadEnrollmentEvidenceReceipt(connection, studyId, participantId, randomDeviceId, apiKeyId)
    require(immutablePolicy.version == receipt.disclosureVersion) {
        "Study participant policy differs from the immutable enrollment disclosure"
    }
    return CollectionAcknowledgmentAuthority(
        accessCodeId = receipt.accessCodeId,
        apiKeyId = receipt.apiKeyId,
        enrollmentManifestDigest = receipt.manifestDigest,
        enrollmentSettingsVersion = receipt.settingsVersion,
        enrollmentDisclosureVersion = receipt.disclosureVersion,
        enrollmentEnabledSources = receipt.enabledSources,
        enrollmentRequiredSources = receipt.requiredSources,
        latestSettingsVersion = latestSettings.settingsVersion,
        immutableDisclosureVersion = receipt.disclosureVersion,
        decisionSettingsVersion = decisionSettings.settingsVersion,
        decisionEnabledSources = decisionSettings.enabledSources(),
        decisionRequiredSources = decisionSettings.requiredSources(),
        devicePlatform = loadEnrolledDevicePlatform(connection, studyId, participantId, randomDeviceId),
    )
}

/** The platform enrollment recorded for this device; null for a device without a row. */
private fun loadEnrolledDevicePlatform(
    connection: Connection,
    studyId: UUID,
    participantId: String,
    randomDeviceId: UUID,
): CollectionPlatform? = connection.prepareStatement(
    "SELECT device_type FROM devices WHERE study_id = ? AND random_device_id = ? AND participant_id = ?",
).use { statement ->
    statement.setObject(1, studyId)
    statement.setObject(2, randomDeviceId)
    statement.setString(3, participantId)
    statement.executeQuery().use { rows ->
        if (!rows.next()) return@use null
        val type = SourceDeviceType.valueOf(rows.getString("device_type"))
        CollectionPlatform.entries.firstOrNull { it.sourceDeviceType == type }
    }
}

private data class EnrollmentEvidenceReceipt(
    val accessCodeId: UUID,
    val apiKeyId: UUID,
    val manifestDigest: String,
    val settingsVersion: Int,
    val disclosureVersion: String,
    val enabledSources: Set<CollectionSource>,
    val requiredSources: Set<CollectionSource>,
)

private fun loadEnrollmentEvidenceReceipt(
    connection: Connection,
    studyId: UUID,
    participantId: String,
    randomDeviceId: UUID,
    apiKeyId: UUID,
): EnrollmentEvidenceReceipt {
    val sql = """
        SELECT code.access_code_id, mobile_key.key_id, code.enrollment_manifest_digest,
               code.enrollment_settings_version, code.enrollment_disclosure_version,
               code.enrollment_enabled_modules, code.enrollment_required_modules
        FROM api_keys AS mobile_key
        JOIN participant_form_access_codes AS code
          ON code.study_id = mobile_key.study_id
         AND code.participant_id = mobile_key.participant_id
         AND code.enrollment_random_device_id = mobile_key.random_device_id
         AND code.enrollment_proposed_key_hash = mobile_key.key_hash
        WHERE mobile_key.key_id = ? AND mobile_key.study_id = ?
          AND mobile_key.participant_id = ? AND mobile_key.random_device_id = ?
          AND mobile_key.revoked = false AND mobile_key.expires_at > now()
          AND code.form_kind = 'ENROLLMENT' AND code.exchanged_at IS NOT NULL
          AND code.enrollment_attempt_id IS NOT NULL AND code.revoked_at IS NULL AND isfinite(code.enrollment_replay_expires_at)
        FOR SHARE OF mobile_key, code
    """.trimIndent()
    return connection.prepareCredentialStatement(sql).use { statement ->
        statement.setObject(1, apiKeyId)
        statement.setObject(2, studyId)
        statement.setString(3, participantId)
        statement.setObject(4, randomDeviceId)
        statement.executeQuery().use { resultSet ->
            require(resultSet.next()) { "Authenticated key has no enrollment evidence receipt" }
            val receipt = EnrollmentEvidenceReceipt(
                accessCodeId = resultSet.getObject("access_code_id", UUID::class.java),
                apiKeyId = resultSet.getObject("key_id", UUID::class.java),
                manifestDigest = requireNotNull(resultSet.getString("enrollment_manifest_digest")),
                settingsVersion = nullableInt(resultSet, "enrollment_settings_version")
                    ?: throw IllegalArgumentException("Enrollment receipt predates consent evidence binding"),
                disclosureVersion = requireNotNull(resultSet.getString("enrollment_disclosure_version")),
                enabledSources = decodeCollectionSources(requireNotNull(resultSet.getString("enrollment_enabled_modules"))),
                requiredSources = decodeCollectionSources(requireNotNull(resultSet.getString("enrollment_required_modules"))),
            )
            require(!resultSet.next()) { "Authenticated key has ambiguous enrollment evidence receipts" }
            receipt
        }
    }
}

private fun nullableInt(resultSet: ResultSet, column: String): Int? {
    val value = resultSet.getInt(column)
    return if (resultSet.wasNull()) null else value
}

private fun secureAsciiEquals(first: String, second: String): Boolean = MessageDigest.isEqual(
    first.toByteArray(StandardCharsets.US_ASCII),
    second.toByteArray(StandardCharsets.US_ASCII),
)

private fun acknowledgmentEntry(resultSet: ResultSet): CollectionAcknowledgmentEntry {
    val trigger = resultSet.getString(COLLECTION_TRIGGER.name)
        ?.let { value -> runCatching { ConsentTrigger.valueOf(value) }.getOrNull() }
        ?: ConsentTrigger.ENROLLMENT
    val platform = CollectionPlatform.valueOf(resultSet.getString(COLLECTION_PLATFORM.name))
    return CollectionAcknowledgmentEntry(
        id = resultSet.getObject(AUDIT_ENTRY_ID.name, UUID::class.java),
        studyId = resultSet.getObject(STUDY_ID.name, UUID::class.java),
        participantId = resultSet.getString(PARTICIPANT_ID.name),
        sourceRandomDeviceId = resultSet.getString(SOURCE_RANDOM_DEVICE_ID.name),
        platform = platform,
        build = resultSet.getString(COLLECTION_BUILD.name),
        acknowledgedSources = decodeCollectionSources(resultSet.getString(ACKNOWLEDGED_MODULES.name), platform),
        acknowledgedAt = resultSet.getObject(ACKNOWLEDGED_AT.name, OffsetDateTime::class.java)
            .plusNanos(resultSet.getLong("acknowledged_ns"))
            .withOffsetSameInstant(ZoneOffset.ofTotalSeconds(resultSet.getInt("acknowledged_offset_seconds"))),
        declinedSources = decodeCollectionSources(resultSet.getString(DECLINED_MODULES.name), platform),
        unavailableSources = decodeCollectionSources(resultSet.getString(UNAVAILABLE_MODULES.name), platform),
        trigger = trigger,
        recordedAt = resultSet.getObject(RECORDED_AT.name, OffsetDateTime::class.java),
        appVersion = resultSet.getString(APP_VERSION.name),
        settingsVersion = nullableInt(resultSet, SETTINGS_VERSION.name),
        disclosureVersion = resultSet.getString(DISCLOSURE_VERSION.name),
        manifestDigest = resultSet.getString(MANIFEST_DIGEST.name),
        decisionSeq = resultSet.getLong(DECISION_SEQ.name),
    )
}

private fun loadEnrollmentAcknowledgment(
    connection: Connection,
    accessCodeId: UUID,
    apiKeyId: UUID,
): CollectionAcknowledgmentEntry? {
    val sql = """
        SELECT ${ParticipantCollectionAcknowledgmentService.acknowledgmentColumns(StorageLayout.isModern(connection))}
        FROM ${PARTICIPANT_COLLECTION_ACKNOWLEDGMENT.name}
        WHERE ${EVIDENCE_ACCESS_CODE_ID.name} = ? AND ${EVIDENCE_API_KEY_ID.name} = ?
          AND ${COLLECTION_TRIGGER.name} = 'ENROLLMENT'
    """.trimIndent()
    return connection.prepareStatement(sql).use { statement ->
        statement.setObject(1, accessCodeId)
        statement.setObject(2, apiKeyId)
        statement.executeQuery().use { resultSet ->
            if (!resultSet.next()) return@use null
            val entry = acknowledgmentEntry(resultSet)
            require(!resultSet.next()) { "Enrollment acknowledgment evidence is ambiguous" }
            entry
        }
    }
}
