package com.openlattice.chronicle.services.download

import com.openlattice.chronicle.generated.ResearchExportProjection
import com.openlattice.chronicle.storage.ScreenTimeUsageCaptures

/**
 * The phone reports cumulative hour totals, not events. Keep a grid even when a
 * reading is absent: lag over just the readings would bridge a missed quarter.
 */
internal fun screenTimeIntervals(projection: ResearchExportProjection, participants: Boolean, modern: Boolean): String {
    val scope = if (participants) "AND participant_id IN (SELECT unnest(people) FROM request)" else ""
    val start = if (modern) "observation_start_at" else "observation_start"
    val residual = if (modern) "observation_start_ns" else "0"
    val window = if (modern) "observation_end_at - observation_start_at = interval '1 hour' AND observation_end_ns = observation_start_ns"
        else "observation_end - observation_start = interval '1 hour'"
    val nanos = if (modern) "?::int" else "0"
    val source = ScreenTimeUsageCaptures.scopedCapturesSql("""
        study_id = (SELECT study FROM request) $scope
        AND $start > (SELECT lo - interval '1 hour' FROM request) AND $start <= (SELECT hi FROM request)
    """, modern)
    val people = if (participants) "?::text[]" else "NULL::text[]"
    return """
        WITH request AS (
            SELECT ?::uuid AS study, $people AS people, ?::timestamptz AS lo, $nanos AS lo_ns,
                   ?::timestamptz AS hi, $nanos AS hi_ns
        ), readings AS MATERIALIZED (
            SELECT study_id, participant_id, random_device_id, device_model, row_kind, app_name, bundle_identifier,
                   web_domain, category_name, timezone, $start AS origin, $residual AS origin_ns, duration_seconds,
                   recorded_at, recorded_ns, updated_at, updated_ns, capture_order, capture_sequence_generation, capture_sequence,
                   dense_rank() OVER (ORDER BY study_id, participant_id, random_device_id, device_model, $start, ${if (modern) "observation_start_ns," else ""}
                       ${ScreenTimeUsageCaptures.ITEM}) AS series,
                   max(recorded_at) OVER (PARTITION BY study_id, participant_id, random_device_id, device_model, $start, ($residual)::int) AS last_read,
                   round(extract(epoch FROM recorded_at - $start) / 900) AS boundary
            FROM ($source) captures
            WHERE row_kind <> 'selection' AND $window
        ), $RANKED_ENDPOINTS, slots AS (
            SELECT h.*, origin + (n-1) * interval '15 minutes' AS slot_start,
                   origin + n * interval '15 minutes' AS slot_end,
                   lag(updated_at, 1, origin) OVER w AS source_start, updated_at AS source_end,
                   lag(duration_seconds, 1, 0) OVER w AS start_total_seconds, duration_seconds AS end_total_seconds,
                   lag(fresh, 1, true) OVER w AS start_fresh, fresh AS end_fresh
            FROM hours h CROSS JOIN generate_series(1,4) n
            LEFT JOIN endpoints e ON e.series = h.series AND e.boundary = n
            WINDOW w AS (PARTITION BY h.series ORDER BY n)
        ), changes AS (
            SELECT *, CASE
                WHEN start_fresh IS NULL AND end_fresh AND row_kind <> 'deviceHour'
                     AND first_read > slot_start + interval '1 minute' THEN 'first_seen'
                WHEN start_fresh IS NULL OR end_fresh IS NULL THEN 'missing'
                WHEN NOT start_fresh OR NOT end_fresh THEN 'stale'
                WHEN end_total_seconds < start_total_seconds OR
                     end_total_seconds - start_total_seconds > ceil(extract(epoch FROM least(source_end, origin + interval '1 hour') - source_start))
                    THEN 'correction'
                ELSE 'observed' END AS status
            FROM slots WHERE (slot_start, origin_ns) >= (SELECT lo, lo_ns FROM request)
                AND (slot_start, origin_ns) < (SELECT hi, hi_ns FROM request)
                AND slot_end <= last_read + interval '1 minute'
        )
        SELECT ${projection.fields.joinToString { field ->
            if (field.name == "observed_change_seconds")
                "CASE WHEN status = 'observed' THEN end_total_seconds - start_total_seconds END AS observed_change_seconds"
            else field.name
        }} FROM changes
        ${exportOrder(projection.fields, projection.rangeField)}
    """.trimIndent()
}

private const val RANKED_ENDPOINTS = """hours AS (
            SELECT DISTINCT ON (series) series, study_id, participant_id, random_device_id, device_model, row_kind, app_name,
                   bundle_identifier, web_domain, category_name, timezone, origin, origin_ns, last_read,
                   min(recorded_at) OVER (PARTITION BY series) AS first_read
            FROM readings ORDER BY series, updated_at DESC NULLS LAST, updated_ns DESC NULLS LAST,
                 recorded_at DESC, recorded_ns DESC, capture_order DESC
        ), candidates AS (
            SELECT *, origin + boundary * interval '15 minutes' AS target
            FROM readings WHERE boundary BETWEEN 1 AND 4
        ), ranked AS (
            SELECT *,
                   coalesce((updated_at, updated_ns) BETWEEN (target - interval '1 minute', origin_ns)
                                AND (target + interval '1 minute', origin_ns) AND
                            (recorded_at, recorded_ns) BETWEEN (updated_at - interval '1 minute', updated_ns)
                                AND (updated_at + interval '1 minute', updated_ns) AND
                            (boundary < 4 OR (updated_at, updated_ns) >= (target, origin_ns)), false) AS fresh
            FROM candidates WHERE (recorded_at, recorded_ns) BETWEEN (target - interval '1 minute', origin_ns)
                                AND (target + interval '1 minute', origin_ns)
        ), generations AS (
            SELECT DISTINCT ON (series, boundary, capture_sequence_generation) *
            FROM ranked ORDER BY series, boundary, capture_sequence_generation, fresh DESC,
                 updated_at DESC NULLS LAST, updated_ns DESC NULLS LAST, capture_sequence DESC NULLS LAST,
                 recorded_at DESC, recorded_ns DESC, capture_order DESC
        ), endpoints AS (
            SELECT DISTINCT ON (series, boundary) series, boundary, updated_at, duration_seconds, fresh
            FROM generations ORDER BY series, boundary, fresh DESC, updated_at DESC NULLS LAST,
                 updated_ns DESC NULLS LAST, recorded_at DESC, recorded_ns DESC, capture_order DESC
        )"""
