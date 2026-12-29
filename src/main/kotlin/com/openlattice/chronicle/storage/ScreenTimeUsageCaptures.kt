package com.openlattice.chronicle.storage

import com.geekbeast.postgres.PostgresColumnDefinition
import com.openlattice.chronicle.storage.ChroniclePostgresTables.Companion.IOS_SCREEN_TIME_USAGE
import com.openlattice.chronicle.storage.PostgresColumns.Companion.PARTICIPANT_ID
import com.openlattice.chronicle.storage.PostgresColumns.Companion.RANDOM_DEVICE_ID
import com.openlattice.chronicle.storage.PostgresColumns.Companion.SCREEN_TIME_APP_NAME
import com.openlattice.chronicle.storage.PostgresColumns.Companion.SCREEN_TIME_BUNDLE_IDENTIFIER
import com.openlattice.chronicle.storage.PostgresColumns.Companion.SCREEN_TIME_CAPTURED_AT
import com.openlattice.chronicle.storage.PostgresColumns.Companion.SCREEN_TIME_CATEGORY_NAME
import com.openlattice.chronicle.storage.PostgresColumns.Companion.SCREEN_TIME_DEVICE_MODEL
import com.openlattice.chronicle.storage.PostgresColumns.Companion.SCREEN_TIME_DURATION_SECONDS
import com.openlattice.chronicle.storage.PostgresColumns.Companion.SCREEN_TIME_FIRST_PICKUP_AT
import com.openlattice.chronicle.storage.PostgresColumns.Companion.SCREEN_TIME_LONGEST_ACTIVITY_END
import com.openlattice.chronicle.storage.PostgresColumns.Companion.SCREEN_TIME_LONGEST_ACTIVITY_START
import com.openlattice.chronicle.storage.PostgresColumns.Companion.SCREEN_TIME_NOTIFICATION_COUNT
import com.openlattice.chronicle.storage.PostgresColumns.Companion.SCREEN_TIME_PICKUPS_WITHOUT_APP_COUNT
import com.openlattice.chronicle.storage.PostgresColumns.Companion.SCREEN_TIME_PICKUP_COUNT
import com.openlattice.chronicle.storage.PostgresColumns.Companion.SCREEN_TIME_OBSERVATION_END
import com.openlattice.chronicle.storage.PostgresColumns.Companion.SCREEN_TIME_OBSERVATION_START
import com.openlattice.chronicle.storage.PostgresColumns.Companion.SCREEN_TIME_RECORD_ID
import com.openlattice.chronicle.storage.PostgresColumns.Companion.SCREEN_TIME_ROW_KIND
import com.openlattice.chronicle.storage.PostgresColumns.Companion.SCREEN_TIME_TIMEZONE
import com.openlattice.chronicle.storage.PostgresColumns.Companion.SCREEN_TIME_UPDATED_AT
import com.openlattice.chronicle.storage.PostgresColumns.Companion.SCREEN_TIME_WEB_DOMAIN
import com.openlattice.chronicle.storage.PostgresColumns.Companion.STUDY_ID
import java.sql.PreparedStatement
import java.time.OffsetDateTime
import java.time.temporal.ChronoUnit

/**
 * The capture rules of [IOS_SCREEN_TIME_USAGE]. Apple reports a cumulative total for each app, web
 * domain, category and the whole phone per observation window (an hour), and the phone re-reads the last
 * day on every run. Later reads may include downward corrections or stale data.
 */
internal object ScreenTimeUsageCaptures {
    /**
     * Labels and clocks for matching retries of a stored row. The hourly export also recognizes
     * a bundle across changes of its localized labels.
     */
    val WINDOW_ENTRY = listOf(
        STUDY_ID, PARTICIPANT_ID, RANDOM_DEVICE_ID, SCREEN_TIME_ROW_KIND,
        SCREEN_TIME_APP_NAME, SCREEN_TIME_BUNDLE_IDENTIFIER, SCREEN_TIME_WEB_DOMAIN, SCREEN_TIME_CATEGORY_NAME,
        SCREEN_TIME_OBSERVATION_START, SCREEN_TIME_OBSERVATION_END,
    )

    /**
     * [WINDOW_ENTRY] as SQL, with an app name equal to the bundle id read as no app name: app versions before record
     * schema 2 sent the bundle id as the name when Apple gave none, later versions send none, and the phone re-reads
     * the last day on every run, so after an update one app hour arrives under both labels. The deltas view
     * (V9__screen_time_hour_totals.sql) keys its series the same way.
     */
    val WINDOW_ENTRY_SQL: String = WINDOW_ENTRY.joinToString(", ") { windowEntryValue(it) }

