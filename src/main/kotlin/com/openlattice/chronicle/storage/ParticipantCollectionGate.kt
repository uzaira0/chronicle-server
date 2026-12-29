package com.openlattice.chronicle.storage

import com.openlattice.chronicle.data.CaptureWindow
import com.openlattice.chronicle.data.ParticipationStatus
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.collection.CollectionPlatform
import com.openlattice.chronicle.collection.CollectionSettings
import com.openlattice.chronicle.collection.IosCollectionSource
import com.openlattice.chronicle.collection.collectionIsHalted
import com.openlattice.chronicle.collection.ParticipantConsentState
import com.openlattice.chronicle.collection.participantConsentState
import com.openlattice.chronicle.exceptions.CollectionUnavailableException
import com.openlattice.chronicle.participantaccess.ParticipantFormKind
import com.openlattice.chronicle.services.participantaccess.EnrollmentAttemptRepository
import com.openlattice.chronicle.storage.rls.RLSConnectionCustomizer
import com.openlattice.chronicle.study.StudyLifecycleStatus
import com.openlattice.chronicle.study.StudySettingType
import com.openlattice.chronicle.study.StudySettings
import java.sql.Connection
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/**
 * Enrolled time a survey may ask about: from the first enrollment key ([from], null before a device enrolls, so there
 * are no days yet) to the stop ([until], null while collecting), minus past pause and archive intervals.
 */
private fun Instant.utc(): OffsetDateTime = atOffset(ZoneOffset.UTC)

internal data class SurveyEnrollment(
    val from: Instant?, val until: Instant?, val closed: List<OpenEndRange<Instant>>,
    val iosDevice: UUID? = null, val iosKey: UUID? = null,
) {
    /** Where collection stopped: each past pause or archive began, and the stop of collection. */
    val stops: List<Instant> get() = closed.map { it.start } + listOfNotNull(until)
}

/** The cited decision may be known, so ask for a retry without placing that sequence on permanent hold. */
internal class CollectionHistoryIncomplete : RuntimeException("Collection decision history is incomplete")

/**
 * Locks the participant's collection state until the caller's write commits. Uploads are admitted by server facts
 * only: the phone decides which rows fall inside a closed capture window, on its
 * own clock, from the windows [captureWindows] publishes. The server never compares a phone capture time with one
 * of its own instants.
 */
internal class ParticipantCollectionGate(private val connection: Connection) {
    private val lockRows = !connection.isReadOnly
    companion object {
        private const val CLOSED_WINDOWS =
            "studies.closed_capture_windows + COALESCE(participant.closed_capture_windows, '{}'::tstzmultirange)"
        internal val WINDOW_QUERY = windowQuery(true)
        // Prefer the acknowledged enrollment to a newer pending credential. Legacy Android enrollments
        // can predate the decision ledger, so retain their existing credential fallback.
        private val SURVEY_ENROLLMENT_QUERY = """
            WITH enrolled AS (
                SELECT study_id, participant_id, random_device_id, key_id, created_at,
                       NOT revoked AND expires_at > now() AS live,
                       EXISTS (SELECT 1 FROM chronicle_active_enrollment_devices active
                               WHERE active.key_id = api_keys.key_id) AS enrolled_device
                FROM api_keys WHERE study_id = ? AND participant_id = ?
                  AND NOT ${EnrollmentAttemptRepository.cancelledKeyCondition("api_keys.key_hash")}
            ), latest AS (
                SELECT *, min(created_at) OVER (PARTITION BY random_device_id) AS device_from
                FROM enrolled ORDER BY live DESC, enrolled_device DESC, created_at DESC, key_id DESC LIMIT 1
            )
            SELECT first_key.enrolled_from, latest.device_from, latest.key_id, latest.live,
                   latest.random_device_id, d.device_type, d.source_device ->> 'sharedDevice' AS enrollment_shared,
                   EXISTS (SELECT 1 FROM mobile_withdrawal_requests WHERE study_id = ? AND participant_id = ?) AS withdrawn
            FROM (SELECT min(created_at) AS enrolled_from FROM enrolled) first_key
            LEFT JOIN latest ON true
            LEFT JOIN devices d USING (study_id, participant_id, random_device_id)
        """

        private fun windowQuery(lockRows: Boolean, modern: Boolean = false): String {
            val cutoff = if (modern) "capture_cutoff_at AS capture_cutoff" else "capture_cutoff"
            // Collection stops at the study end, and at the data retention end however the limits were set.
            val studyEnd = if (modern) "least(limits.study_ends_at, limits.data_expires_at)"
                else "least(limits.study_ends, limits.data_expires)"
            val lock = if (lockRows) "FOR SHARE" else ""
            val studyLock = if (lockRows) "$lock OF studies" else ""
            return """
            SELECT lifecycle_status, collection_closed_at, participant.participation_status, participant.capture_cutoff,
                   participant.processing_blocked_at,
                   CASE WHEN $studyEnd <= now() THEN $studyEnd END AS elapsed_study_end,
                   ARRAY(SELECT lower(closed) FROM unnest($CLOSED_WINDOWS) closed) AS closed_from,
                   ARRAY(SELECT upper(closed) FROM unnest($CLOSED_WINDOWS) closed) AS closed_until
            FROM studies LEFT JOIN LATERAL (
                SELECT participation_status, $cutoff, processing_blocked_at, closed_capture_windows
                FROM study_participants
                WHERE study_id = studies.study_id AND participant_id = ? $lock
            ) participant ON true
            LEFT JOIN study_limits limits ON limits.study_id = studies.study_id
            WHERE studies.study_id = ? $studyLock
        """.trimIndent()
        }
    }

