package com.openlattice.chronicle.services.upload

import com.openlattice.chronicle.services.studies.CollectionUploadAuthorization
import com.openlattice.chronicle.services.studies.CollectionUploadRequest
import com.openlattice.chronicle.storage.PinnedPlatformConnection
import com.openlattice.chronicle.storage.ParticipantPurgeCutoff
import com.openlattice.chronicle.storage.SensorBurstWriter
import com.openlattice.chronicle.storage.SensorCapture
import com.openlattice.chronicle.storage.withTransaction
import com.openlattice.chronicle.storage.ParticipantCollectionGate

import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.databind.ObjectMapper
import com.geekbeast.mappers.mappers.ObjectMappers
import com.geekbeast.util.StopWatch
import com.openlattice.chronicle.android.AndroidSensorSample
import com.openlattice.chronicle.observability.ChronicleMetrics
import com.openlattice.chronicle.storage.AndroidSensorDataWriter
import com.openlattice.chronicle.storage.DeletionStudyFence
import com.openlattice.chronicle.storage.StorageResolver
import com.openlattice.chronicle.util.LogSanitizer
import org.slf4j.LoggerFactory
import org.slf4j.event.Level
import java.sql.Connection
import java.util.*

public data class BurstEntry(val source: String, val captureSeq: Long, val trimmed: Int)
public data class DiscardedBurst(val source: String, val captureSeq: Long, val reason: String)
public data class SensorReceipt(
    val accepted: List<BurstEntry>,
    val discarded: List<DiscardedBurst>,
    val settingsVersion: Int,
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    val decisionSeq: Long? = null,
)

/** Older servers also sent NOT_CONSENTED for unresolved sources. Only a proved discard carries its sequence. */
internal fun CollectionUploadAuthorization.burstReceipt(
    accepted: List<BurstEntry>, discarded: List<DiscardedBurst>,
): SensorReceipt = SensorReceipt(accepted, discarded, settingsVersion,
    if (discarded.isEmpty()) null else checkNotNull(provedDecisionSeq))

internal fun writeSensorBursts(
    connection: Connection, request: CollectionUploadRequest, captures: List<SensorCapture>,
    authorization: CollectionUploadAuthorization, bodyBytes: Int, wireBytes: Int, notifySubmission: (Int) -> Unit,
): SensorReceipt {
    val (studyId, participantId, device) = request
    val decision = checkNotNull(request.decisionSeq)
    val cutoff = ParticipantPurgeCutoff.sensorCutoff(connection, request)
    val tombstones = ParticipantPurgeCutoff.erasedBursts(connection, request, captures)
    val (erased, live) = captures.partition { it.id in tombstones }
    val (accepted, discarded) = live.partition { it.source in authorization.acceptedSources }
    check(discarded.isEmpty() || authorization.provedDecisionSeq == decision && discarded.all { it.source in authorization.discardedSources })
    val rows = accepted.map { it.forUpload(cutoff) }
    val inserted = SensorBurstWriter(connection).write(
        studyId, participantId, device, rows, captures.size, authorization.settingsVersion, decision, bodyBytes, wireBytes,
    )
    if (inserted > 0) notifySubmission(inserted)
    val receipt = authorization.burstReceipt(
        rows.map { BurstEntry(it.capture.source.id, it.capture.burst.captureSeq, it.trimmed) },
        discarded.map { DiscardedBurst(it.source.id, it.burst.captureSeq, "NOT_CONSENTED") },
    )
    if (erased.isEmpty()) return receipt
    return receipt.copy(
        discarded = receipt.discarded + erased.map { DiscardedBurst(it.source.id, it.burst.captureSeq, "ERASED") },
        decisionSeq = decision,
    )
}

