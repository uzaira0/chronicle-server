package com.openlattice.chronicle.storage

import com.geekbeast.postgres.PostgresColumnDefinition
import com.geekbeast.postgres.PostgresTableDefinition
import com.openlattice.chronicle.android.ANDROID_USAGE_IDENTITY_VERSION
import com.openlattice.chronicle.storage.ChroniclePostgresTables.Companion.MAX_BIND_PARAMETERS
import com.openlattice.chronicle.storage.PostgresEventColumns.Companion.ACL_KEY
import com.openlattice.chronicle.storage.PostgresEventColumns.Companion.ACTIVITY_CLASS
import com.openlattice.chronicle.storage.PostgresEventColumns.Companion.APPLICATION_LABEL
import com.openlattice.chronicle.storage.PostgresEventColumns.Companion.APP_PACKAGE_NAME
import com.openlattice.chronicle.storage.PostgresEventColumns.Companion.AUDIT_EVENT_ID
import com.openlattice.chronicle.storage.PostgresEventColumns.Companion.AUDIT_EVENT_TYPE
import com.openlattice.chronicle.storage.PostgresEventColumns.Companion.CLIENT_EVENT_ID
import com.openlattice.chronicle.storage.PostgresEventColumns.Companion.CLIENT_IP_REF
import com.openlattice.chronicle.storage.PostgresEventColumns.Companion.DATA
import com.openlattice.chronicle.storage.PostgresEventColumns.Companion.DESCRIPTION
import com.openlattice.chronicle.storage.PostgresEventColumns.Companion.DURATION
import com.openlattice.chronicle.storage.PostgresEventColumns.Companion.END_TIME
import com.openlattice.chronicle.storage.PostgresEventColumns.Companion.EVENT_TYPE
import com.openlattice.chronicle.storage.PostgresEventColumns.Companion.INTERACTION_TYPE
import com.openlattice.chronicle.storage.PostgresEventColumns.Companion.ORGANIZATION_ID
import com.openlattice.chronicle.storage.PostgresEventColumns.Companion.PARTICIPANT_ID
import com.openlattice.chronicle.storage.PostgresEventColumns.Companion.PRINCIPAL_ID
import com.openlattice.chronicle.storage.PostgresEventColumns.Companion.PRINCIPAL_TYPE
import com.openlattice.chronicle.storage.PostgresEventColumns.Companion.REQUEST_METHOD
import com.openlattice.chronicle.storage.PostgresEventColumns.Companion.REQUEST_PATH
import com.openlattice.chronicle.storage.PostgresEventColumns.Companion.SECURABLE_PRINCIPAL_ID
import com.openlattice.chronicle.storage.PostgresEventColumns.Companion.START_TIME
import com.openlattice.chronicle.storage.PostgresEventColumns.Companion.STUDY_ID
import com.openlattice.chronicle.storage.PostgresEventColumns.Companion.TIMESTAMP
import com.openlattice.chronicle.storage.PostgresEventColumns.Companion.TIMEZONE
import com.openlattice.chronicle.storage.PostgresEventColumns.Companion.UNCERTAIN_REREAD
import com.openlattice.chronicle.storage.PostgresEventColumns.Companion.SERVICE_CLASS
import com.openlattice.chronicle.storage.PostgresEventColumns.Companion.STANDBY_BUCKET
import com.openlattice.chronicle.storage.PostgresEventColumns.Companion.UPLOADED_AT
import com.openlattice.chronicle.storage.PostgresEventColumns.Companion.USAGE_IDENTITY_VERSION
import com.openlattice.chronicle.storage.PostgresEventColumns.Companion.USAGE_RANDOM_DEVICE_ID
import com.openlattice.chronicle.storage.PostgresEventColumns.Companion.USERNAME
import com.openlattice.chronicle.storage.PostgresEventColumns.Companion.USER_AGENT

/**
 *
 * @author Matthew Tamayo-Rios &lt;matthew@openlattice.com&gt;
 */