    private sealed interface Window {
        /** Past pause, completion, archive and processing-block intervals (the survey's enrolled time excludes them). */
        val closed: List<OpenEndRange<Instant>> get() = emptyList()

        data class Open(override val closed: List<OpenEndRange<Instant>>) : Window
        data class ClosedAt(val cutoff: Instant, override val closed: List<OpenEndRange<Instant>>) : Window
        data object Unavailable : Window
    }

    private data class State(
        val lifecycle: StudyLifecycleStatus,
        val participation: ParticipationStatus?,
        val studyCutoff: Instant?,
        val elapsedStudyEnd: Instant?,
        val participantCutoff: Instant?,
        val processingBlockedAt: Instant?,
        val closed: List<OpenEndRange<Instant>>,
    ) {
        /** Withdrawal and Mark not enrolled are a hard stop: NOT_ENROLLED is never collecting. */
        fun window(participantRequired: Boolean): Window {
            if (processingBlockedAt != null) return Window.Unavailable
            val studyClose = when (lifecycle) {
                StudyLifecycleStatus.ACTIVE -> elapsedStudyEnd
                StudyLifecycleStatus.ARCHIVED -> studyCutoff ?: return Window.Unavailable
                StudyLifecycleStatus.SCHEDULED_FOR_DELETION -> return Window.Unavailable
            }
            val participantClose = when (participation) {
                ParticipationStatus.ENROLLED -> null
                ParticipationStatus.PAUSED, ParticipationStatus.COLLECTION_COMPLETED ->
                    participantCutoff ?: return Window.Unavailable
                ParticipationStatus.NOT_ENROLLED, ParticipationStatus.UNKNOWN, ParticipationStatus.ERASED ->
                    return Window.Unavailable
                null -> if (participantRequired) return Window.Unavailable else null
            }
            return listOfNotNull(studyClose, participantClose).minOrNull()?.let { Window.ClosedAt(it, closed) } ?: Window.Open(closed)
        }

        /** Every past window, then the ones still open: a pause or completion, an archive, a processing block. */
        fun captureWindows(): List<CaptureWindow> {
            val studyStop = if (lifecycle == StudyLifecycleStatus.ACTIVE) elapsedStudyEnd else studyCutoff
            return (closed.map { CaptureWindow(it.start.utc(), it.endExclusive.utc()) } +
                listOfNotNull(participantCutoff, studyStop, processingBlockedAt).map { CaptureWindow(it.utc()) })
                .sortedBy { it.start }
        }
    }

    /**
     * [allowQueuedCaptures]: a paused, completed or archived participant still uploads what it queued;
     * which of those rows were captured inside a window is the phone's decision, not this gate's.
     */
    fun isActive(studyId: UUID, participantId: String? = null, allowQueuedCaptures: Boolean = false,
                 checkConsent: Boolean = true): Boolean =
        when (loadLockedWindow(studyId, participantId)) {
            is Window.Open -> !checkConsent || participantId == null || !consentHalted(studyId, participantId)
            is Window.ClosedAt -> allowQueuedCaptures
            Window.Unavailable -> false
        }

    fun isUploadActive(studyId: UUID, participantId: String, allowQueuedCaptures: Boolean): Boolean =
        isActive(studyId, participantId, allowQueuedCaptures, checkConsent = false)

