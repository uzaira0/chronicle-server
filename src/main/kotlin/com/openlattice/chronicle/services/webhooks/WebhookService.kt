package com.openlattice.chronicle.services.webhooks

import com.openlattice.chronicle.storage.StorageLayout
import com.openlattice.chronicle.storage.withTransaction
import com.openlattice.chronicle.util.RetryBackoff
import com.openlattice.chronicle.observability.ChronicleMetrics
import com.geekbeast.mappers.mappers.ObjectMappers
import com.geekbeast.postgres.PostgresArrays
import com.openlattice.chronicle.configuration.SsrfConfig
import com.openlattice.chronicle.configuration.WebhookConfiguration
import com.openlattice.chronicle.i18n.Messages
import com.openlattice.chronicle.ids.HazelcastIdGenerationService
import com.openlattice.chronicle.services.participantaccess.EnrollmentAccessCodeRepository
import com.openlattice.chronicle.storage.DeletionStudyFence
import com.openlattice.chronicle.storage.StorageResolver
import com.openlattice.chronicle.storage.PinnedPlatformConnection
import com.openlattice.chronicle.services.upload.StorageIngest
import com.openlattice.chronicle.study.ParticipantDataType
import com.openlattice.chronicle.storage.rls.RLSRequestContext
import com.openlattice.chronicle.util.LogSanitizer
import com.openlattice.chronicle.util.SsrfException
import com.openlattice.chronicle.util.SsrfValidator
import com.openlattice.chronicle.util.SsrfViolationType
import com.openlattice.chronicle.webhooks.WebhookCreateRequest
import com.openlattice.chronicle.webhooks.WebhookDeliveryInfo
import com.openlattice.chronicle.webhooks.WebhookDeliveryState
import com.openlattice.chronicle.webhooks.WebhookEventType
import com.openlattice.chronicle.webhooks.WebhookRegistration
import jakarta.annotation.PreDestroy
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.web.server.ResponseStatusException
import java.net.InetAddress
import java.net.Proxy
import java.security.MessageDigest
import java.sql.Connection
import java.sql.ResultSet
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.*
import java.util.concurrent.ExecutorService
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import com.openlattice.chronicle.util.hmacSha256
import javax.net.ssl.SSLException

private fun Connection.prepareWebhookStatement(sql: String) = prepareStatement(
    if (StorageLayout.isModern(this)) sql
        .replace("enabled,", "is_enabled AS enabled,")
        .replace("enabled = true", "is_enabled = true")
        .replace("d.status,", "d.http_status AS status,")
        .replace("status =", "http_status =")
    else sql,
)

/** Exact retries still acknowledge every accepted ID. Only new records belong in the outbox. */
internal fun WebhookService.withStoredSubmission(
    ingest: StorageIngest?, studyId: UUID, participantId: String, dataType: ParticipantDataType, write: () -> Int,
): Int {
    if (ingest == null) return withDataSubmission(studyId, participantId, dataType, write)
    var accepted = 0
    withDataSubmission(studyId, participantId, dataType) {
        accepted = write()
        ingest.freshCount
    }
    return accepted
}

public class WebhookNotFoundException : RuntimeException("Webhook is unavailable")

