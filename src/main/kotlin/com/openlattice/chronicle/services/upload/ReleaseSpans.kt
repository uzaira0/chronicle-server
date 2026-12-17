package com.openlattice.chronicle.services.upload

import com.openlattice.chronicle.collection.UploadReleaseSpan
import com.openlattice.chronicle.data.CaptureWindow
import com.openlattice.chronicle.storage.ParticipantCollectionGate

internal fun UploadReleaseSpan.intersects(window: CaptureWindow): Boolean =
    !lastCapturedAt.isBefore(window.start) && window.end?.let { firstCapturedAt.isBefore(it) } != false

internal fun StorageIngest.releaseRows(platform: String, spans: List<UploadReleaseSpan>): List<IngestRow> {
    if (spans.isEmpty()) return emptyList()
    val closed = ParticipantCollectionGate(db).captureWindows(request.studyId, request.participantId)
    val sources = query("SELECT name, source_id FROM sources WHERE is_active AND starts_with(name, ?)",
        "${platform}_") { it.getString(1) to it.getInt(2) }.toMap()
    return spans.map { span ->
        requireUploadRow(closed.none { span.intersects(it) }) { "Released captures intersect a closed participation window" }
        IngestRow(span.id.toString(), span.releasedAt, span.firstCapturedAt).apply {
            fields.clear()
            clock("released", span.releasedAt, offset = false)
            clock("first_captured", span.firstCapturedAt, offset = false)
            clock("last_captured", span.lastCapturedAt, offset = false)
            fields["source_id"] = sources[span.source] ?: throw UploadRowRejectedException("Invalid release source")
            fields["build_id"] = build(platform, null)
            fields["row_count"] = span.rowCount
            fields["accept_mark"] = span.acceptMark
            fields["accept_system_identifier"] = span.acceptSystemIdentifier.toULong().toLong()
            fields["accept_timeline"] = span.acceptTimeline
            fields["covered_through_at_release"] = span.coveredThroughAtRelease
        }
    }
}