    /**
     * Refuses the whole upload once collection is unavailable (withdrawn, not enrolled, erased, processing blocked,
     * study scheduled for deletion). Which rows a decision authorizes is the upload recheck's integer rule.
     */
    fun requireCollectionAvailable(studyId: UUID, participantId: String) {
        if (loadLockedWindow(studyId, participantId) == Window.Unavailable) {
            throw CollectionUnavailableException(CollectionUnavailableException.Scope.PARTICIPANT)
        }
    }

    /** The windows the phone's status poll publishes, read without row locks. */
    fun captureWindows(studyId: UUID, participantId: String): List<CaptureWindow> =
        loadState(studyId, participantId)?.captureWindows().orEmpty()

    /**
     * Android requires the study's Shared Device Use setting. The iPhone survey is independently opt-in
     * and requires the current shared phone's standing Screen Time consent.
     * Refuses an erased, withdrawn, not-enrolled, processing-blocked or required-source-declined participant and a
     * study scheduled for deletion.
     */
    fun surveyEnrollment(
        studyId: UUID, participantId: String, accessCodeId: UUID? = null, deviceIssuer: String? = null,
    ): SurveyEnrollment? {
        val until = when (val window = loadLockedWindow(studyId, participantId)) {
            is Window.Open -> null to window.closed
            is Window.ClosedAt -> window.cutoff to window.closed
            Window.Unavailable -> return null
        }
        // Read after the window, which takes the deletion fence and study lock first.
        val repository = CollectionSettingsRepository(connection)
        val settings = repository.effectiveSettings(studyId) ?: return null
        val latest = settings[StudySettingType.DataCollection] as? CollectionSettings ?: return null
        return readSurveyEnrollment(studyId, participantId, settings, until)?.takeIf { enrollment ->
            (enrollment.iosKey == null || currentPhone(studyId, participantId, enrollment, deviceIssuer, accessCodeId)) &&
                surveyConsentAllows(studyId, participantId, enrollment, repository, latest)
        }
    }

    private fun readSurveyEnrollment(
        studyId: UUID, participantId: String, settings: StudySettings, until: Pair<Instant?, List<OpenEndRange<Instant>>>,
    ): SurveyEnrollment? {
        // The cancel record is admin-only; the query names its own study and participant.
        return RLSConnectionCustomizer.withRestoredAdminTransactionContext(connection) {
            connection.prepareCredentialStatement(SURVEY_ENROLLMENT_QUERY).use { statement ->
                statement.setObject(1, studyId)
                statement.setString(2, participantId)
                statement.setObject(3, studyId)
                statement.setString(4, participantId)
                statement.executeQuery().use { rows ->
                    check(rows.next())
                    if (rows.getBoolean("withdrawn")) null
                    else if (rows.getString("device_type") == CollectionPlatform.ios.sourceDeviceType.name) {
                        val device = rows.getObject("random_device_id", UUID::class.java)
                        val shared = if (StorageLayout.isModern(connection)) {
                            ParticipantHistoryRepository(connection).isShared(studyId, participantId, device)
                        } else rows.getString("enrollment_shared") == "true"
                        if (!settings.appUsageSurvey().iosEnabled || !rows.getBoolean("live") || !shared) null
                        else SurveyEnrollment(rows.getObject("device_from", OffsetDateTime::class.java).toInstant(),
                            until.first, until.second, device, rows.getObject("key_id", UUID::class.java))
                    } else SurveyEnrollment(rows.getObject("enrolled_from", OffsetDateTime::class.java)?.toInstant(),
                        until.first, until.second)
                }
            }
        }
    }

    private fun surveyConsentAllows(
        studyId: UUID, participantId: String, enrollment: SurveyEnrollment,
        repository: CollectionSettingsRepository, latest: CollectionSettings,
    ): Boolean {
        val history = CollectionDecisionRepository(connection).history(studyId, participantId, enrollment.iosDevice)
        if ((history.platform == CollectionPlatform.ios) != (enrollment.iosDevice != null)) return false
        val sources = if (enrollment.iosDevice != null) setOf(IosCollectionSource.SCREEN_TIME) else emptySet()
        if (history.hasUnresolvedGap(latest, sources = sources)) throw CollectionHistoryIncomplete()
        if (enrollment.iosDevice == null && !latest.effectiveSettings(AndroidCollectionSource.USER_IDENTIFICATION).enabled) return false
        if (!history.isEmpty() || enrollment.iosDevice != null) {
            val issued = repository.through(studyId, latest.settingsVersion)
            if (collectionIsHalted(latest, issued, history.platforms, history.current(), sources)) return false
        }
        return true
    }

