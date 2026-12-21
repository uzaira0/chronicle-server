package com.openlattice.chronicle.services.delete

import com.openlattice.chronicle.storage.withTransaction
import com.fasterxml.jackson.core.type.TypeReference
import com.geekbeast.mappers.mappers.ObjectMappers
import com.openlattice.chronicle.auditing.AuditEventType
import com.openlattice.chronicle.auditing.AuditableEvent
import com.openlattice.chronicle.auditing.AuditingComponent
import com.openlattice.chronicle.auditing.AuditingManager
import com.openlattice.chronicle.auditing.AuditedTransactionBuilder
import com.openlattice.chronicle.auditing.AuditObservation
import com.openlattice.chronicle.authorization.AclKey
import com.openlattice.chronicle.authorization.SystemUser
import com.openlattice.chronicle.ids.IdConstants
import com.openlattice.chronicle.mapstores.stats.ParticipantStatsCache
import com.openlattice.chronicle.mapstores.stats.TransactionOnlyParticipantStatsCache
import com.openlattice.chronicle.observability.ChronicleMetrics
import com.openlattice.chronicle.services.apikeys.ApiKeyService
import com.openlattice.chronicle.storage.DeletionStudyFence
import com.openlattice.chronicle.storage.ConsentCopyPending
import com.openlattice.chronicle.storage.ConsentRecovery
import com.openlattice.chronicle.storage.StorageResolver
import com.openlattice.chronicle.storage.rls.RLSRequestContext
import com.openlattice.chronicle.util.LogSanitizer
import java.nio.charset.StandardCharsets
import java.sql.Connection
import com.openlattice.chronicle.util.SqlFailures
import java.sql.SQLException
import java.time.Clock
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID
import org.slf4j.LoggerFactory

public enum class DataDeletionMode {
    COLLECTED_DATA_PURGE,
    WITHDRAW_AND_ERASE,
    STUDY_ERASURE,
}

internal data class ParticipantQuarantineDecision<T>(
    val result: T,
    val createOperation: Boolean,
    val auditEvent: AuditableEvent? = null,
)

internal data class ParticipantQuarantineTransactionResult<T>(
    val result: T,
    val operationId: UUID?,
)

internal data class RestoredDeletionOperation(
    val operationId: UUID,
    val studyId: UUID,
    val participantRef: String?,
    val participantId: String?,
    val participantBlockToken: String?,
    val mode: DataDeletionMode,
    val status: String,
    val requestedBy: String,
    val idempotencyKey: UUID,
    val cancelledBy: String?,
    val cancelledAt: OffsetDateTime?,
    val hasSourceTombstone: Boolean,
    val startedAt: OffsetDateTime? = null,
)

internal data class ClaimedDeletion(
    val operation: DataDeletionOperation,
    val leaseToken: UUID,
)

private data class ClaimedDeletionAuditEvent(
    val eventId: UUID,
    val operationId: UUID,
    val studyId: UUID,
    val eventType: AuditEventType,
    val description: String,
    val data: Map<String, Any>,
    val eventTimestamp: OffsetDateTime,
    val leaseToken: UUID,
)

internal class DeletionLeaseLostException(operationId: UUID) :
    IllegalStateException("Deletion worker lease was lost for operation $operationId")

internal class DeletionRetryStatePersistenceException(
    operationId: UUID,
    persistenceFailure: Exception,
    deletionFailure: Exception,
) : IllegalStateException(
    "Unable to persist retry state for deletion operation $operationId",
    persistenceFailure,
) {
    init {
        addSuppressed(deletionFailure)
    }
}

/**
 * Durable, resumable owner of Chronicle erasure.
 *
 * All participant assets come from [ChronicleDataAssetRegistry]. Queuing immediately
 * revokes form access and V50's restrictive RLS policy makes the subject's rows
 * inaccessible to the application role. Physical erasure starts only when an owner runs it
 * ([eraseNow]); time alone never erases. Each asset is deleted and then independently
 * verified before a non-identifying proof tombstone is committed.
 */