    /** [column] of the row [alias] (unqualified without one) as [WINDOW_ENTRY_SQL] reads it. */
    private fun windowEntryValue(column: PostgresColumnDefinition, alias: String? = null): String {
        val prefix = alias?.let { "$it." }.orEmpty()
        return if (column == SCREEN_TIME_APP_NAME) {
            "NULLIF($prefix${SCREEN_TIME_APP_NAME.name}, $prefix${SCREEN_TIME_BUNDLE_IDENTIFIER.name})"
        } else {
            "$prefix${column.name}"
        }
    }

    /** Logical capture identity; V1 hashes its nullable labels to keep the unique btree key small. */
    val CAPTURE_KEY = WINDOW_ENTRY + listOf(SCREEN_TIME_CAPTURED_AT, SCREEN_TIME_TIMEZONE, SCREEN_TIME_DURATION_SECONDS,
        SCREEN_TIME_NOTIFICATION_COUNT, SCREEN_TIME_PICKUP_COUNT)

    /**
     * The [CAPTURE_KEY] columns that may be NULL. The rest are NOT NULL and compare with `=`, so a lookup by
     * [sameCaptureSql] can use `ios_screen_time_usage_observation_idx` (study, participant, window start, capture time).
     */
    val NULLABLE_CAPTURE_COLUMNS = listOf(SCREEN_TIME_APP_NAME, SCREEN_TIME_BUNDLE_IDENTIFIER, SCREEN_TIME_WEB_DOMAIN,
        SCREEN_TIME_CATEGORY_NAME, SCREEN_TIME_NOTIFICATION_COUNT, SCREEN_TIME_PICKUP_COUNT)

    /**
     * The record schema 2 values of a row. A server that stores only schema 1 cannot take them, so the iPhone app sends
     * it a reduced copy of each app and web-domain row and keeps the original, which it re-sends under the same record
     * ID once the server stores schema 2.
     */
    val SCHEMA_TWO_VALUES = listOf(SCREEN_TIME_FIRST_PICKUP_AT, SCREEN_TIME_LONGEST_ACTIVITY_START,
        SCREEN_TIME_LONGEST_ACTIVITY_END, SCREEN_TIME_PICKUPS_WITHOUT_APP_COUNT, SCREEN_TIME_UPDATED_AT, SCREEN_TIME_DEVICE_MODEL)

    /**
     * Holds when the rows [stored] and [incoming] (aliases carrying every column of the table) are one capture: the same
     * [CAPTURE_KEY], with an app name equal to the bundle id read as no app name as in [WINDOW_ENTRY_SQL], and either the
     * same record ID or two legacy captures, which retry by content. Sequenced captures retry by record ID, so two
     * sequenced captures with equal values and different record IDs stay two captures.
     */
    fun sameCaptureSql(stored: String, incoming: String): String {
        val key = CAPTURE_KEY.joinToString(" AND ") { column ->
            val comparison = if (column in NULLABLE_CAPTURE_COLUMNS) "IS NOT DISTINCT FROM" else "="
            "${windowEntryValue(column, stored)} $comparison ${windowEntryValue(column, incoming)}"
        }
        return "$key AND ($stored.${SCREEN_TIME_RECORD_ID.name} = $incoming.${SCREEN_TIME_RECORD_ID.name} OR " +
            "($stored.$CAPTURE_SEQUENCE_GENERATION_COLUMN IS NULL AND $incoming.$CAPTURE_SEQUENCE_GENERATION_COLUMN IS NULL))"
    }

    const val CAPTURE_ORDER_COLUMN = "capture_order"

    const val LABELS_HASH_COLUMN = "capture_labels_hash"

    const val CAPTURE_SEQUENCE_GENERATION_COLUMN = "capture_sequence_generation"

    const val CAPTURE_SEQUENCE_COLUMN = "capture_sequence"

    /**
     * An hourly total covers the whole window up to its capture. Its earliest covered instant must meet the purge
     * cutoff because neither upload nor erasure can clip the total at that cutoff. An early device clock also fails
     * the cutoff when its capture time precedes it.
     */
    fun firstCoveredInstant(capturedAt: OffsetDateTime, observationStart: OffsetDateTime): OffsetDateTime =
        minOf(observationStart, capturedAt)

