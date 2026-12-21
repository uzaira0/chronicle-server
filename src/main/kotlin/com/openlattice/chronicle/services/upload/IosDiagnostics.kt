package com.openlattice.chronicle.services.upload

import com.openlattice.chronicle.android.RejectedUploadRow
import com.openlattice.chronicle.android.UploadReceipt
import com.openlattice.chronicle.android.UploadRowRejectionReason
import com.openlattice.chronicle.collection.CollectionPlatform
import com.openlattice.chronicle.collection.UploadReleaseSpan
import com.openlattice.chronicle.collection.UploadDiagnosticEvent
import com.openlattice.chronicle.collection.UploadLossCount
import com.openlattice.chronicle.storage.ParticipantPurgeCutoff
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/** The iPhone Chronicle Diagnostics source (sources.name); its rows share upload_diagnostics with Android's. */
internal const val IOS_DIAGNOSTICS = "ios_chronicle_diagnostics"

internal fun StorageIngest.persistDiagnostics(
    platform: CollectionPlatform,
    events: List<UploadDiagnosticEvent>,
    lossCounts: List<UploadLossCount>,
    releaseSpans: List<UploadReleaseSpan>,
    activation: OffsetDateTime,
    cutoff: OffsetDateTime?,
): UploadReceipt {
    val source = if (platform == CollectionPlatform.ios) IOS_DIAGNOSTICS else "android_upload_diagnostics"
    val family = if (platform == CollectionPlatform.ios) 26 else 27
    val submitted = events.mapTo(linkedSetOf()) { it.id }
    releaseSpans.mapTo(submitted) { it.id }
    requireUploadRow(submitted.size == events.size + releaseSpans.size) { "Duplicate diagnostic IDs" }
    requireUploadRow(lossCounts.distinctBy { Triple(it.day, it.source, it.reason) }.size == lossCounts.size) {
        "Duplicate loss counters"
    }
    // Purge uses UTC midnight for the whole counter day, including a partially erased day.
    ParticipantPurgeCutoff.requireResolvedCutoff(lossCounts.count {
        !ParticipantPurgeCutoff.permits(cutoff, it.day.atStartOfDay().atOffset(ZoneOffset.UTC))
    }, "upload_loss_counts")
    val activationDay = activation.withOffsetSameInstant(ZoneOffset.UTC).toLocalDate()
    requireUploadRow(lossCounts.none { it.day.isBefore(activationDay) }) { "Counter predates enrollment" }
    val (study, participant) = request
    val erased = query("""
        SELECT event_id FROM upload_diagnostic_erasures WHERE study_id = ?
        AND participant_block_token = chronicle_participant_block_token(?::uuid, ?::text) AND event_id = ANY(?)
    """, study, study, participant, submitted.toTypedArray()) { it.getObject(1, UUID::class.java) }.toSet()
    val retained = events.filter { it.id !in erased && !it.firstOccurredAt.isBefore(activation) &&
        ParticipantPurgeCutoff.permits(cutoff, it.firstOccurredAt) }
    val releases = releaseSpans.filter { it.id !in erased && !it.firstCapturedAt.isBefore(activation) &&
        !it.releasedAt.isBefore(activation) && ParticipantPurgeCutoff.permits(cutoff, it.firstCapturedAt) &&
        ParticipantPurgeCutoff.permits(cutoff, it.releasedAt) }
    val spans = releaseRows(platform.name, releases)
    if (retained.isEmpty() && spans.isEmpty() && lossCounts.isNotEmpty()) stream(source)
    checkBatchIntervals(retained.filter { it.lastOccurredAt.isAfter(it.firstOccurredAt) })
    write(family, source, UploadDiagnosticsUploadService.TABLE, retained.map { e ->
        IngestRow(e.id.toString(), e.firstOccurredAt).apply {
            fields.remove("offset_seconds")
            clock("first_occurred", e.firstOccurredAt, offset = false)
            clock("last_occurred", e.lastOccurredAt, offset = false)
            fields["build_id"] = build(platform.name, null)
            fields["diagnostic_day"] = e.day.toString()
            fields["occurrence_count"] = e.count
            fields["module_family"] = code("V17DiagnosticModule", e.moduleFamily)
            fields["issue_code"] = code("V17DiagnosticIssue", e.issueCode)
            fields["http_status"] = e.httpStatus
            fields["exit_reason"] = e.exitReason
            fields["read_outcome"] = code("upload_diagnostics.read_outcome", e.readOutcome?.name)
            fields["read_trigger"] = code("upload_diagnostics.read_trigger", e.readTrigger?.name)
            fields["hours_read"] = e.hoursRead
            fields["is_enabled"] = e.enabled
            fields["version_before"] = e.versionBefore
            fields["version_after"] = e.versionAfter
            fields["clock_shift_seconds"] = e.clockShiftSeconds
            fields["time_zone_before"] = e.timeZoneBefore
            fields["time_zone_after"] = e.timeZoneAfter
        }
    }, submitted.size, spans)
    if (lossCounts.isNotEmpty()) mergeCounters(platform, lossCounts)
    val accepted = retained.mapTo(linkedSetOf()) { it.id }
    releases.mapTo(accepted) { it.id }
    return UploadReceipt(accepted, submitted - accepted, 0)
}

