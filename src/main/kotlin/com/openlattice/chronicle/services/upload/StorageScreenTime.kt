package com.openlattice.chronicle.services.upload

import com.openlattice.chronicle.android.RejectedUploadRow
import com.openlattice.chronicle.android.UploadRowRejectionReason
import com.openlattice.chronicle.storage.ScreenTimeUsageCaptures
import java.time.OffsetDateTime
import java.util.UUID

internal fun StorageIngest.screenTime(envelope: ScreenTimeUsageEnvelope): Int {
    val family = if (envelope.schemaVersion >= 2) 3 else 2
    return write(family, "ios_screen_time", "ios_screen_time_captures", envelope.records.map { e ->
        val kind = when (e.rowKind) {
            ScreenTimeUsageRowKind.application -> 1
            ScreenTimeUsageRowKind.webDomain -> 2
            ScreenTimeUsageRowKind.DEVICE_HOUR -> 3
            ScreenTimeUsageRowKind.CATEGORY_HOUR -> 4
            ScreenTimeUsageRowKind.SELECTION -> 5
        }
        IngestRow(e.id.toString(), e.capturedAt, ScreenTimeUsageCaptures.firstCoveredInstant(e.capturedAt, e.observationStart)).apply {
            screenLabels = mapOf(
                "row_kind" to kind, "app_name" to e.appName, "bundle_identifier" to e.bundleIdentifier,
                "web_domain" to e.webDomain, "category_name" to e.categoryName,
            )
            fields["screen_time_item_id"] = null
            fields["zone_id"] = zone(e.timezoneIdentifier)
            fields["build_id"] = build("ios", null)
            clock("observation_start", e.observationStart)
            clock("observation_end", e.observationEnd)
            clock("first_pickup", e.firstPickupAt)
            clock("longest_activity_start", e.longestActivityStart)
            clock("longest_activity_end", e.longestActivityEnd)
            clock("screen_time_updated", e.screenTimeUpdatedAt)
            fields["capture_sequence_generation"] = e.captureSequenceGeneration
            fields["capture_sequence"] = e.captureSequence
            fields["duration_seconds"] = e.durationSeconds
            fields["notification_count"] = e.notificationCount
            fields["pickup_count"] = e.pickupCount
            fields["pickups_without_app_count"] = e.pickupsWithoutAppCount
            fields["device_model"] = e.deviceModel
            fields["selected_app_count"] = e.selectedAppCount
            fields["selected_category_count"] = e.selectedCategoryCount
            fields["selected_web_domain_count"] = e.selectedWebDomainCount
            clock("selection_changed", e.selectionChangedAt)
        }
    })
}

// The stream lock held by prepare serializes this lookup and insert. A repeated label
// must not consume another integer identity, even on an upload with all new record IDs.
internal fun StorageIngest.screenTimeItems(
    stream: Long, labels: Set<Map<String, Any?>>, encode: (Collection<Map<String, Any?>>) -> String,
): Map<Map<String, Any?>, Int> {
    val columns = "row_kind, app_name, bundle_identifier, web_domain, category_name"
    fun items(sql: String, batch: Collection<Map<String, Any?>>) = query(sql, stream, encode(batch)) { rs ->
        mapOf<String, Any?>("row_kind" to rs.getInt("row_kind"), "app_name" to rs.getString("app_name"),
            "bundle_identifier" to rs.getString("bundle_identifier"), "web_domain" to rs.getString("web_domain"),
            "category_name" to rs.getString("category_name")) to rs.getInt("screen_time_item_id")
    }
    val input = "json_populate_recordset(NULL::public.screen_time_items, ?::json)"
    val ids = items("""
        SELECT t.* FROM (SELECT * FROM public.screen_time_items WHERE stream_id = ?) t
        JOIN $input i ON t.row_kind = i.row_kind AND
          (t.app_name, t.bundle_identifier, t.web_domain, t.category_name) IS NOT DISTINCT FROM
          (i.app_name, i.bundle_identifier, i.web_domain, i.category_name)
    """, labels).toMap().toMutableMap()
    val missing = labels - ids.keys
    if (missing.isNotEmpty()) ids.putAll(items("""
        INSERT INTO public.screen_time_items (stream_id, $columns)
        SELECT ?, $columns FROM $input RETURNING *
    """, missing))
    return ids
}

private val enrich = setOf("pickups_without_app_count", "device_model") +
        listOf("first_pickup", "longest_activity_start", "longest_activity_end", "screen_time_updated").flatMap {
            listOf("${it}_at", "${it}_ns", "${it}_offset_seconds")
        }

// V17 stored the first copy and filled its holes in submission order. Keep all IDs for
// the persisted-row conflict check, but allocate only one item, alias and capture per key.
internal fun groupLegacyScreenTime(rows: List<IngestRow>): Set<UUID> {
    val groups = rows.filter { it.fields["capture_sequence_generation"] == null }.groupBy { row ->
        val labels = checkNotNull(row.screenLabels)
        val name = labels["app_name"].takeUnless { it == labels["bundle_identifier"] }
        val key = row.fields.filterKeys {
            it !in enrich && it != "record_id" && !it.endsWith("offset_seconds")
        }.mapValues { (column, value) ->
            // A selection row's time is empty on every other row kind.
            if (column.endsWith("_at") && value != null) OffsetDateTime.parse(value as String).toInstant() else value
        }
        key + labels + ("app_name" to name)
    }
    val duplicates = mutableSetOf<UUID>()
    for (group in groups.values) {
        if (group.size == 1) continue
        mergeScreenTimeFields(group)
        group.drop(1).mapTo(duplicates) { it.fields.getValue("record_id") as UUID }
    }
    return duplicates
}