    /** [firstCoveredInstant] over a row of [IOS_SCREEN_TIME_USAGE]. */
    val FIRST_COVERED_INSTANT_SQL = "LEAST(${SCREEN_TIME_CAPTURED_AT.name}, ${SCREEN_TIME_OBSERVATION_START.name})"

    /**
     * Participant-local capture days of each participant of one study (1. study id, as text). Rows whose zone
     * id PostgreSQL does not know are skipped rather than failing the query.
     */
    val CAPTURE_DAYS_SQL = """
        SELECT ${STUDY_ID.name}, ${PARTICIPANT_ID.name},
               string_agg(DISTINCT ((${SCREEN_TIME_CAPTURED_AT.name} AT TIME ZONE ${SCREEN_TIME_TIMEZONE.name})::date)::text, ',')
                   AS ${PostgresEventTables.UNIQUE_DATES}
        FROM ${IOS_SCREEN_TIME_USAGE.name}
        WHERE ${STUDY_ID.name} = ?::uuid AND ${SCREEN_TIME_TIMEZONE.name} IN (SELECT name FROM pg_timezone_names)
        GROUP BY ${STUDY_ID.name}, ${PARTICIPANT_ID.name}
    """.trimIndent()

    // Retain the same V17 timestamp rounding, without reading label or receipt tables for capture days.
    val MODERN_CAPTURE_DAYS_SQL = """
        WITH days AS MATERIALIZED (
            SELECT DISTINCT s.study_id, s.participant_id, t.zone_id, t.recorded_at +
                   CASE WHEN t.recorded_ns >= 500 AND h.record_id IS NOT NULL
                        THEN interval '1 microsecond' ELSE interval '0' END AS captured_at
            FROM public.ios_screen_time_captures t JOIN public.streams s USING (stream_id)
            LEFT JOIN public.export_historical_ids h USING (stream_id, record_id)
            WHERE s.study_id = ?::uuid
        )
        SELECT study_id, participant_id,
               string_agg(DISTINCT ((captured_at AT TIME ZONE z.name)::date)::text, ',') AS ${PostgresEventTables.UNIQUE_DATES}
        FROM days JOIN public.time_zones z USING (zone_id)
        WHERE z.name IN (SELECT name FROM pg_timezone_names)
        GROUP BY study_id, participant_id
    """.trimIndent()

    // The V17-compatible display columns can differ by a microsecond for the very same instant.
    // Compare the stored floor and remaining nanoseconds together, including at both range bounds.
    const val STARTS_IN_RANGE = """
        (observation_start_at, observation_start_ns) >= (?, ?)
        AND (observation_start_at, observation_start_ns) < (?, ?)
    """
    const val ENDS_IN_RANGE = """
        (observation_end_at, observation_end_ns) > (?, ?)
        AND (observation_end_at, observation_end_ns) <= (?, ?)
    """

    fun bindModernRange(ps: PreparedStatement, first: Int, start: OffsetDateTime, end: OffsetDateTime) {
        fun bind(index: Int, time: OffsetDateTime) {
            // Keep JDBC's sentinel for an unbounded upper end.
            ps.setObject(index, if (time == OffsetDateTime.MAX) time else time.truncatedTo(ChronoUnit.MICROS))
            ps.setInt(index + 1, time.nano % 1000)
        }
        bind(first, start)
        bind(first + 2, end)
    }

    // Reuse the bundled view's projection (including V17 rounding and original record IDs).
    // Keep both lookups correlated even when the planner expects only one capture in a new study.
    private val scopedProjection by lazy {
        val view = storageSql("storage/V9_9_1__separated_types.sql")
            .substringAfter("SELECT s.study_id, s.participant_id, ").substringBefore(';')
        val source = "FROM public.ios_screen_time_captures t\nJOIN public.streams s USING (stream_id)"
        check(source in view) { "Missing Screen Time source in V9_9_1 export projection" }
        val upload = "JOIN public.uploads u USING (device_id, upload_id)"
        val item = "JOIN public.screen_time_items i USING (stream_id, screen_time_item_id)"
        check(upload in view && item in view)
        val (columns, joins) = view.replace(upload, """
            JOIN LATERAL (
                SELECT device_id, received_at FROM public.uploads WHERE upload_id = t.upload_id OFFSET 0
            ) u ON u.device_id = t.device_id
        """.trimIndent()).replace(item, """
            JOIN LATERAL (
                SELECT * FROM public.screen_time_items
                WHERE stream_id = t.stream_id AND screen_time_item_id = t.screen_time_item_id OFFSET 0
            ) i ON true
        """.trimIndent()).split(source)
        """
            SELECT t.study_id, t.participant_id, t.screen_time_updated_at AS updated_at,
                   t.screen_time_updated_ns AS updated_ns, $columns
            FROM filtered t
            $joins
        """.trimIndent()
    }

