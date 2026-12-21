package com.openlattice.chronicle.services.upload

import com.google.protobuf.ByteString
import com.google.protobuf.CodedInputStream
import com.google.protobuf.InvalidProtocolBufferException
import com.openlattice.chronicle.android.RejectedUploadRow
import com.openlattice.chronicle.android.UploadRowRejectionReason
import com.openlattice.chronicle.collection.CollectionPlatform
import com.openlattice.chronicle.collection.IosBatteryEvent
import com.openlattice.chronicle.collection.IosBatteryState
import com.openlattice.chronicle.collection.IosObservation
import com.openlattice.chronicle.configuration.RequestBodyTooLargeException
import com.openlattice.chronicle.generated.MAX_CAPTURED_ZONE_LENGTH
import com.openlattice.chronicle.generated.ProducerVersionConstraints
import com.openlattice.chronicle.generated.UploadLimits
import com.openlattice.chronicle.ios.IosBatteryRecord
import com.openlattice.chronicle.ios.IosBatteryUpload
import com.openlattice.chronicle.storage.ParticipantPurgeCutoff
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

internal class BatteryRequestRejected(
    val code: String = "REQUEST_FIELD_REJECTED",
    val row: Map<String, Any>? = null,
) : IllegalArgumentException(code)

internal data class BatteryBatch(
    val events: List<IosBatteryEvent>,
    val distribution: String,
    val buildNumber: String,
    val operations: Map<UUID, UUID>,
)

private val versionPattern = Regex(ProducerVersionConstraints.PATTERN)

internal fun parseIosBattery(body: ByteArray): BatteryBatch {
    if (body.size > UploadLimits.MAX_REQUEST_SIZE_BYTES) throw RequestBodyTooLargeException()
    val batch = decodeBatteryBatch(body)
    if (batch.recordsCount !in 1..MAX_UPLOAD_ROWS || batch.unknownFields.asMap().isNotEmpty()) throw BatteryRequestRejected()
    val version = batch.producerVersion.takeIf { batch.hasProducerVersion() }
    val labels = listOfNotNull(version, batch.distribution.takeIf { batch.hasDistribution() },
        batch.buildNumber.takeIf { batch.hasBuildNumber() })
    if (labels.any { it.codePointCount(0, it.length) > ProducerVersionConstraints.MAX_LENGTH ||
            '\u0000' in it || !versionPattern.matches(it) }) throw BatteryRequestRejected()

    val operations = mutableMapOf<UUID, UUID>()
    val ids = mutableSetOf<UUID>()
    val events = batch.recordsList.mapIndexed { index, record ->
        val id = record.recordId.uuid()?.takeIf { it.variant() == 2 && (it.version() == 4 || it.version() == 7) }
        // An ambiguous or malformed id cannot identify which queued row to set aside.
        if (id == null || !ids.add(id)) {
            rejectBatteryRow(mapOf("index" to index), "record_id")
        }
        val key = mapOf("id" to id.toString())
        record.unknownFields.asMap().keys.firstOrNull()?.let { rejectBatteryRow(key, it.toString(), "UNKNOWN_FIELD") }
        if (record.hasErasureOperationId()) {
            operations[id] = record.erasureOperationId.uuid() ?: rejectBatteryRow(key, "erasure_operation_id")
        }
        record.event(id, version, key)
    }
    return BatteryBatch(events, batch.distribution, batch.buildNumber, operations)
}

private fun decodeBatteryBatch(body: ByteArray): IosBatteryUpload =
    try {
        // Bound the list before the generated parser allocates a message for every empty record.
        val input = CodedInputStream.newInstance(body)
        var count = 0
        while (!input.isAtEnd) {
            val tag = input.readTag()
            if (tag ushr 3 == IosBatteryUpload.RECORDS_FIELD_NUMBER && ++count > MAX_UPLOAD_ROWS) {
                throw BatteryRequestRejected()
            }
            if (!input.skipField(tag)) throw BatteryRequestRejected()
        }
        IosBatteryUpload.parseFrom(body)
    } catch (_: InvalidProtocolBufferException) {
        throw BatteryRequestRejected()
    }