public open class DataDeletionOrchestrator(
    private val storageResolver: StorageResolver,
    override val auditingManager: AuditingManager,
    private val participantStatsCache: ParticipantStatsCache,
    private val clock: Clock = Clock.systemUTC(),
) : AuditingComponent {
    internal constructor(
        storageResolver: StorageResolver,
        auditingManager: AuditingManager,
        clock: Clock = Clock.systemUTC(),
    ) : this(
        storageResolver,
        auditingManager,
        TransactionOnlyParticipantStatsCache,
        clock,
    )

    internal companion object {
        internal const val DELETION_AUDIT_EVENT_ID = "deletionAuditEventId"
        private val logger = LoggerFactory.getLogger(DataDeletionOrchestrator::class.java)
        internal const val REGISTRY_VERSION = 1
        // The scheduler only resumes erasures an owner already started: a dead worker's run or a failed attempt.
        private const val RESUMABLE_OPERATION_PREDICATE_SQL = """
            (${DeletionOperationRepository.INTERRUPTED_ERASURE_SQL}
             OR (operation.status = 'FAILED' AND operation.started_at IS NOT NULL AND operation.next_attempt_at <= now()))
        """
        private const val MAX_PROCESS_BATCH = 25
        private const val MAX_AUDIT_PUBLISH_BATCH = 25
        private const val AUDIT_PUBLISH_LEASE_MINUTES = 5L
        private val AUDIT_DATA_TYPE = object : TypeReference<Map<String, Any>>() {}
    }

    private val operationQueries = DeletionOperationQueries(::now, ::enqueueDeletionAuditEvent)

    private val erasureOperations = DeletionErasureOperations(storageResolver, ::now, logger)
    private val mapper = ObjectMappers.newJsonMapper()

    public open fun quarantineParticipant(
        studyId: UUID,
        participantId: String,
        mode: DataDeletionMode,
        requestedBy: String,
        idempotencyKey: UUID,
    ): UUID = requireNotNull(
        quarantineParticipantAtomically(
            studyId = studyId,
            participantId = participantId,
            mode = mode,
            requestedBy = requestedBy,
            idempotencyKey = idempotencyKey,
        ) { ParticipantQuarantineDecision(Unit, createOperation = true) }.operationId,
    ) { "Participant quarantine operation was not created" }

    /**
     * Commits caller-owned authorization/status changes and the participant deletion ledger
     * in one database transaction. The callback runs before operation creation and must use
     * only the supplied connection; a false decision commits no deletion operation.
     * Its optional audit event is enqueued after operation creation in the same transaction.
     */
    internal open fun <T> quarantineParticipantAtomically(
        studyId: UUID,
        participantId: String,
        mode: DataDeletionMode,
        requestedBy: String,
        idempotencyKey: UUID,
        transaction: (Connection) -> ParticipantQuarantineDecision<T>,
    ): ParticipantQuarantineTransactionResult<T> {
        require(mode != DataDeletionMode.STUDY_ERASURE) { "Participant deletion cannot use STUDY_ERASURE" }
        require(participantId.isNotBlank()) { "participantId must not be blank" }
        storageResolver.requireDeletionStorageColocated(studyId)
        val now = now()
        val participantRef = LogSanitizer.stableFingerprint(participantId, "participant")

        var insertedNewOperation: Boolean? = null
        val result = participantStatsCache.quarantineParticipant(studyId, participantId) {
            storageResolver.getPlatformStorage().connection.use { connection ->
                AuditedTransactionBuilder<ParticipantQuarantineTransactionResult<T>>(connection, auditingManager)
                .transaction {
                    DeletionStudyFence.exclusive(connection, studyId)
                    val decision = transaction(connection)
                    val quarantine = if (decision.createOperation) {
                        operationQueries.createParticipantQuarantine(
                            connection = connection,
                            request = ParticipantQuarantineRequest(
                                studyId = studyId,
                                participantId = participantId,
                                participantRef = participantRef,
                                mode = mode,
                                requestedBy = requestedBy,
                                idempotencyKey = idempotencyKey,
                                now = now,
                            ),
                        ).also { insertedNewOperation = it.inserted }
                    } else {
                        null
                    }
                    decision.auditEvent?.let { event ->
                        enqueueDeletionAuditEvent(
                            connection = connection,
                            operationId = checkNotNull(quarantine).operationId,
                            studyId = studyId,
                            eventType = event.eventType,
                            actor = requestedBy,
                            description = event.description,
                            data = event.data,
                        )
                    }
                    ParticipantQuarantineTransactionResult(decision.result, quarantine?.operationId)
                }.audit { emptyList() }.buildAndRun()
            }
        }
        insertedNewOperation?.let { inserted ->
            ChronicleMetrics.dataDeletionOperationsTotal.labels(
                mode.name,
                if (inserted) "quarantined" else "idempotent_replay",
            ).inc()
        }
        return result
    }

    /**
     * Commits the study quarantine and its caller-owned lifecycle changes together.
     *
     * The callback receives whether this request inserted the operation. It must use the
     * supplied connection and must not commit it. Any callback, audit, or commit failure
     * rolls the deletion ledger and lifecycle state back together.
     */
    public open fun quarantineStudyAtomically(
        studyId: UUID,
        requestedBy: String,
        idempotencyKey: UUID,
        transaction: (Connection, UUID, Boolean) -> Unit,
    ): UUID {
        storageResolver.requireDeletionStorageColocated(studyId)
        val now = now()
        val result = participantStatsCache.quarantineStudy(studyId) {
            storageResolver.getPlatformStorage().connection.use { connection ->
                AuditedTransactionBuilder<StudyQuarantineResult>(connection, auditingManager)
                .transaction {
                    DeletionStudyFence.exclusive(connection, studyId)
                    val quarantine = operationQueries.createStudyQuarantine(
                        connection = connection,
                        studyId = studyId,
                        requestedBy = requestedBy,
                        idempotencyKey = idempotencyKey,
                        now = now,
                    )
                    transaction(connection, quarantine.operationId, quarantine.inserted)
                    quarantine
                }.audit { emptyList() }.buildAndRun()
            }
        }
        ChronicleMetrics.dataDeletionOperationsTotal.labels(
            DataDeletionMode.STUDY_ERASURE.name,
            if (result.inserted) "quarantined" else "idempotent_replay",
        ).inc()
        return result.operationId
    }

    /**
     * Re-arms an operation captured immediately before an older database backup was restored.
     * Physical erasure still belongs to this orchestrator and its canonical asset registry; the
     * restore workflow supplies only the durable operation identity.
     */
    internal open fun reconcileRestoredOperation(operation: RestoredDeletionOperation): Boolean {
        require(operation.status != "PREVIEW") { "A restore checkpoint cannot contain an uncommitted deletion preview" }
        storageResolver.requireDeletionStorageColocated(operation.studyId)

        val reconcile = {
            storageResolver.getPlatformStorage().connection.use { connection ->
                connection.withTransaction {
                    DeletionStudyFence.exclusive(connection, operation.studyId)
                    operationQueries.validateRestoredOperationIdentity(connection, operation)
                    if (operation.status == "CANCELLED") {
                        operationQueries.reconcileRestoredCancellation(connection, operation)
                    } else {
                        operationQueries.rearmRestoredOperation(connection, operation)
                    }
                    connection.commit()
                    operation.hasSourceTombstone
                }
            }
        }

        return if (operation.mode == DataDeletionMode.STUDY_ERASURE) {
            participantStatsCache.quarantineStudy(operation.studyId, reconcile)
        } else {
            val participantId = requireNotNull(operation.participantId) {
                "Participant deletion checkpoint is missing participantId"
            }
            participantStatsCache.quarantineParticipant(operation.studyId, participantId, reconcile)
        }
    }

    /** A source tombstone is replayable only after the restored rows have been erased again. */
    internal open fun processRestoredCompletedOperation(operationId: UUID) {
        RLSRequestContext.withDeletionWorkerContext {
            publishPendingDeletionAuditEvents()
            val claim = claimOperation(DeletionOperationRepository.ERASABLE_SQL, operationId)
                ?: error("Restored completed deletion operation is not claimable")
            eraseAndVerify(claim)
        }
        check(getOperation(operationId).status == "COMPLETED") {
            "Restored completed deletion operation did not reach COMPLETED"
        }
    }

    public open fun cancelStudyErasure(studyId: UUID, cancelledBy: String): Int =
        cancelStudyErasureTransaction(
            studyId = studyId,
            cancelledBy = cancelledBy,
            rejectStartedErasure = false,
        ) { _, _ -> }

    /**
     * Cancels every not-yet-started study erasure and commits caller-owned lifecycle changes
     * in the same transaction. A started or completed erasure makes cancellation fail closed.
     */
    public open fun cancelStudyErasureAtomically(
        studyId: UUID,
        cancelledBy: String,
        transaction: (Connection, Int) -> Unit,
    ): Int = cancelStudyErasureTransaction(
        studyId = studyId,
        cancelledBy = cancelledBy,
        rejectStartedErasure = true,
        transaction = transaction,
    )

    private fun cancelStudyErasureTransaction(
        studyId: UUID,
        cancelledBy: String,
        rejectStartedErasure: Boolean,
        transaction: (Connection, Int) -> Unit,
    ): Int {
        val actor = cancelledBy.trim()
        require(actor.isNotEmpty()) { "cancelledBy is required" }
        require(actor.length <= 255) { "cancelledBy exceeds 255 characters" }
        val cancelledOperationIds = storageResolver.getPlatformStorage().connection.use { connection ->
            AuditedTransactionBuilder<List<UUID>>(connection, auditingManager)
            .transaction {
                DeletionStudyFence.exclusive(connection, studyId)
                val operationIds = operationQueries.cancelStudyErasure(connection, studyId, actor)
                if (rejectStartedErasure) {
                    check(!operationQueries.hasUncancelledStudyErasure(connection, studyId)) {
                        "Study erasure has already started and can no longer be cancelled"
                    }
                }
                transaction(connection, operationIds.size)
                operationIds
            }.audit { emptyList() }.buildAndRun()
        }
        if (cancelledOperationIds.isNotEmpty()) {
            ChronicleMetrics.dataDeletionOperationsTotal
                .labels(DataDeletionMode.STUDY_ERASURE.name, "cancelled")
                .inc(cancelledOperationIds.size.toDouble())
            publishPendingDeletionAuditEvents()
        }
        return cancelledOperationIds.size
    }

    public open fun listOperations(studyId: UUID, limit: Int, offset: Int): List<DataDeletionOperation> =
        storageResolver.getPlatformStorage().connection.use { connection ->
            DeletionOperationRepository(connection).list(studyId, limit, offset)
        }

    public open fun getOperation(operationId: UUID): DataDeletionOperation =
        storageResolver.getPlatformStorage().connection.use { connection ->
            DeletionOperationRepository(connection).get(operationId)
        }

    /**
     * Erases one requested operation now. This explicit owner action is the only start of physical erasure;
     * a request followed by any amount of time erases nothing.
     */
    public open fun eraseNow(operationId: UUID, studyId: UUID, actor: String): DataDeletionOperation =
        RLSRequestContext.withDeletionWorkerContext {
            require(getOperation(operationId).studyId == studyId) { "Deletion operation does not belong to this study" }
            publishPendingDeletionAuditEvents()
            val claim = checkNotNull(claimOperation(DeletionOperationRepository.ERASABLE_SQL, operationId, actor)) {
                "Deletion operation is not waiting for erasure, or another erasure holds its study"
            }
            eraseAndVerify(claim)
            getOperation(operationId)
        }

    /** Resumes a bounded batch of erasures an owner already started; never starts one. */
    public open fun processDueOperations(limit: Int = MAX_PROCESS_BATCH): Int =
        RLSRequestContext.withDeletionWorkerContext {
            publishPendingDeletionAuditEvents()
            expireErasedDeviceKeyTombstones()
            processDueOperationsAsDeletionWorker(limit)
        }

    private fun expireErasedDeviceKeyTombstones() {
        storageResolver.getPlatformStorage().connection.use { connection ->
            ApiKeyService.expireErasedDeviceKeyTombstones(connection)
        }
    }

    private fun processDueOperationsAsDeletionWorker(limit: Int): Int {
        require(limit in 1..MAX_PROCESS_BATCH)
        var processed = 0
        repeat(limit) {
            val claim = claimOperation(RESUMABLE_OPERATION_PREDICATE_SQL) ?: return processed
            try {
                eraseAndVerify(claim)
                processed += 1
            } catch (exception: DeletionLeaseLostException) {
                logger.warn(
                    "Stopped stale deletion worker for operation {}",
                    claim.operation.operationId,
                    exception,
                )
            } catch (exception: DeletionRetryStatePersistenceException) {
                // Without a durable next_attempt_at value, this operation remains immediately
                // claimable. Stop the batch instead of creating a tight retry loop.
                throw exception
            } catch (_: Exception) {
                // eraseAndVerify records the redacted failure and schedules a later retry. Keep
                // draining the bounded batch so one poison operation cannot starve unrelated work.
            }
        }
        return processed
    }

    private fun claimOperation(predicate: String, requiredOperationId: UUID? = null, startedBy: String? = null): ClaimedDeletion? =
        storageResolver.getPlatformStorage().connection.use { connection ->
            connection.withTransaction {
                operationQueries.claimIn(connection, predicate, requiredOperationId, startedBy)
            }
        }

    @Suppress("TooGenericExceptionCaught")
    private fun eraseAndVerify(claim: ClaimedDeletion) {
        val operation = claim.operation
        val startedAt = System.nanoTime()
        var outcome = "completed"
        try {
            storageResolver.requireDeletionStorageColocated(operation.studyId)
            storageResolver.getPlatformStorage().connection.use { connection ->
                connection.withTransaction {
                    DeletionStudyFence.exclusive(connection, operation.studyId)
                    eraseConsentStorage(connection, claim)
                    connection.commit()
                }
            }
            if (operation.mode == DataDeletionMode.STUDY_ERASURE) {
                erasureOperations.eraseStudy(claim)
                erasureOperations.completeOperation(claim, null)
                return
            }
            val participantId = requireNotNull(operation.participantId)
            erasureOperations.reconcileParticipantSteps(claim, participantId).forEach { asset ->
                erasureOperations.eraseAsset(claim, participantId, asset)
            }
            erasureOperations.completeOperation(claim, participantId)
        } catch (leaseLost: DeletionLeaseLostException) {
            outcome = "lease_lost"
            throw leaseLost
        } catch (exception: Exception) {
            outcome = "failed"
            erasureOperations.persistFailure(claim, exception)
            throw exception
        } finally {
            ChronicleMetrics.dataDeletionOperationsTotal.labels(operation.mode.name, outcome).inc()
            ChronicleMetrics.dataDeletionOperationDurationSeconds
                .labels(operation.mode.name, outcome)
                .observe((System.nanoTime() - startedAt) / 1_000_000_000.0)
        }
    }

    private fun eraseConsentStorage(connection: Connection, claim: ClaimedDeletion) {
        try {
            ConsentRecovery.eraseStorage(connection, claim.operation.operationId, claim.leaseToken)
        } catch (failure: SQLException) {
            // The claim enqueued the erasure. Its required backup can still be pending.
            if (failure.sqlState == "CB017") throw ConsentCopyPending()
            throw SqlFailures.sanitize(failure)
        }
    }

    private fun enqueueDeletionAuditEvent(
        connection: Connection,
        operationId: UUID,
        studyId: UUID,
        eventType: AuditEventType,
        actor: String,
        description: String,
        data: Map<String, Any>,
    ) {
        check(
            eventType == AuditEventType.UPDATE_PARTICIPATION_STATUS ||
                eventType == AuditEventType.CANCEL_DATA_DELETION ||
                eventType == AuditEventType.START_DATA_DELETION
        ) { "Unsupported deletion audit event type" }
        val eventId = deletionAuditEventId(operationId, eventType)
        val eventData = data + ("actor" to actor)
        connection.prepareStatement(
            """
            INSERT INTO data_deletion_audit_outbox (
                event_id, operation_id, study_id, event_type,
                actor, description, event_data, event_timestamp
            ) VALUES (?, ?, ?, ?, ?, ?, ?::jsonb, ?)
            ON CONFLICT (event_id) DO NOTHING
            """.trimIndent(),
        ).use { statement ->
            statement.setObject(1, eventId)
            statement.setObject(2, operationId)
            statement.setObject(3, studyId)
            statement.setString(4, eventType.name)
            statement.setString(5, actor)
            statement.setString(6, description)
            statement.setString(7, mapper.writeValueAsString(eventData))
            statement.setObject(8, now())
            statement.executeUpdate()
        }
    }

    /**
     * Projects durable deletion-accountability events into Chronicle's append-only audit table.
     *
     * A failed or uncertain projection never changes the already committed domain result.
     * The exact original event timestamp and payload are retained for replay, so the vanilla
     * Postgres auditing manager's ON CONFLICT behavior safely deduplicates a crash between
     * audit insertion and the published_at update.
     */
    @Suppress("TooGenericExceptionCaught")
    public open fun publishPendingDeletionAuditEvents(limit: Int = MAX_AUDIT_PUBLISH_BATCH): Int {
        require(limit in 1..MAX_AUDIT_PUBLISH_BATCH)
        var published = 0
        repeat(limit) {
            val claim = try {
                claimPendingDeletionAuditEvent()
            } catch (exception: Exception) {
                logger.error("Unable to claim a durable deletion audit event", exception)
                return published
            } ?: return published

            try {
                auditingManager.recordObservations(AuditObservation.CommittedEffect(
                    listOf(
                        AuditableEvent(
                            aclKey = AclKey(claim.operationId),
                            securablePrincipalId = IdConstants.CHRONICLE.id,
                            principal = SystemUser.CHRONICLE.principal,
                            eventType = claim.eventType,
                            description = claim.description,
                            study = claim.studyId,
                            organization = IdConstants.UNINITIALIZED.id,
                            data = claim.data + (DELETION_AUDIT_EVENT_ID to claim.eventId.toString()),
                            timestamp = claim.eventTimestamp,
                        )
                    )
                ))
            } catch (exception: Exception) {
                rescheduleDeletionAuditEvent(claim, exception)
                logger.warn(
                    "Deletion audit event {} remains durable for retry after publication failed",
                    claim.eventId,
                    exception,
                )
                return published
            }

            try {
                if (markDeletionAuditEventPublished(claim)) {
                    published += 1
                } else {
                    logger.warn(
                        "Deletion audit event {} was published after its local lease expired; replay will deduplicate it",
                        claim.eventId,
                    )
                }
            } catch (exception: Exception) {
                logger.warn(
                    "Deletion audit event {} was published but its local receipt could not be persisted; replay will deduplicate it",
                    claim.eventId,
                    exception,
                )
                return published
            }
        }
        return published
    }

    private fun claimPendingDeletionAuditEvent(): ClaimedDeletionAuditEvent? {
        val leaseToken = UUID.randomUUID()
        return storageResolver.getPlatformStorage().connection.use { connection ->
            connection.prepareStatement(
                """
                WITH candidate AS (
                    SELECT event_id
                    FROM data_deletion_audit_outbox
                    WHERE published_at IS NULL
                      AND available_at <= now()
                      AND (lease_token IS NULL OR lease_expires_at <= now())
                    ORDER BY available_at, event_timestamp
                    FOR UPDATE SKIP LOCKED
                    LIMIT 1
                )
                UPDATE data_deletion_audit_outbox AS event
                SET lease_token = ?,
                    lease_expires_at = now() + (? * interval '1 minute'),
                    publish_attempt_count = publish_attempt_count + 1,
                    last_error_code = NULL
                FROM candidate
                WHERE event.event_id = candidate.event_id
                RETURNING event.event_id, event.operation_id, event.study_id,
                          event.event_type, event.description, event.event_data,
                          event.event_timestamp
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, leaseToken)
                statement.setLong(2, AUDIT_PUBLISH_LEASE_MINUTES)
                statement.executeQuery().use { resultSet ->
                    if (!resultSet.next()) {
                        null
                    } else {
                        ClaimedDeletionAuditEvent(
                            eventId = resultSet.getObject("event_id", UUID::class.java),
                            operationId = resultSet.getObject("operation_id", UUID::class.java),
                            studyId = resultSet.getObject("study_id", UUID::class.java),
                            eventType = AuditEventType.valueOf(resultSet.getString("event_type")),
                            description = resultSet.getString("description"),
                            data = mapper.readValue(resultSet.getString("event_data"), AUDIT_DATA_TYPE),
                            eventTimestamp = resultSet.getObject("event_timestamp", OffsetDateTime::class.java),
                            leaseToken = leaseToken,
                        )
                    }
                }
            }
        }
    }

    private fun markDeletionAuditEventPublished(claim: ClaimedDeletionAuditEvent): Boolean =
        storageResolver.getPlatformStorage().connection.use { connection ->
            connection.prepareStatement(
                """
                UPDATE data_deletion_audit_outbox
                SET published_at = now(),
                    lease_token = NULL,
                    lease_expires_at = NULL,
                    last_error_code = NULL
                WHERE event_id = ? AND lease_token = ? AND published_at IS NULL
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, claim.eventId)
                statement.setObject(2, claim.leaseToken)
                statement.executeUpdate() == 1
            }
        }

    @Suppress("TooGenericExceptionCaught")
    private fun rescheduleDeletionAuditEvent(
        claim: ClaimedDeletionAuditEvent,
        failure: Exception,
    ) {
        try {
            storageResolver.getPlatformStorage().connection.use { connection ->
                connection.prepareStatement(
                    """
                    UPDATE data_deletion_audit_outbox
                    SET available_at = now() + interval '1 minute',
                        lease_token = NULL,
                        lease_expires_at = NULL,
                        last_error_code = ?
                    WHERE event_id = ? AND lease_token = ? AND published_at IS NULL
                    """.trimIndent(),
                ).use { statement ->
                    statement.setString(1, failure.javaClass.simpleName.take(128))
                    statement.setObject(2, claim.eventId)
                    statement.setObject(3, claim.leaseToken)
                    statement.executeUpdate()
                }
            }
        } catch (persistenceFailure: Exception) {
            logger.error(
                "Unable to reschedule durable deletion audit event {}; its lease will expire for retry",
                claim.eventId,
                persistenceFailure,
            )
        }
    }

    private fun deletionAuditEventId(
        operationId: UUID,
        eventType: AuditEventType,
    // deterministic audit idempotency key
    // nosemgrep: chronicle-uuid-from-string
    ): UUID = UUID.nameUUIDFromBytes(
        "chronicle-deletion-audit:${eventType.name}:$operationId:$operationId"
            .toByteArray(StandardCharsets.UTF_8)
    )

    private fun now(): OffsetDateTime = OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC)

}