public class PostgresEventTables private constructor() {
    // reason: cohesive namespace of SQL builders + column-index maps for the event tables;
    // splitting would fragment tightly coupled DDL/DML generators
    @Suppress("TooManyFunctions")
    internal companion object {
        public const val POSTGRES_EVENT_ENVIRONMENT = "postgres_event"
        internal const val POSTGRES_EVENT_DATASOURCE_NAME = "chronicle"

        @JvmField
        public val CHRONICLE_USAGE_EVENTS = PostgresTableDefinition("chronicle_usage_events")
            .addColumns(
                STUDY_ID,
                PARTICIPANT_ID,
                APP_PACKAGE_NAME,
                ACTIVITY_CLASS,
                INTERACTION_TYPE,
                EVENT_TYPE,
                TIMESTAMP,
                TIMEZONE,
                USERNAME,
                APPLICATION_LABEL,
                UPLOADED_AT,
                CLIENT_EVENT_ID,
                // V13's columns, last: a fresh install creates them here and V13 adds them (IF NOT EXISTS) to an
                // upgraded one, so both end with the same columns in the same order.
                USAGE_RANDOM_DEVICE_ID,
                USAGE_IDENTITY_VERSION,
                UNCERTAIN_REREAD,
                // Separated data types: username and activity_class stay empty (Shared Device Use and In-App
                // Sections have their own tables); App Usage keeps the service class and the standby bucket.
                SERVICE_CLASS,
                STANDBY_BUCKET,
            )
            .addDataSourceNames(POSTGRES_EVENT_DATASOURCE_NAME)

        // Keep historical UsageEventColumn.colIndex values in the buffer stable: the stored columns, in table order.
        internal val USAGE_EVENT_INSERT_COLUMNS = CHRONICLE_USAGE_EVENTS.columns.toList()

        @JvmField
        public val CHRONICLE_USAGE_STATS = PostgresTableDefinition("chronicle_usage_stats")
            .addColumns(
                STUDY_ID,
                PARTICIPANT_ID,
                APP_PACKAGE_NAME,
                INTERACTION_TYPE,
                START_TIME,
                END_TIME,
                DURATION,
                TIMESTAMP,
                TIMEZONE,
                APPLICATION_LABEL
            )
            .addDataSourceNames(POSTGRES_EVENT_DATASOURCE_NAME)


        @JvmField
        public val AUDIT = PostgresTableDefinition("audit")
            .addColumns(
                ACL_KEY,
                SECURABLE_PRINCIPAL_ID,
                PRINCIPAL_TYPE,
                PRINCIPAL_ID,
                AUDIT_EVENT_TYPE,
                STUDY_ID,
                ORGANIZATION_ID,
                DESCRIPTION,
                DATA,
                TIMESTAMP,
                AUDIT_EVENT_ID,
                CLIENT_IP_REF,
                USER_AGENT,
                REQUEST_PATH,
                REQUEST_METHOD,
            )
            .addDataSourceNames(POSTGRES_EVENT_DATASOURCE_NAME)

        public fun buildMultilineInsertUsageEvents(numLines: Int, modern: Boolean): String =
            buildMultilineInsert(CHRONICLE_USAGE_EVENTS, numLines, !modern, USAGE_EVENT_INSERT_COLUMNS).let { sql ->
                if (modern) "$sql ON CONFLICT (study_id, participant_id, random_device_id, (client_event_id::uuid)) " +
                    "WHERE usage_identity_version = $ANDROID_USAGE_IDENTITY_VERSION DO NOTHING" else sql
            }

        public fun buildInsertAuditBufferEvents(): String =
            buildMultilineInsert(ChroniclePostgresTables.AUDIT_BUFFER, 1, false)

        public fun buildMultilineInsertAuditEvents(numLines: Int, includeOnConflict: Boolean): String =
            buildMultilineInsert(AUDIT, numLines, includeOnConflict)

        private fun buildMultilineInsert(
            table: PostgresTableDefinition,
            numLines: Int,
            includeOnConflict: Boolean,
            insertColumns: List<PostgresColumnDefinition> = table.columns.toList(),
        ): String {
            check((insertColumns.size * numLines) < MAX_BIND_PARAMETERS) {
                "Maximum number of postgres bind parameters would be exceeded with this amount of lines"
            }
            val columns = insertColumns.joinToString(",") { it.name }
            val header = "INSERT INTO ${table.name} ($columns) VALUES"
            val params = insertColumns.joinToString(",") { "?" }
            val line = "($params)"
            val lines = (1..numLines).joinToString(",\n") { line }

            check((header.length + (line.length * numLines)) < 16777216) {
                "SQL exceeds maximum length allowed for Postgres."
            }

            return if (includeOnConflict) {
                "$header\n$lines ON CONFLICT DO NOTHING"
            } else {
                "$header\n$lines"
            }
        }

        // The legacy receipt key adds uploaded_at. The cleanup keeps the first receipt across uploads.
        internal val LEGACY_USAGE_LOGICAL_COLUMNS = listOf(
            STUDY_ID, PARTICIPANT_ID, USAGE_RANDOM_DEVICE_ID, APP_PACKAGE_NAME, ACTIVITY_CLASS,
            INTERACTION_TYPE, EVENT_TYPE, TIMESTAMP, TIMEZONE, USERNAME, APPLICATION_LABEL,
        )

        /** Deletes legacy duplicates in one study/participant/device and event_timestamp window. */
        public val DELETE_LOGICAL_DUPLICATE_USAGE_EVENTS: String = run {
            val logicalIdentityCols = LEGACY_USAGE_LOGICAL_COLUMNS.joinToString(",") { it.name }
            """
            DELETE FROM ${CHRONICLE_USAGE_EVENTS.name} event
                USING (
                    SELECT duplicate_table, duplicate_row FROM (
                        SELECT tableoid AS duplicate_table, ctid AS duplicate_row,
                            row_number() OVER (
                                PARTITION BY $logicalIdentityCols
                                ORDER BY ${UPLOADED_AT.name} ASC, tableoid, ctid
                            ) AS duplicate_rank
                        FROM ${CHRONICLE_USAGE_EVENTS.name}
                        WHERE ${USAGE_IDENTITY_VERSION.name} IS NULL
                            AND ${STUDY_ID.name} = ? AND ${PARTICIPANT_ID.name} = ?
                            AND ${USAGE_RANDOM_DEVICE_ID.name} IS NOT DISTINCT FROM ?::uuid
                            AND ${TIMESTAMP.name} BETWEEN ? AND ?
                    ) ranked
                    WHERE duplicate_rank > 1
                ) duplicate
                WHERE event.tableoid = duplicate.duplicate_table AND event.ctid = duplicate.duplicate_row
            """.trimIndent()
        }

        internal val INSERT_USAGE_EVENT_COLUMN_INDICES: Map<String, Int> =
            USAGE_EVENT_INSERT_COLUMNS.mapIndexed { index, pcd -> pcd.name to (index + 1) }
                .toMap() //remeber postgres is 1 based index

        public const val UNIQUE_DATES = "unique_dates"
        // A zone id PostgreSQL does not know (stored as sent) would fail the whole query; its rows are skipped.
        private val KNOWN_ZONE = "${TIMEZONE.name} IN (SELECT name FROM pg_timezone_names)"

        internal val participantStatsAndroidPostgresSql = """
                SELECT ${STUDY_ID.name}, ${PARTICIPANT_ID.name}, string_agg(distinct (((${TIMESTAMP.name} at time zone ${TIMEZONE.name})::date)::text), ',') as $UNIQUE_DATES
                FROM ${CHRONICLE_USAGE_EVENTS.name}
                WHERE ${STUDY_ID.name} = ? AND $KNOWN_ZONE
                GROUP BY ${STUDY_ID.name}, ${PARTICIPANT_ID.name}
            """.trimIndent()

        public fun getInsertUsageEventColumnIndex(
            column: PostgresColumnDefinition,
        ): Int = INSERT_USAGE_EVENT_COLUMN_INDICES.getValue(column.name)
    }
}