// One MetricKit report can carry several process exits over the same window, one per exit reason.
internal fun checkBatchIntervals(intervals: List<UploadDiagnosticEvent>) {
    intervals.groupBy { it.issueCode to it.exitReason }.values.forEach { group ->
        group.sortedBy { it.firstOccurredAt.toInstant() }.zipWithNext { a, b ->
            if (a.lastOccurredAt.isAfter(b.firstOccurredAt)) conflict(listOf(a.id, b.id))
        }
    }
}

private fun conflict(ids: List<UUID>): Nothing = throw UploadRowRejectedException("Overlapping diagnostic intervals",
    rejectedRows = ids.map { RejectedUploadRow(it.toString(), UploadRowRejectionReason.CONTENT_DIFFERS) })

// Called under the same stream lock as the immutable retry comparison and insert.
internal fun StorageIngest.checkStoredIntervals(payload: String) {
    val conflicts = query("""
        SELECT DISTINCT i.record_id
        FROM json_populate_recordset(NULL::public.upload_diagnostics, ?::json) i
        JOIN public.upload_diagnostics r USING (stream_id, issue_code)
        WHERE r.record_id <> i.record_id
          AND r.exit_reason IS NOT DISTINCT FROM i.exit_reason
          AND (i.first_occurred_at, i.first_occurred_ns) < (i.last_occurred_at, i.last_occurred_ns)
          AND (r.first_occurred_at, r.first_occurred_ns) < (i.last_occurred_at, i.last_occurred_ns)
          AND (r.last_occurred_at, r.last_occurred_ns) > (i.first_occurred_at, i.first_occurred_ns)
    """, payload) { it.getObject(1, UUID::class.java) }
    if (conflicts.isNotEmpty()) conflict(conflicts)
}

private fun StorageIngest.mergeCounters(platform: CollectionPlatform, counts: List<UploadLossCount>) {
    // The diagnostic stream lock serializes the comparison and update, even for counter-only uploads.
    val accepted = query("""
        WITH incoming AS (
            SELECT ?::int AS device_id, i.day AS count_day, s.source_id, i.reason, i.loss_count, i.counter_sequence
            FROM unnest(?::date[], ?::text[], ?::smallint[], ?::bigint[], ?::bigint[])
                AS i(day, source, reason, loss_count, counter_sequence)
            JOIN sources s ON s.name = i.source AND s.is_active AND starts_with(s.name, ?)
        ), updated AS (
            INSERT INTO upload_loss_counts (device_id, count_day, source_id, reason, loss_count, counter_sequence)
            SELECT * FROM incoming
            ON CONFLICT (device_id, count_day, source_id, reason) DO UPDATE
            SET loss_count = excluded.loss_count, counter_sequence = excluded.counter_sequence
            WHERE upload_loss_counts.counter_sequence < excluded.counter_sequence
            RETURNING 1
        )
        SELECT (SELECT count(*) FROM updated) + count(*) FROM incoming i
        JOIN upload_loss_counts r USING (device_id, count_day, source_id, reason)
        WHERE i.counter_sequence < r.counter_sequence
           OR (i.counter_sequence = r.counter_sequence AND i.loss_count = r.loss_count)
    """, device, counts.map { it.day.toString() }.toTypedArray(), counts.map { it.source }.toTypedArray(),
        counts.map { code("UploadLossReason", it.reason) }.toTypedArray(), counts.map { it.lossCount }.toTypedArray(),
        counts.map { it.counterSequence }.toTypedArray(), "${platform.name}_") { it.getInt(1) }.single()
    requireUploadRow(accepted == counts.size) { "Unknown source or conflicting loss counter" }
}
