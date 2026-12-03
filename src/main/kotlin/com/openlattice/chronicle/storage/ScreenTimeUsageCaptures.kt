package com.openlattice.chronicle.storage

import com.openlattice.chronicle.storage.ChroniclePostgresTables.Companion.IOS_SCREEN_TIME_USAGE
import com.openlattice.chronicle.storage.PostgresColumns.Companion.PARTICIPANT_ID
import com.openlattice.chronicle.storage.PostgresColumns.Companion.RANDOM_DEVICE_ID
import com.openlattice.chronicle.storage.PostgresColumns.Companion.SCREEN_TIME_APP_NAME
import com.openlattice.chronicle.storage.PostgresColumns.Companion.SCREEN_TIME_BUNDLE_IDENTIFIER
import com.openlattice.chronicle.storage.PostgresColumns.Companion.SCREEN_TIME_CAPTURED_AT
import com.openlattice.chronicle.storage.PostgresColumns.Companion.SCREEN_TIME_CATEGORY_NAME
import com.openlattice.chronicle.storage.PostgresColumns.Companion.SCREEN_TIME_DURATION_SECONDS
import com.openlattice.chronicle.storage.PostgresColumns.Companion.SCREEN_TIME_NOTIFICATION_COUNT
import com.openlattice.chronicle.storage.PostgresColumns.Companion.SCREEN_TIME_PICKUP_COUNT
import com.openlattice.chronicle.storage.PostgresColumns.Companion.SCREEN_TIME_OBSERVATION_END
import com.openlattice.chronicle.storage.PostgresColumns.Companion.SCREEN_TIME_OBSERVATION_START
import com.openlattice.chronicle.storage.PostgresColumns.Companion.SCREEN_TIME_ROW_KIND
import com.openlattice.chronicle.storage.PostgresColumns.Companion.SCREEN_TIME_TIMEZONE
import com.openlattice.chronicle.storage.PostgresColumns.Companion.SCREEN_TIME_WEB_DOMAIN
import com.openlattice.chronicle.storage.PostgresColumns.Companion.STUDY_ID
import java.time.OffsetDateTime

/**
 * The capture rules of [IOS_SCREEN_TIME_USAGE]. Apple reports a cumulative total for each app, web
 * domain, category and the whole phone per observation window (an hour), and the phone re-reads the last
 * day on every run, so one window arrives once per capture with a growing total.
 */
internal object ScreenTimeUsageCaptures {
    /**
     * One app/domain/category/device row of one observation window on one device; every capture of that window
     * shares it. A device hour has no labels, so its row kind alone identifies it.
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
    val WINDOW_ENTRY_SQL: String = WINDOW_ENTRY.joinToString(", ") { column ->
        if (column == SCREEN_TIME_APP_NAME) {
            "NULLIF(${SCREEN_TIME_APP_NAME.name}, ${SCREEN_TIME_BUNDLE_IDENTIFIER.name})"
        } else {
            column.name
        }
    }

    /** Logical capture identity; V1 hashes its nullable labels to keep the unique btree key small. */
    val CAPTURE_KEY = WINDOW_ENTRY + listOf(SCREEN_TIME_CAPTURED_AT, SCREEN_TIME_TIMEZONE, SCREEN_TIME_DURATION_SECONDS,
        SCREEN_TIME_NOTIFICATION_COUNT, SCREEN_TIME_PICKUP_COUNT)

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

    /**
     * Newest capture of each window entry among rows matching [where]. Sequence orders revisions inside one
     * generation. Cross-generation and legacy chronology is unknown, so their candidates use capture time.
     */
    fun newestCapturesSql(where: String): String {
        val columns = IOS_SCREEN_TIME_USAGE.columns.joinToString(", ") { it.name }
        val window = WINDOW_ENTRY_SQL
        val legacyOrder = "${SCREEN_TIME_CAPTURED_AT.name} DESC, $CAPTURE_ORDER_COLUMN DESC"
        return """
            WITH generation_candidates AS (
                SELECT $columns, $CAPTURE_ORDER_COLUMN, row_number() OVER (
                    PARTITION BY $window, $CAPTURE_SEQUENCE_GENERATION_COLUMN
                    ORDER BY $CAPTURE_SEQUENCE_COLUMN DESC NULLS LAST, $legacyOrder
                ) AS generation_rank
                FROM ${IOS_SCREEN_TIME_USAGE.name}
                WHERE $where
            )
            SELECT $columns FROM (
                SELECT $columns, row_number() OVER (
                    PARTITION BY $window ORDER BY $legacyOrder
                ) AS capture_rank
                FROM generation_candidates
                WHERE generation_rank = 1
            ) AS ranked
            WHERE capture_rank = 1
        """.trimIndent()
    }
}