public open class WebhookService(
    private val storageResolver: StorageResolver,
    private val idGenerationService: HazelcastIdGenerationService,
    private val deliveryExecutor: ExecutorService = newDeliveryExecutor(),
    private val httpClientTemplate: OkHttpClient = newHttpClientTemplate(),
    // Before hostResolver, which callers pass as a trailing lambda.
    private val settings: WebhookConfiguration = WebhookConfiguration(),
    private val hostResolver: (String) -> Array<InetAddress> = { hostname ->
        InetAddress.getAllByName(hostname)
    },
) {
    internal companion object {
        private val logger = LoggerFactory.getLogger(WebhookService::class.java)
        private val mapper = ObjectMappers.newJsonMapper()

        private const val INSERT_WEBHOOK_SQL = """
            INSERT INTO webhook_registrations
                (webhook_id, study_id, url, secret_hash, event_types, description, created_by)
            VALUES (?, ?, ?, ?, ?::text[], ?, ?)
        """

        private const val LIST_WEBHOOKS_SQL = """
            SELECT webhook_id, study_id, url, event_types, enabled, description, created_at
            FROM webhook_registrations
            WHERE study_id = ?
            ORDER BY created_at DESC
        """

        private const val DELETE_WEBHOOK_SQL = """
            DELETE FROM webhook_registrations WHERE webhook_id = ? AND study_id = ?
        """

        // Each application event can have several deliveries, one per matching registration.
        // Those deliveries share the transaction timestamp supplied by the table defaults.
        // They all become ready together after the transaction commits.
        private const val ENQUEUE_EVENT_SQL = """
            INSERT INTO webhook_deliveries
                (delivery_id, webhook_id, event_type, payload, delivery_state, participant_id)
            SELECT gen_random_uuid(), webhook_id, ?, ?::jsonb, 'PENDING', ?
            FROM webhook_registrations
            WHERE study_id = ?
              AND enabled = true
              AND ? = ANY(event_types)
        """

        private const val ENQUEUE_TEST_SQL = """
            INSERT INTO webhook_deliveries
                (delivery_id, webhook_id, event_type, payload, delivery_state)
            SELECT gen_random_uuid(), webhook_id, ?, ?::jsonb, 'PENDING'
            FROM webhook_registrations
            WHERE webhook_id = ?
              AND study_id = ?
              AND enabled = true
        """

        private const val LIST_DELIVERIES_SQL = """
            SELECT d.delivery_id, d.webhook_id, d.event_type, d.status, d.attempt_count,
                   d.created_at, d.last_attempt_at, d.delivery_state, d.outcome_code,
                   d.available_at, d.completed_at
            FROM webhook_registrations w
            LEFT JOIN webhook_deliveries d ON d.webhook_id = w.webhook_id
            WHERE w.webhook_id = ? AND w.study_id = ?
            ORDER BY d.created_at DESC
            LIMIT 50
        """

        private const val CLAIM_NEXT_DELIVERY_SQL = """
            WITH next_delivery AS (
                SELECT delivery_id
                FROM webhook_deliveries
                WHERE ((
                    delivery_state = 'PENDING'
                    AND available_at <= now()
                ) OR (
                    delivery_state = 'IN_FLIGHT'
                    AND lease_expires_at <= now()
                )) AND chronicle_participant_mutation_allowed(study_id, participant_id)
                   AND chronicle_participant_processing_allowed(study_id, participant_id)
                ORDER BY
                    CASE
                        WHEN delivery_state = 'PENDING' THEN available_at
                        ELSE lease_expires_at
                    END,
                    created_at
                FOR UPDATE SKIP LOCKED
                LIMIT 1
            ),
            claimed AS (
                UPDATE webhook_deliveries AS delivery
                SET delivery_state = 'IN_FLIGHT',
                    lease_token = ?,
                    lease_expires_at = now() + interval '60 seconds',
                    completed_at = NULL,
                    updated_at = now()
                FROM next_delivery
                WHERE delivery.delivery_id = next_delivery.delivery_id
                RETURNING delivery.delivery_id,
                          delivery.webhook_id,
                          delivery.event_type,
                          delivery.payload,
                          delivery.attempt_count
            )
            SELECT claimed.delivery_id,
                   claimed.webhook_id,
                   claimed.event_type,
                   claimed.payload,
                   claimed.attempt_count,
                   registration.url,
                   registration.study_id,
                   registration.secret_hash
            FROM claimed
            JOIN webhook_registrations AS registration
              ON registration.webhook_id = claimed.webhook_id
        """

        private const val COMPLETE_DELIVERY_SQL = """
            UPDATE webhook_deliveries
            SET delivery_state = 'SUCCEEDED',
                status = ?,
                attempt_count = attempt_count + 1,
                last_attempt_at = now(),
                outcome_code = NULL,
                completed_at = now(),
                lease_token = NULL,
                lease_expires_at = NULL,
                updated_at = now()
            WHERE delivery_id = ? AND lease_token = ?
        """

        private const val RENEW_DELIVERY_LEASE_SQL = """
            UPDATE webhook_deliveries
            SET lease_expires_at = now() + interval '60 seconds',
                updated_at = now()
            WHERE delivery_id = ?
              AND lease_token = ?
              AND delivery_state = 'IN_FLIGHT'
        """

        private const val FAIL_DELIVERY_SQL = """
            UPDATE webhook_deliveries
            SET delivery_state = 'FAILED',
                status = ?,
                attempt_count = attempt_count + ?,
                last_attempt_at = CASE WHEN ? = 1 THEN now() ELSE last_attempt_at END,
                outcome_code = ?,
                completed_at = now(),
                lease_token = NULL,
                lease_expires_at = NULL,
                updated_at = now()
            WHERE delivery_id = ? AND lease_token = ?
        """

        private const val RESCHEDULE_DELIVERY_SQL = """
            UPDATE webhook_deliveries
            SET delivery_state = 'PENDING',
                status = ?,
                attempt_count = attempt_count + 1,
                last_attempt_at = now(),
                outcome_code = ?,
                available_at = now() + (? * interval '1 second'),
                completed_at = NULL,
                lease_token = NULL,
                lease_expires_at = NULL,
                updated_at = now()
            WHERE delivery_id = ? AND lease_token = ?
        """

        private const val RELEASE_DELIVERY_SQL = """
            UPDATE webhook_deliveries
            SET delivery_state = 'PENDING',
                status = 0,
                outcome_code = ?,
                available_at = now(),
                completed_at = NULL,
                lease_token = NULL,
                lease_expires_at = NULL,
                updated_at = now()
            WHERE delivery_id = ? AND lease_token = ?
        """

        // SSRF protection config for webhook URLs - allows HTTPS to external hosts only.
        private val WEBHOOK_SSRF_CONFIG = SsrfConfig(
            allowedHosts = emptySet(), // We skip host allowlist — rely on IP validation only
            allowedProtocols = setOf("https"),
            blockPrivateIps = true,
            blockLocalhost = true,
            blockLinkLocal = true,
            blockMetadataEndpoints = true,
            validateRedirects = true,
            enabled = true
        )

        private const val EXECUTOR_SHUTDOWN_GRACE_SECONDS = 10L
        private const val EXECUTOR_FORCE_SHUTDOWN_SECONDS = 5L
        private const val MAX_DELIVERY_ATTEMPTS = 5
        private const val SCHEDULED_DISPATCH_TASKS = 4
        private const val NO_HTTP_STATUS = 0
        private const val HTTP_CALL_TIMEOUT_SECONDS = 30L
        private const val MAX_RETRY_AFTER_SECONDS = 3_600L
        // NSS lookups may ignore interruption; cap both running lookups and queued requests.
        private val dnsExecutor = ThreadPoolExecutor(
            4, 4, 0L, TimeUnit.MILLISECONDS, LinkedBlockingQueue(4),
            ThreadFactory { task -> Thread(task, "chronicle-webhook-dns").apply { isDaemon = true } },
            ThreadPoolExecutor.AbortPolicy(),
        )
        private const val DNS_TIMEOUT_SECONDS = 3L
        private val deliveryThreadCounter = AtomicInteger()
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        private fun newDeliveryExecutor(): ExecutorService {
            val threadFactory = ThreadFactory { task ->
                Thread(task, "chronicle-webhook-delivery-${deliveryThreadCounter.incrementAndGet()}").apply {
                    isDaemon = true
                    uncaughtExceptionHandler = Thread.UncaughtExceptionHandler { thread, error ->
                        logger.error("Uncaught webhook worker failure on {}", thread.name, error)
                    }
                }
            }
            return ThreadPoolExecutor(
                2,
                4,
                60L,
                TimeUnit.SECONDS,
                LinkedBlockingQueue(100),
                threadFactory,
                ThreadPoolExecutor.AbortPolicy(),
            )
        }

        private fun newHttpClientTemplate(): OkHttpClient {
            return OkHttpClient.Builder()
                .proxy(Proxy.NO_PROXY)
                .followRedirects(false)
                .followSslRedirects(false)
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(10, TimeUnit.SECONDS)
                .writeTimeout(10, TimeUnit.SECONDS)
                .callTimeout(HTTP_CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .build()
        }

        private fun hashSecret(secret: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
            return digest.digest(secret.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
        }

        public fun computeSignature(payload: String, secret: String): String {
            return "sha256=" + hmacSha256(secret.toByteArray(Charsets.UTF_8), payload)
                .joinToString("") { "%02x".format(it) }
        }

        internal fun parseRetryAfterSeconds(value: String?, now: Instant = Instant.now()): Long? {
            if (value.isNullOrBlank()) return null
            val seconds = value.trim().toLongOrNull()
            if (seconds != null) {
                return seconds.coerceIn(1L, MAX_RETRY_AFTER_SECONDS)
            }
            return try {
                val retryAt = ZonedDateTime.parse(value.trim(), DateTimeFormatter.RFC_1123_DATE_TIME).toInstant()
                Duration.between(now, retryAt).seconds.coerceIn(1L, MAX_RETRY_AFTER_SECONDS)
            } catch (_: Exception) {
                null
            }
        }

        private fun isRetryableHttpStatus(status: Int): Boolean {
            return status == 408 || status == 425 || status == 429 || status in 500..599
        }

        internal fun parseDeliveryUrl(url: String): HttpUrl {
            val parsed = url.toHttpUrlOrNull()
                ?: throw IllegalArgumentException("Webhook URL is invalid")
            require(parsed.username.isEmpty() && parsed.password.isEmpty()) {
                "Webhook URL must not include userinfo"
            }
            require(parsed.fragment == null) { "Webhook URL must not include a fragment" }
            return parsed
        }
    }

    @Suppress("TooGenericExceptionCaught")
    public fun createWebhook(studyId: UUID, userId: String, request: WebhookCreateRequest): WebhookRegistration {
        settings.requireEnabled()
        validateCreateRequest(request)
        // Validate webhook URL against SSRF rules on registration
        validateWebhookUrl(request.url)

        val webhookId = idGenerationService.getNextId()
        val secretHash = if (request.secret.isNotBlank()) hashSecret(request.secret) else ""

        storageResolver.getPlatformStorage().connection.use { connection ->
            connection.withTransaction {
                val activity = EnrollmentAccessCodeRepository(connection).lockActivity(studyId)
                if (activity.hasActiveEnrollment || activity.pendingParticipantIds.isNotEmpty()) throw ResponseStatusException(
                    HttpStatus.CONFLICT,
                    Messages.get("error.webhook.recipientsLocked"),
                )
                connection.prepareStatement(INSERT_WEBHOOK_SQL).use { ps ->
                    ps.setObject(1, webhookId)
                    ps.setObject(2, studyId)
                    ps.setString(3, request.url)
                    ps.setString(4, secretHash)
                    ps.setArray(5, PostgresArrays.createTextArray(
                        ps.connection, request.eventTypes.map { it.name }
                    ))
                    ps.setString(6, request.description)
                    ps.setString(7, userId)
                    ps.executeUpdate()
                }
                connection.commit()
            }
        }

        logger.info(
            "Webhook {} created for studyRef {} by userRef {}",
            webhookId,
            LogSanitizer.stableFingerprint(studyId.toString(), prefix = "study"),
            LogSanitizer.stableFingerprint(userId, prefix = "user")
        )
        return WebhookRegistration(
            webhookId = webhookId,
            studyId = studyId,
            url = request.url,
            eventTypes = request.eventTypes,
            description = request.description,
            createdAt = OffsetDateTime.now()
        )
    }

    public fun listWebhooks(studyId: UUID): List<WebhookRegistration> {
        val webhooks = mutableListOf<WebhookRegistration>()
        storageResolver.getPlatformStorage().connection.use { connection ->
            connection.prepareWebhookStatement(LIST_WEBHOOKS_SQL).use { ps ->
                ps.setObject(1, studyId)
                val rs = ps.executeQuery()
                while (rs.next()) {
                    webhooks.add(mapWebhookRegistration(rs))
                }
            }
        }
        return webhooks
    }

    public fun deleteWebhook(studyId: UUID, webhookId: UUID) {
        storageResolver.getPlatformStorage().connection.use { connection ->
            connection.prepareStatement(DELETE_WEBHOOK_SQL).use { ps ->
                ps.setObject(1, webhookId)
                ps.setObject(2, studyId)
                val deleted = ps.executeUpdate()
                if (deleted == 0) throw WebhookNotFoundException()
            }
        }
        logger.info(
            "Webhook {} deleted for studyRef {}",
            webhookId,
            LogSanitizer.stableFingerprint(studyId.toString(), prefix = "study")
        )
    }

    public fun getDeliveries(studyId: UUID, webhookId: UUID): List<WebhookDeliveryInfo> {
        val deliveries = mutableListOf<WebhookDeliveryInfo>()
        storageResolver.getPlatformStorage().connection.use { connection ->
            connection.prepareWebhookStatement(LIST_DELIVERIES_SQL).use { ps ->
                ps.setObject(1, webhookId)
                ps.setObject(2, studyId)
                val rs = ps.executeQuery()
                if (!rs.next()) throw WebhookNotFoundException()
                do {
                    val deliveryId = rs.getObject("delivery_id", UUID::class.java)
                    if (deliveryId != null) {
                        deliveries.add(WebhookDeliveryInfo(
                            deliveryId = deliveryId,
                            webhookId = rs.getObject("webhook_id", UUID::class.java),
                            eventType = WebhookEventType.valueOf(rs.getString("event_type")),
                            status = rs.getInt("status"),
                            attemptCount = rs.getInt("attempt_count"),
                            createdAt = rs.getObject("created_at", OffsetDateTime::class.java),
                            lastAttemptAt = rs.getObject("last_attempt_at", OffsetDateTime::class.java),
                            deliveryState = WebhookDeliveryState.valueOf(rs.getString("delivery_state")),
                            outcomeCode = rs.getString("outcome_code"),
                            availableAt = rs.getObject("available_at", OffsetDateTime::class.java),
                            completedAt = rs.getObject("completed_at", OffsetDateTime::class.java),
                        ))
                    }
                } while (rs.next())
            }
        }
        return deliveries
    }

    /** The collection fence must already own a transaction before any data is written. */
    public fun withDataSubmission(
        studyId: UUID, participantId: String, dataType: ParticipantDataType, write: () -> Int,
    ): Int {
        val storage = storageResolver.getPlatformStorage()
        val connection = checkNotNull(PinnedPlatformConnection.owningConnection(storage)) {
            "Collected data and its webhook outbox require the collection transaction"
        }
        val count = write()
        if (count > 0 && enqueueEvent(connection, studyId, WebhookEventType.DATA_SUBMITTED,
                WebhookPayload.DataSubmitted(ParticipantRef.fromParticipantId(participantId), dataType, count)) > 0) {
            PinnedPlatformConnection.afterCommit(storage, this) { tryDispatch() }
        }
        return count
    }

    /**
     * Persists one delivery per matching registration using the caller's transaction.
     * This method never submits executor work and therefore cannot escape a rollback.
     */
    public fun enqueueEvent(
        connection: Connection,
        studyId: UUID,
        eventType: WebhookEventType,
        data: WebhookPayload,
    ): Int {
        if (!settings.enabled) return 0
        val payload = eventPayload(studyId, eventType, data)
        connection.prepareWebhookStatement(ENQUEUE_EVENT_SQL).use { statement ->
            statement.setString(1, eventType.name)
            statement.setString(2, payload)
            val participant = when (data) {
                is WebhookPayload.DataSubmitted -> data.participantRef
                is WebhookPayload.ParticipantEnrolled -> data.participantRef
                is WebhookPayload.StudyStatusChanged, is WebhookPayload.Test -> null
            }
            statement.setString(3, participant?.participantId)
            statement.setObject(4, studyId)
            statement.setString(5, eventType.name)
            return statement.executeUpdate()
        }
    }

    public fun testWebhook(studyId: UUID, webhookId: UUID) {
        settings.requireEnabled()
        val eventType = WebhookEventType.STUDY_STATUS_CHANGED
        val payload = eventPayload(studyId, eventType, WebhookPayload.Test())
        val inserted = storageResolver.getPlatformStorage().connection.use { connection ->
            connection.prepareWebhookStatement(ENQUEUE_TEST_SQL).use { statement ->
                statement.setString(1, eventType.name)
                statement.setString(2, payload)
                statement.setObject(3, webhookId)
                statement.setObject(4, studyId)
                statement.executeUpdate()
            }
        }
        if (inserted == 0) {
            throw WebhookNotFoundException()
        }

        tryDispatch()
    }

    private fun eventPayload(
        studyId: UUID,
        eventType: WebhookEventType,
        data: WebhookPayload,
    ): String {
        return mapper.writeValueAsString(
            mapOf(
                "eventType" to eventType.name,
                "studyId" to studyId.toString(),
                "timestamp" to OffsetDateTime.now().toString(),
                "data" to data,
            )
        )
    }

    private fun tryDispatch(): Boolean = if (!settings.enabled) false else try {
        deliveryExecutor.execute(DeliveryTask())
        true
    } catch (_: RejectedExecutionException) {
        logger.debug("Webhook dispatcher queue is full; persisted deliveries remain pending")
        false
    }

    /**
     * Restart and lease-expiry recovery. Small claim tasks let PostgreSQL's SKIP LOCKED
     * distribute work without occupying executor threads during backoff.
     */
    @Scheduled(fixedDelay = 2_000L)
    public fun dispatchPendingDeliveries(): Unit = RLSRequestContext.withSystemContext {
        // Rows queued before webhooks were turned off stay pending and are never sent.
        if (!settings.enabled) return@withSystemContext
        repeat(SCHEDULED_DISPATCH_TASKS) {
            if (!tryDispatch()) return@withSystemContext
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private fun claimNextDelivery(): ClaimedDelivery? {
        return try {
            RLSRequestContext.withSystemContext {
                storageResolver.getPlatformStorage().connection.use { connection ->
                    val leaseToken = UUID.randomUUID()
                    connection.prepareStatement(CLAIM_NEXT_DELIVERY_SQL).use { statement ->
                        statement.setObject(1, leaseToken)
                        statement.executeQuery().use { resultSet ->
                            if (!resultSet.next()) {
                                null
                            } else {
                                ClaimedDelivery(
                                    deliveryId = resultSet.getObject("delivery_id", UUID::class.java),
                                    webhookId = resultSet.getObject("webhook_id", UUID::class.java),
                                    studyId = resultSet.getObject("study_id", UUID::class.java),
                                    url = resultSet.getString("url"),
                                    secretHash = resultSet.getString("secret_hash"),
                                    eventType = WebhookEventType.valueOf(resultSet.getString("event_type")),
                                    payload = resultSet.getString("payload"),
                                    attemptCount = resultSet.getInt("attempt_count"),
                                    leaseToken = leaseToken,
                                )
                            }
                        }
                    }
                }
            }
        } catch (ex: Exception) {
            logger.error("Failed to claim a pending webhook delivery", ex)
            null
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private fun persistOutcome(claim: ClaimedDelivery, outcome: DeliveryOutcome) {
        try {
            RLSRequestContext.withSystemContext {
                storageResolver.getPlatformStorage().connection.use { connection ->
                    val updated = when {
                        outcome.successful -> completeDelivery(connection, claim, outcome.status)
                        outcome.terminal -> failDelivery(connection, claim, outcome)
                        !outcome.consumeAttempt -> releaseDelivery(connection, claim, outcome.outcomeCode)
                        claim.attemptCount + 1 >= MAX_DELIVERY_ATTEMPTS ->
                            failDelivery(connection, claim, outcome)
                        else -> rescheduleDelivery(connection, claim, outcome)
                    }
                    if (updated == 0) {
                        logger.warn(
                            "Ignored stale webhook completion for delivery {} lease {}",
                            claim.deliveryId,
                            claim.leaseToken,
                        )
                    }
                }
            }
        } catch (ex: Exception) {
            // Leave the lease intact. Expiry replays the same stable delivery ID,
            // preserving at-least-once behavior after a remote response.
            logger.error(
                "Failed to persist webhook outcome for delivery {}; lease will be replayed",
                claim.deliveryId,
                ex,
            )
        }
    }

    private fun completeDelivery(connection: Connection, claim: ClaimedDelivery, status: Int): Int {
        connection.prepareWebhookStatement(COMPLETE_DELIVERY_SQL).use { statement ->
            statement.setInt(1, status)
            statement.setObject(2, claim.deliveryId)
            statement.setObject(3, claim.leaseToken)
            return statement.executeUpdate()
        }
    }

    private fun failDelivery(
        connection: Connection,
        claim: ClaimedDelivery,
        outcome: DeliveryOutcome,
    ): Int {
        val consumed = if (outcome.consumeAttempt) 1 else 0
        connection.prepareWebhookStatement(FAIL_DELIVERY_SQL).use { statement ->
            statement.setInt(1, outcome.status)
            statement.setInt(2, consumed)
            statement.setInt(3, consumed)
            statement.setString(4, outcome.outcomeCode)
            statement.setObject(5, claim.deliveryId)
            statement.setObject(6, claim.leaseToken)
            return statement.executeUpdate().also { updated ->
                if (updated == 1) ChronicleMetrics.recordBackgroundTaskFailure(ChronicleMetrics.BackgroundTask.WEBHOOK_DELIVERY)
            }
        }
    }

    private fun rescheduleDelivery(
        connection: Connection,
        claim: ClaimedDelivery,
        outcome: DeliveryOutcome,
    ): Int {
        val delaySeconds = outcome.retryDelaySeconds
            ?.coerceIn(1L, MAX_RETRY_AFTER_SECONDS)
            ?: RetryBackoff.delaySeconds(claim.attemptCount)
        connection.prepareWebhookStatement(RESCHEDULE_DELIVERY_SQL).use { statement ->
            statement.setInt(1, outcome.status)
            statement.setString(2, outcome.outcomeCode)
            statement.setLong(3, delaySeconds)
            statement.setObject(4, claim.deliveryId)
            statement.setObject(5, claim.leaseToken)
            return statement.executeUpdate()
        }
    }

    private fun releaseDelivery(
        connection: Connection,
        claim: ClaimedDelivery,
        outcomeCode: String?,
    ): Int {
        connection.prepareWebhookStatement(RELEASE_DELIVERY_SQL).use { statement ->
            statement.setString(1, outcomeCode)
            statement.setObject(2, claim.deliveryId)
            statement.setObject(3, claim.leaseToken)
            return statement.executeUpdate()
        }
    }

    /**
     * Validates a webhook URL against SSRF rules.
     * Called on registration AND before each delivery (prevents DNS rebinding).
     */
    // reason: SSRF validation legitimately rejects via several IllegalArgumentException paths; the
    // broad catch wraps any parser/resolver failure into a rejection while passing validation
    // errors through unchanged
    @Suppress("ThrowsCount", "TooGenericExceptionCaught")
    private fun validateWebhookUrl(url: String) {
        try {
            val httpUrl = parseDeliveryUrl(url)
            SsrfValidator.validateProtocol(httpUrl.scheme, WEBHOOK_SSRF_CONFIG)
            SsrfValidator.validateHostSafety(httpUrl.host, WEBHOOK_SSRF_CONFIG)
            SsrfValidator.validateAndResolve(httpUrl.host, WEBHOOK_SSRF_CONFIG, hostResolver)
        } catch (ex: IllegalArgumentException) {
            throw ex
        } catch (ex: Exception) {
            throw IllegalArgumentException("Webhook URL rejected by SSRF validation: ${ex.message}", ex)
        }
    }

    private fun resolveWithDeadline(host: String): Array<InetAddress> {
        val lookup = try {
            dnsExecutor.submit<Array<InetAddress>> { hostResolver(host) }
        } catch (_: RejectedExecutionException) {
            throw SsrfException.dnsResolutionFailed(host)
        }
        return try {
            lookup.get(DNS_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        } catch (_: java.util.concurrent.TimeoutException) {
            lookup.cancel(true)
            throw SsrfException.dnsResolutionFailed(host)
        } catch (_: InterruptedException) {
            lookup.cancel(true)
            Thread.currentThread().interrupt()
            throw SsrfException.dnsResolutionFailed(host)
        } catch (failure: java.util.concurrent.ExecutionException) {
            throw (failure.cause ?: failure)
        }
    }

    internal fun buildDeliveryClient(httpUrl: HttpUrl): OkHttpClient {
        val pinnedDns = SsrfValidator.createPinnedDns(httpUrl, WEBHOOK_SSRF_CONFIG, ::resolveWithDeadline)
        return httpClientTemplate.newBuilder()
            .dns(pinnedDns)
            .proxy(Proxy.NO_PROXY)
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .callTimeout(HTTP_CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .build()
    }

    // One claim performs one HTTP attempt. Retry count and backoff live in PostgreSQL so
    // process restarts do not reset them and worker threads never sleep between attempts.
    @Suppress("TooGenericExceptionCaught")
    private fun deliverWebhook(claim: ClaimedDelivery): DeliveryOutcome {
        val httpUrl: HttpUrl
        val client: OkHttpClient
        try {
            // Parse once with OkHttp so the DNS pin and the request use the exact same
            // canonical hostname (including case folding and IDN normalization).
            httpUrl = parseDeliveryUrl(claim.url)
            SsrfValidator.validateProtocol(httpUrl.scheme, WEBHOOK_SSRF_CONFIG)
            SsrfValidator.validateHostSafety(httpUrl.host, WEBHOOK_SSRF_CONFIG)
            client = buildDeliveryClient(httpUrl)
        } catch (ex: SsrfException) {
            if (ex.violationType == SsrfViolationType.DNS_RESOLUTION_FAILED) {
                logger.warn("Webhook {} DNS resolution failed transiently", claim.webhookId)
                return DeliveryOutcome(
                    status = NO_HTTP_STATUS,
                    outcomeCode = "dns_resolution",
                )
            }
            logger.warn(
                "Webhook {} delivery blocked by SSRF validation: {}",
                claim.webhookId,
                LogSanitizer.sanitize(ex.message ?: ""),
            )
            return DeliveryOutcome(
                status = NO_HTTP_STATUS,
                outcomeCode = "ssrf_validation",
                terminal = true,
                consumeAttempt = false,
            )
        } catch (ex: Exception) {
            logger.warn(
                "Webhook {} delivery setup failed transiently: {}",
                claim.webhookId,
                LogSanitizer.sanitize(ex.message ?: ""),
            )
            return DeliveryOutcome(
                status = NO_HTTP_STATUS,
                outcomeCode = "delivery_setup",
            )
        }

        return RLSRequestContext.withSystemContext {
            storageResolver.getPlatformStorage().connection.use { connection ->
                connection.withTransaction {
                    DeletionStudyFence.shared(connection, claim.studyId)
                    val outcome = connection.prepareStatement("""
                        SELECT chronicle_participant_mutation_allowed(study_id, participant_id),
                               chronicle_participant_processing_allowed(study_id, participant_id) AS processing_allowed
                        FROM webhook_deliveries WHERE delivery_id = ? AND lease_token = ?
                    """.trimIndent()).use { statement ->
                        statement.setObject(1, claim.deliveryId)
                        statement.setObject(2, claim.leaseToken)
                        statement.executeQuery().use { result ->
                            when {
                                !result.next() || !result.getBoolean(1) -> DeliveryOutcome(
                                    status = NO_HTTP_STATUS, outcomeCode = "erasure_revoked", terminal = true)
                                !result.getBoolean("processing_allowed") -> DeliveryOutcome(
                                    status = NO_HTTP_STATUS, outcomeCode = "processing_blocked", consumeAttempt = false)
                                else -> deliverWebhook(connection, claim, httpUrl, client)
                            }
                        }
                    }
                    connection.commit()
                    outcome
                }
            }
        }
    }

    private fun deliverWebhook(connection: Connection, claim: ClaimedDelivery, httpUrl: HttpUrl, client: OkHttpClient): DeliveryOutcome {

        /*
         * DNS validation happens before this renewal. If it outlived the original
         * lease, another worker may already own the row; never send from a stale
         * claim. The renewed lease exceeds OkHttp's absolute call timeout.
         */
        val renewed = connection.prepareStatement(RENEW_DELIVERY_LEASE_SQL).use { statement ->
            statement.setObject(1, claim.deliveryId)
            statement.setObject(2, claim.leaseToken)
            statement.executeUpdate() == 1
        }
        if (!renewed) {
            return DeliveryOutcome(
                status = NO_HTTP_STATUS,
                outcomeCode = "lease_lost",
                consumeAttempt = false,
            )
        }

        try {
            // Keep the hostname in the request so OkHttp performs normal SNI and certificate
            // hostname verification; only DNS resolution is pinned. The stable delivery ID
            // lets receivers deduplicate the required at-least-once replay behavior.
            val request = Request.Builder()
                .url(httpUrl)
                .post(claim.payload.toRequestBody(JSON_MEDIA_TYPE))
                .header("X-Chronicle-Event", claim.eventType.name)
                .header("X-Chronicle-Delivery", claim.deliveryId.toString())
                .header("X-Chronicle-Signature", computeSignature(claim.payload, claim.secretHash))
                .header("X-Chronicle-Signature-Key", "sha256-secret-hash")
                .build()
            client.newCall(request).execute().use { response ->
                if (response.isSuccessful) {
                    return DeliveryOutcome(
                        status = response.code,
                        outcomeCode = null,
                        successful = true,
                    )
                }
                val retryable = isRetryableHttpStatus(response.code)
                return DeliveryOutcome(
                    status = response.code,
                    outcomeCode = "http_status",
                    terminal = !retryable,
                    retryDelaySeconds = if (retryable) {
                        parseRetryAfterSeconds(response.header("Retry-After"))
                    } else {
                        null
                    },
                )
            }
        } catch (ex: SSLException) {
            logger.warn(
                "Webhook TLS validation failed for delivery {} webhook {}",
                claim.deliveryId,
                claim.webhookId,
            )
            return DeliveryOutcome(
                status = NO_HTTP_STATUS,
                outcomeCode = "tls_failure",
                terminal = true,
            )
        } catch (ex: Exception) {
            /*
             * OkHttp reports ordinary socket timeouts as InterruptedIOException too.
             * Only the thread's interrupt flag is authoritative here; otherwise a
             * network timeout would poison this pooled worker and suppress retries.
             */
            if (Thread.currentThread().isInterrupted) {
                Thread.currentThread().interrupt()
                logger.warn(
                    "Webhook delivery interrupted for delivery {} webhook {} eventType {}",
                    claim.deliveryId,
                    claim.webhookId,
                    claim.eventType,
                )
                return DeliveryOutcome(
                    status = NO_HTTP_STATUS,
                    outcomeCode = "interrupted",
                    consumeAttempt = false,
                )
            }
            logger.warn(
                "Webhook delivery attempt for delivery {} webhook {} failed: {}",
                claim.deliveryId,
                claim.webhookId,
                LogSanitizer.sanitize(ex.message ?: ""),
            )
            return DeliveryOutcome(
                status = NO_HTTP_STATUS,
                outcomeCode = "transport_failure",
            )
        }
    }

    @PreDestroy
    public fun shutdown() {
        deliveryExecutor.shutdown()
        try {
            if (!deliveryExecutor.awaitTermination(EXECUTOR_SHUTDOWN_GRACE_SECONDS, TimeUnit.SECONDS)) {
                deliveryExecutor.shutdownNow()
                if (!deliveryExecutor.awaitTermination(EXECUTOR_FORCE_SHUTDOWN_SECONDS, TimeUnit.SECONDS)) {
                    logger.error("Webhook delivery executor did not terminate after forced shutdown")
                }
            }
        } catch (ex: InterruptedException) {
            deliveryExecutor.shutdownNow()
            Thread.currentThread().interrupt()
            logger.warn("Webhook delivery executor shutdown was interrupted")
        }
    }

    private fun validateCreateRequest(request: WebhookCreateRequest) {
        require(request.url.isNotBlank()) { "Webhook URL is required" }
        require(request.url.length <= 2048) { "Webhook URL exceeds maximum length" }
        require(request.url.startsWith("https://", ignoreCase = true)) { "Webhook URL must use HTTPS" }
        require(request.secret.isNotBlank()) { "Webhook secret is required" }
        require(request.secret.length in 32..255) { "Webhook secret must be between 32 and 255 characters" }
        require(request.eventTypes.isNotEmpty()) { "At least one event type is required" }
        require(request.description.length <= 1000) { "Description exceeds maximum length" }
    }

    private inner class DeliveryTask : Runnable {
        @Suppress("TooGenericExceptionCaught")
        override fun run() {
            val claim = claimNextDelivery() ?: return
            val outcome = try {
                deliverWebhook(claim)
            } catch (ex: Exception) {
                logger.error(
                    "Webhook worker failed for delivery {} webhook {} eventType {}",
                    claim.deliveryId,
                    claim.webhookId,
                    claim.eventType,
                    ex,
                )
                DeliveryOutcome(
                    status = NO_HTTP_STATUS,
                    outcomeCode = if (Thread.currentThread().isInterrupted) {
                        "interrupted"
                    } else {
                        "worker_failure"
                    },
                    consumeAttempt = !Thread.currentThread().isInterrupted,
                )
            }
            persistOutcome(claim, outcome)
        }
    }

    private data class DeliveryOutcome(
        val status: Int,
        val outcomeCode: String?,
        val successful: Boolean = false,
        val terminal: Boolean = false,
        val consumeAttempt: Boolean = true,
        val retryDelaySeconds: Long? = null,
    )

    private data class ClaimedDelivery(
        val deliveryId: UUID,
        val webhookId: UUID,
        val studyId: UUID,
        val url: String,
        val secretHash: String,
        val eventType: WebhookEventType,
        val payload: String,
        val attemptCount: Int,
        val leaseToken: UUID,
    )

    private fun mapWebhookRegistration(rs: ResultSet): WebhookRegistration {
        val eventTypesArray = rs.getArray("event_types")
        val eventTypes = if (eventTypesArray != null) {
            (eventTypesArray.array as Array<*>)
                .filterIsInstance<String>()
                .map { WebhookEventType.valueOf(it) }
                .toSet()
        } else emptySet()

        return WebhookRegistration(
            webhookId = rs.getObject("webhook_id", UUID::class.java),
            studyId = rs.getObject("study_id", UUID::class.java),
            url = rs.getString("url"),
            eventTypes = eventTypes,
            enabled = rs.getBoolean("enabled"),
            description = rs.getString("description"),
            createdAt = rs.getObject("created_at", OffsetDateTime::class.java)
        )
    }
}

/**
 * Refuses, naming the reason, when this deployment turned webhooks off. A file-level function, not a member:
 * WebhookService is at detekt's TooManyFunctions threshold.
 */
private fun WebhookConfiguration.requireEnabled() {
    if (!enabled) {
        throw ResponseStatusException(HttpStatus.CONFLICT, Messages.get("error.webhook.disabled"))
    }
}