private fun ByteString.uuid(): UUID? = if (size() == 16) asReadOnlyByteBuffer().let { UUID(it.long, it.long) } else null

private fun rejectBatteryRow(key: Map<String, Any>, field: String, reason: String = "INVALID_FIELD"): Nothing =
    throw BatteryRequestRejected(UploadLimits.UPLOAD_ROW_REJECTED_CODE, key + mapOf("field" to field, "reason" to reason))

private fun IosBatteryRecord.recordedTime(key: Map<String, Any>): OffsetDateTime {
    fun invalid(field: String): Nothing = rejectBatteryRow(key, field)
    if (!hasRecordedAtSeconds() || recordedAtSeconds !in -62135596800L..253402300799L) invalid("recorded_at_seconds")
    if (!hasRecordedAtNanos() || recordedAtNanos !in 0..999_999_999) invalid("recorded_at_nanos")
    if (!hasOffsetSeconds() || offsetSeconds !in -64800..64800) invalid("offset_seconds")
    val at = Instant.ofEpochSecond(recordedAtSeconds, recordedAtNanos.toLong()).atOffset(ZoneOffset.ofTotalSeconds(offsetSeconds))
    if (at.year !in 1..9999) invalid("recorded_at_seconds")
    return at
}

private fun IosBatteryRecord.event(id: UUID, version: String?, key: Map<String, Any>): IosBatteryEvent {
    fun invalid(field: String): Nothing = rejectBatteryRow(key, field)
    val at = recordedTime(key)
    if (timezone.isBlank() || timezone.length > MAX_CAPTURED_ZONE_LENGTH || '\u0000' in timezone) invalid("timezone")
    if (!hasLowPowerMode()) invalid("low_power_mode")
    if (hasLevel() && level !in 0.0..1.0) invalid("level")
    val battery = when (state) {
        IosBatteryRecord.BatteryState.BATTERY_STATE_UNKNOWN -> IosBatteryState.unknown
        IosBatteryRecord.BatteryState.BATTERY_STATE_UNPLUGGED -> IosBatteryState.unplugged
        IosBatteryRecord.BatteryState.BATTERY_STATE_CHARGING -> IosBatteryState.charging
        IosBatteryRecord.BatteryState.BATTERY_STATE_FULL -> IosBatteryState.full
        else -> invalid("state")
    }
    val observation = when (observedBy) {
        IosBatteryRecord.Observation.OBSERVATION_NOTIFICATION -> IosObservation.notification
        IosBatteryRecord.Observation.OBSERVATION_LAUNCH_SNAPSHOT -> IosObservation.launch_snapshot
        else -> invalid("observed_by")
    }
    return IosBatteryEvent(id, at, timezone, version, level.takeIf { hasLevel() }, battery, lowPowerMode, observation)
}

internal fun StorageIngest.storeBattery(batch: BatteryBatch): Int =
    iosBatteryEvent(batch.events, batch.distribution, batch.buildNumber, batch.operations)

internal fun StorageIngest.checkBatteryCutoff(events: List<IosBatteryEvent>, operations: Map<UUID, UUID>): Set<UUID> {
    val erased = if (cutoff == null) emptySet() else query("""
        SELECT id FROM unnest(?::uuid[]) AS incoming(id)
        JOIN ios_battery_erasure_tombstones t
          ON t.device_id = ? AND t.id_hash = sha256(int4send(t.device_id) || uuid_send(id))
    """, events.map { it.recordId }.toTypedArray(), device) { it.getObject(1, UUID::class.java) }.toSet()
    if (operations.isNotEmpty()) {
        val current = ParticipantPurgeCutoff.operationCutoff(db, request, CollectionPlatform.ios)?.operationId
        val unresolved = operations.filter { (id, operation) -> id !in erased && operation != current }.keys.map {
            RejectedUploadRow(it.toString(), UploadRowRejectionReason.CUTOFF_UNRESOLVED)
        }
        if (unresolved.isNotEmpty()) throw UploadRowRejectedException("Unverified erasure operation", rejectedRows = unresolved)
    }
    return erased
}