public open class AndroidSensorDataUploadService(
    private val storageResolver: StorageResolver,
) {

    internal companion object {
        private const val MAX_SENSOR_VALUES = 16
        private val logger = LoggerFactory.getLogger(AndroidSensorDataUploadService::class.java)
        internal val mapper: ObjectMapper = ObjectMappers.newJsonMapper()
    }

    internal fun uploadBursts(
        request: CollectionUploadRequest, captures: List<SensorCapture>,
        authorization: CollectionUploadAuthorization, bodyBytes: Int, wireBytes: Int,
        notifySubmission: (Int) -> Unit,
    ): SensorReceipt {
        val connection = checkNotNull(PinnedPlatformConnection.owningConnection(storageResolver.getPlatformStorage()))
        return writeSensorBursts(connection, request, captures, authorization, bodyBytes, wireBytes, notifySubmission)
    }

    internal fun ensureWeek(studyKey: Int) {
        storageResolver.getPlatformStorage().connection.use { connection ->
            connection.withTransaction {
                connection.prepareSensorWeek(studyKey)
                connection.commit()
            }
        }
    }

    public fun upload(
        studyId: UUID,
        participantId: String,
        randomDeviceId: UUID,
        data: List<AndroidSensorSample>
    ): Int {
        requireUploadBatchSize(data.size)
        return persist(studyId, participantId, randomDeviceId, data, requireExactReceipt = false)
    }

    internal fun uploadWithExactReceipt(studyId: UUID, participantId: String, deviceId: UUID, data: List<AndroidSensorSample>): Int =
        persist(studyId, participantId, deviceId, data, requireExactReceipt = true)

    private fun persist(
        studyId: UUID,
        participantId: String,
        randomDeviceId: UUID,
        data: List<AndroidSensorSample>,
        requireExactReceipt: Boolean,
    ): Int {
        requireUploadBatchSize(data.size)
        requireUploadRow(data.all { it.values.size <= MAX_SENSOR_VALUES }) {
            "Android sensor sample contains too many values (max $MAX_SENSOR_VALUES)"
        }
        val participantRef = LogSanitizer.stableFingerprint(participantId, "participant")
        StopWatch(
            log = "Writing ${data.size} android sensor samples to storage for " +
                "studyRef = {}, participantRef = {}, randomDeviceId = {}",
            level = Level.INFO,
            logger = logger,
            LogSanitizer.stableFingerprint(studyId.toString(), "study"),
            participantRef,
            LogSanitizer.stableFingerprint(randomDeviceId.toString(), "device"),
        ).use {
            try {
                storageResolver.getPlatformStorage().connection.use { connection ->
                    connection.withTransaction {
                        DeletionStudyFence.shared(connection, studyId)
                        ParticipantCollectionGate(connection).requireCollectionAvailable(studyId, participantId)
                        val written = AndroidSensorDataWriter.insertEach(connection, studyId, participantId, randomDeviceId, data)
                        val inserted = written.values.count { it != false }
                        if (requireExactReceipt) {
                            val unconfirmed = AndroidSensorDataWriter.unconfirmedSamples(
                                connection, studyId, participantId, randomDeviceId, data, written,
                            )
                            if (unconfirmed.isNotEmpty()) {
                                throw UploadRowRejectedException(
                                    "${unconfirmed.size} of ${data.size} sensor samples do not match the stored rows",
                                    rejectedRows = unconfirmed,
                                )
                            }
                        }
                        // The v4 receipt acknowledges exact stored samples and idempotent retries.
                        connection.commit()
                        logger.info(
                            "Committed android sensor upload - studyRef = {}, participantRef = {}, " +
                                "acceptedSamples = {}, insertedSamples = {}",
                            LogSanitizer.stableFingerprint(studyId.toString(), "study"),
                            participantRef,
                            data.size,
                            inserted,
                        )
                    }
                }
                ChronicleMetrics.uploadTotal.labels("android_sensor").inc()
            } catch (ex: Exception) {
                ChronicleMetrics.uploadErrors.labels("android_sensor", ex.javaClass.simpleName).inc()
                throw ex
            }
        }

        return data.size
    }
}

internal fun Connection.prepareSensorWeek(studyKey: Int) {
    // The failed upload has rolled back. Drain writers before ATTACH takes its first FK lock.
    // Wait for this study first, so a busy study cannot stall unrelated uploads. The database
    // function re-enters the same transaction lock before checking and attaching partitions.
    createStatement().use { it.execute("SET LOCAL lock_timeout = '2s'") }
    prepareStatement("SELECT pg_advisory_xact_lock(83411, ?)").use {
        it.setInt(1, studyKey)
        it.execute()
    }
    createStatement().use { it.execute("SELECT pg_advisory_xact_lock(83412, 0)") }
    prepareStatement("SELECT chronicle_sensor_partitions_ensure(?)").use {
        it.setInt(1, studyKey)
        it.execute()
    }
}