    /** One admission rule per form: app-usage days outlive the stop of collection, every other form does not. */
    fun admitsForm(
        kind: ParticipantFormKind, studyId: UUID, participantId: String,
        deviceIssuer: String? = null, accessCodeId: UUID? = null,
    ): Boolean {
        if (kind != ParticipantFormKind.APP_USAGE) return isActive(studyId, participantId)
        return surveyEnrollment(studyId, participantId, accessCodeId, deviceIssuer) != null
    }

    private fun currentPhone(
        study: UUID, participant: String, enrollment: SurveyEnrollment, deviceIssuer: String?, accessCodeId: UUID?,
    ): Boolean {
        val issuer = "device:${checkNotNull(enrollment.iosKey)}"
        if (deviceIssuer != null && deviceIssuer != issuer) return false
        if (accessCodeId == null) return true
        // Recheck the original issuer on exchange, later reads and submission. A device-issued
        // link must never follow a participant to a replacement phone.
        return connection.prepareStatement("""
            SELECT 1 FROM participant_form_access_codes
            WHERE access_code_id = ? AND study_id = ? AND participant_id = ? AND created_at >= ?
              AND form_kind IN ('APP_USAGE', 'PORTAL')
              AND (issuer_type <> 'DEVICE' OR issued_by = ?)
        """.trimIndent()).use { statement ->
            statement.setObject(1, accessCodeId)
            statement.setObject(2, study)
            statement.setString(3, participant)
            statement.setObject(4, checkNotNull(enrollment.from).utc())
            statement.setString(5, issuer)
            statement.executeQuery().use { it.next() }
        }
    }

    private fun loadLockedWindow(studyId: UUID, participantId: String?): Window {
        if (lockRows) DeletionStudyFence.shared(connection, studyId)
        val state = loadState(studyId, participantId, lockRows) ?: return Window.Unavailable
        return state.window(participantId != null)
    }

    private fun loadState(studyId: UUID, participantId: String?, lock: Boolean = false): State? =
        connection.prepareStatement(windowQuery(lock, StorageLayout.isModern(connection))).use { statement ->
            statement.setString(1, participantId)
            statement.setObject(2, studyId)
            statement.executeQuery().use { rows ->
                if (!rows.next()) null else State(
                    StudyLifecycleStatus.valueOf(rows.getString("lifecycle_status")),
                    rows.getString("participation_status")?.let(ParticipationStatus::valueOf),
                    rows.getObject("collection_closed_at", OffsetDateTime::class.java)?.toInstant(),
                    rows.getObject("elapsed_study_end", OffsetDateTime::class.java)?.toInstant(),
                    rows.getObject("capture_cutoff", OffsetDateTime::class.java)?.toInstant(),
                    rows.getObject("processing_blocked_at", OffsetDateTime::class.java)?.toInstant(),
                    instants(rows, "closed_from").zip(instants(rows, "closed_until")) { from, until -> from..<until },
                )
            }
        }

    /**
     * The participant's newest live enrollment key decides, with the same device-scoped decision order uploads and
     * reminders use. The read shares the caller's transaction with its form write, and an acknowledgment never
     * reads form rows, so a shared study lock suffices; an exclusive one deadlocked code issuance against code exchange.
     */
    private fun consentHalted(studyId: UUID, participantId: String): Boolean =
        consentState(studyId, participantId, requireHistory = true)?.declinedRequiredSources?.isNotEmpty() == true

    /**
     * What those decisions leave for the participants page; null before any device recorded a decision. Only the
     * deciding device's platform can halt the participant: an iOS required source never halts an Android phone.
     */
    fun consentState(studyId: UUID, participantId: String, requireHistory: Boolean = false): ParticipantConsentState? {
        val repository = CollectionSettingsRepository(connection)
        val latest = repository.latest(studyId) ?: return null
        val history = CollectionDecisionRepository(connection).history(studyId, participantId)
        if (requireHistory && history.hasUnresolvedGap(latest)) {
            throw CollectionHistoryIncomplete()
        }
        if (history.isEmpty()) return null
        return participantConsentState(latest, repository.through(studyId, latest.settingsVersion), history.platforms,
            history.current())
    }

    private fun instants(rows: ResultSet, column: String): List<Instant> =
        (rows.getArray(column).array as Array<*>).map { (it as Timestamp).toInstant() }

    fun requireActive(studyId: UUID, participantId: String? = null) {
        if (!isActive(studyId, participantId)) throw CollectionUnavailableException(
            if (participantId == null) CollectionUnavailableException.Scope.STUDY else CollectionUnavailableException.Scope.PARTICIPANT,
        )
    }
}