private fun mergeScreenTimeFields(group: List<IngestRow>) {
    val columns = enrich + group.first().fields.keys.filter { it.endsWith("offset_seconds") }
    for (column in columns) {
        val values = group.mapNotNull { it.fields[column] }.distinct()
        if (values.size > 1) throw UploadRowRejectedException("Conflicting Screen Time copies", rejectedRows =
            group.map { RejectedUploadRow(it.clientId, UploadRowRejectionReason.CONTENT_DIFFERS) })
        if (values.isNotEmpty()) group.forEach { it.fields[column] = values.single() }
    }
}

// Older devices can resend the same capture with a new UUID. Sequence-aware devices retry by ID.
internal fun StorageIngest.matchScreenTime(payload: String, fields: Set<String>): Map<UUID, Boolean> {
    val fixed = fields - enrich - "record_id" - "screen_time_item_id"
    // ScreenTimeUsageCaptures treats the schema-1 bundle-as-name placeholder as an absent name.
    fun labels(alias: String) = "($alias.row_kind, nullif($alias.app_name, $alias.bundle_identifier), " +
        "$alias.bundle_identifier, $alias.web_domain, $alias.category_name)"
    val sameItem = "${labels("t")} IS NOT DISTINCT FROM ${labels("l")}"
    fun evidence(column: String) = column == "build_id" || column.endsWith("offset_seconds")
    fun equal(column: String) = "r.$column IS NOT DISTINCT FROM i.$column"
    fun fromClient(column: String, condition: String): String {
        // Only timestamps already present in V17 lost their original UTC offset.
        val historical = when (column) {
            "first_pickup_offset_seconds" -> "h.had_first_pickup"
            "longest_activity_start_offset_seconds", "longest_activity_end_offset_seconds" -> "h.had_longest_activity"
            "screen_time_updated_offset_seconds" -> "h.had_screen_time_update"
            else -> if (evidence(column)) "(h.record_id IS NOT NULL)" else return condition
        }
        return "($historical IS TRUE OR $condition)"
    }
    val legacyKey = fixed.filterNot { evidence(it) || it.startsWith("capture_sequence") }.joinToString(" AND ", transform = ::equal)
    val same = fixed.joinToString(" AND ") { fromClient(it, equal(it)) }
    val compatible = enrich.joinToString(" AND ") {
        fromClient(it, "(r.$it IS NULL OR i.$it IS NULL OR ${equal(it)})")
    }
    // Several UUIDs can target the same legacy capture. Validate every completion before updating.
    val completed = enrich.joinToString { "coalesce(r.$it, i.$it)" }
    val candidates = """
        WITH candidates AS (
            SELECT i.record_id, r.record_id AS target, r.stream_id,
                   $sameItem AND $same AND $compatible AS valid,
                   record_send(ROW($completed)) AS completion,
                   ${enrich.joinToString { "i.$it" }}
            FROM json_array_elements(?::json) AS input(value)
            CROSS JOIN LATERAL json_populate_record(NULL::ios_screen_time_captures, input.value) i
            CROSS JOIN LATERAL json_populate_record(NULL::screen_time_items, input.value) l
            JOIN ios_screen_time_captures r ON r.stream_id = i.stream_id AND (r.record_id = i.record_id OR
                (r.capture_sequence_generation IS NULL AND i.capture_sequence_generation IS NULL
                 AND r.observation_start_at = i.observation_start_at))
            JOIN screen_time_items t ON t.stream_id = r.stream_id AND t.screen_time_item_id = r.screen_time_item_id
            LEFT JOIN public.export_historical_ids h ON h.stream_id = r.stream_id AND h.record_id = r.record_id
            WHERE r.record_id = i.record_id OR ($sameItem AND $legacyKey)
        )
    """
    val matches = query("""
        $candidates, targets AS (
            SELECT target, count(DISTINCT completion) = 1 AS consistent FROM candidates GROUP BY target
        )
        SELECT record_id, bool_and(valid AND consistent) AND count(*) = 1
        FROM candidates JOIN targets USING (target) GROUP BY record_id
    """, payload) { it.getObject(1, UUID::class.java) to it.getBoolean(2) }.toMap()
    if (matches.isNotEmpty() && matches.values.all { it }) {
        execute("""
            $candidates
            UPDATE ios_screen_time_captures r
            SET ${enrich.joinToString { "$it = coalesce(r.$it, i.$it)" }}
            FROM candidates i WHERE i.stream_id = r.stream_id AND i.target = r.record_id
              AND (${enrich.joinToString(" OR ") { "(r.$it IS NULL AND i.$it IS NOT NULL)" }})
        """, payload)
    }
    return matches
}