    /** [where] uses only study, participant, and exact capture/stream fields, before label and upload joins. */
    fun scopedCapturesSql(where: String, modern: Boolean): String = if (modern) {
        """
            WITH filtered AS MATERIALIZED (
                SELECT t.*, s.study_id, s.participant_id, s.device_id
                FROM public.ios_screen_time_captures t
                JOIN public.streams s USING (stream_id)
                WHERE $where
            )
            $scopedProjection
        """.trimIndent()
    } else {
        """
            SELECT *, captured_at AS recorded_at, 0 AS recorded_ns,
                   screen_time_updated_at AS updated_at, 0 AS updated_ns
            FROM ${IOS_SCREEN_TIME_USAGE.name} WHERE $where
        """.trimIndent()
    }

    // A later read can return older Apple data. Only compare sequence and phone clocks at equal
    // source freshness, including the legacy case where neither row has a source clock.
    private const val FRESHNESS = "updated_at DESC NULLS LAST, updated_ns DESC NULLS LAST"

    // Localized labels are fallbacks only when Apple supplies no stable identifier.
    const val ITEM = """
        row_kind, bundle_identifier, web_domain,
        CASE WHEN NULLIF(btrim(bundle_identifier), '') IS NULL THEN app_name END,
        CASE WHEN NULLIF(btrim(bundle_identifier), '') IS NULL
              AND NULLIF(btrim(web_domain), '') IS NULL THEN category_name END
    """

    // Totals-only backfills and split uploads cannot establish that an omitted app disappeared.
    fun newestSurveyCapturesSql(modern: Boolean): String {
        val bounds = if (modern) STARTS_IN_RANGE else "observation_start >= ? AND observation_start < ?"
        val device = if (modern) "device_id IN (SELECT device_id FROM public.devices WHERE random_device_id = ?)"
            else "random_device_id = ?"
        val aligned = if (modern) "AND observation_start_ns = 0 AND observation_end_ns = 0" else ""
        val items = newestCapturesSql(
            "study_id = ? AND participant_id = ? AND $device AND $bounds $aligned",
            """row_kind, recorded_at AS captured_at, observation_start, observation_end,
               updated_at AS screen_time_updated_at, app_name, bundle_identifier, duration_seconds""",
            modern,
        )
        return """
            SELECT * FROM ($items) newest WHERE row_kind IN ('application', 'deviceHour')
            ORDER BY observation_start, observation_end, row_kind, bundle_identifier
        """.trimIndent()
    }

    /**
     * Freshest Apple value of each window entry among rows matching [where]. Break ties by sequence
     * inside one generation and by exact capture time across generations and legacy rows.
     */
    fun newestCapturesSql(
        where: String, columns: String = IOS_SCREEN_TIME_USAGE.columns.joinToString(", ") { it.name },
        modern: Boolean = false,
    ): String {
        val bounds = if (modern) "observation_start_at, observation_start_ns, observation_end_at, observation_end_ns"
            else "observation_start, observation_end"
        val window = "study_id, participant_id, random_device_id, device_model, $bounds, $ITEM"
        val clock = "recorded_at DESC, recorded_ns DESC, $CAPTURE_ORDER_COLUMN DESC"
        return """
            WITH generation_candidates AS (
                SELECT *, row_number() OVER (
                    PARTITION BY $window, $CAPTURE_SEQUENCE_GENERATION_COLUMN
                    ORDER BY $FRESHNESS, $CAPTURE_SEQUENCE_COLUMN DESC NULLS LAST, $clock
                ) AS generation_rank
                FROM (${scopedCapturesSql(where, modern)}) scoped
            )
            SELECT $columns FROM (
                SELECT *, row_number() OVER (
                    PARTITION BY $window ORDER BY $FRESHNESS, $clock
                ) AS capture_rank
                FROM generation_candidates
                WHERE generation_rank = 1
            ) AS ranked
            WHERE capture_rank = 1
        """.trimIndent()
    }
}
