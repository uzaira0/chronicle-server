package com.openlattice.chronicle.services.download

import com.geekbeast.postgres.PostgresArrays
import com.geekbeast.postgres.PostgresColumnDefinition
import com.geekbeast.postgres.PostgresDatatype
import com.geekbeast.postgres.PostgresTableDefinition
import com.geekbeast.postgres.streams.BasePostgresIterable
import com.openlattice.chronicle.storage.StreamingReadTransaction
import com.openlattice.chronicle.storage.studyReadScope
import com.openlattice.chronicle.storage.zoneOrOffset
import com.openlattice.chronicle.constants.OutputConstants
import com.openlattice.chronicle.converters.PostgresDownloadWrapper
import com.openlattice.chronicle.services.surveys.SurveysService
import com.openlattice.chronicle.services.upload.UploadDiagnosticsUploadService
import com.openlattice.chronicle.storage.ChroniclePostgresTables.Companion.APP_USAGE_SURVEY
import com.openlattice.chronicle.storage.PostgresColumns
import com.openlattice.chronicle.storage.PostgresColumns.Companion.APP_USERS
import com.openlattice.chronicle.storage.PostgresColumns.Companion.SUBMISSION_DATE
import com.openlattice.chronicle.storage.PostgresColumns.Companion.SURVEY_DATE
import com.openlattice.chronicle.storage.PostgresEventColumns.Companion.APPLICATION_LABEL
import com.openlattice.chronicle.storage.PostgresEventColumns.Companion.EVENT_TYPE
import com.openlattice.chronicle.storage.PostgresEventColumns.Companion.UPLOADED_AT
import com.openlattice.chronicle.storage.PostgresEventColumns.Companion.CLIENT_EVENT_ID
import com.openlattice.chronicle.storage.PostgresEventColumns.Companion.ACTIVITY_CLASS
import com.openlattice.chronicle.storage.PostgresEventColumns.Companion.APP_PACKAGE_NAME
import com.openlattice.chronicle.storage.PostgresEventColumns.Companion.INTERACTION_TYPE
import com.openlattice.chronicle.storage.PostgresEventColumns.Companion.PARTICIPANT_ID
import com.openlattice.chronicle.storage.PostgresEventColumns.Companion.STUDY_ID
import com.openlattice.chronicle.storage.PostgresEventColumns.Companion.TIMESTAMP
import com.openlattice.chronicle.storage.PostgresEventColumns.Companion.TIMEZONE
import com.openlattice.chronicle.storage.PostgresEventColumns.Companion.USERNAME
import com.openlattice.chronicle.storage.ChroniclePostgresTables.Companion.ANDROID_SENSOR_DATA
import com.openlattice.chronicle.storage.ChroniclePostgresTables.Companion.ACTIVITY_RECOGNITION_EVENTS
import com.openlattice.chronicle.storage.ChroniclePostgresTables.Companion.ANDROID_DEVICE_SENSOR_AVAILABILITY
import com.openlattice.chronicle.storage.ChroniclePostgresTables.Companion.APP_AUDIO_ACTIVITY
import com.openlattice.chronicle.storage.ChroniclePostgresTables.Companion.APP_AUDIO_CONTENT
import com.openlattice.chronicle.storage.ChroniclePostgresTables.Companion.APP_NETWORK_USAGE
import com.openlattice.chronicle.storage.ChroniclePostgresTables.Companion.BATTERY_TELEMETRY
import com.openlattice.chronicle.storage.ChroniclePostgresTables.Companion.CONNECTIVITY_STATE_EVENTS
import com.openlattice.chronicle.storage.ChroniclePostgresTables.Companion.DEVICE_SETTINGS
import com.openlattice.chronicle.storage.ChroniclePostgresTables.Companion.HEALTH_METRICS
import com.openlattice.chronicle.storage.ChroniclePostgresTables.Companion.INTERACTION_EVENTS
import com.openlattice.chronicle.storage.ChroniclePostgresTables.Companion.NOTIFICATION_ACTIVITY
import com.openlattice.chronicle.storage.ChroniclePostgresTables.Companion.SLEEP_EVENTS
import com.openlattice.chronicle.storage.ChroniclePostgresTables.Companion.IOS_SCREEN_TIME_USAGE
import com.openlattice.chronicle.storage.ScreenTimeUsageCaptures
import com.openlattice.chronicle.storage.PostgresEventTables.Companion.CHRONICLE_USAGE_EVENTS
import com.openlattice.chronicle.storage.StorageResolver
import com.openlattice.chronicle.storage.IosSourceTables
import com.openlattice.chronicle.android.AndroidSensorType
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.services.upload.AndroidUsageEventSources
import com.openlattice.chronicle.study.ParticipantDataType as StudyParticipantDataType
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.time.OffsetDateTime
import java.time.LocalDate
import java.time.ZoneId
import java.util.*

/**
 * @author alfoncenzioka &lt;alfonce@openlattice.com&gt;
 * @author Matthew Tamayo-Rios &lt;matthew@openlattice.com&gt;
 */
public open class DataDownloadService(
    private val storageResolver: StorageResolver,
) : DataDownloadManager {
    internal companion object {
        /**
         * One usage-event export: the columns it carries and the rows of `chronicle_usage_events` that are its
         * source's, by [AndroidUsageEventSources] (the rule uploads are consented by).
         */
        internal class UsageEventExport(val columns: List<PostgresColumnDefinition>, val rowFilter: String)

        private fun usageColumns(vararg names: PostgresColumnDefinition): List<PostgresColumnDefinition> =
            names.map { name -> CHRONICLE_USAGE_EVENTS.columns.single { it.name == name.name } }

        private fun usageColumnsExcept(vararg excluded: PostgresColumnDefinition): List<PostgresColumnDefinition> =
            CHRONICLE_USAGE_EVENTS.columns.filter { column -> excluded.none { it.name == column.name } }

        private val NOT_LIFECYCLE = "NOT ${AndroidUsageEventSources.LIFECYCLE_ROW_SQL}"

        /** The four exports of the four sources that share the usage upload and table. */
        internal val USAGE_EVENT_EXPORTS: Map<StudyParticipantDataType, UsageEventExport> = mapOf(
            StudyParticipantDataType.AndroidUsageEvents to
                UsageEventExport(usageColumnsExcept(ACTIVITY_CLASS, USERNAME), NOT_LIFECYCLE),
            StudyParticipantDataType.AndroidUsageEventsActivityClass to UsageEventExport(
                usageColumns(STUDY_ID, PARTICIPANT_ID, CLIENT_EVENT_ID, APP_PACKAGE_NAME, INTERACTION_TYPE, EVENT_TYPE,
                    TIMESTAMP, TIMEZONE, ACTIVITY_CLASS),
                "$NOT_LIFECYCLE AND COALESCE(${ACTIVITY_CLASS.name}, '') <> ''",
            ),
            StudyParticipantDataType.AndroidDeviceLifecycle to
                UsageEventExport(usageColumnsExcept(USERNAME), AndroidUsageEventSources.LIFECYCLE_ROW_SQL),
            StudyParticipantDataType.AndroidUserIdentification to UsageEventExport(
                usageColumns(STUDY_ID, PARTICIPANT_ID, CLIENT_EVENT_ID, APP_PACKAGE_NAME, EVENT_TYPE, TIMESTAMP,
                    TIMEZONE, USERNAME),
                "COALESCE(${USERNAME.name}, '') <> ''",
            ),
        )

        private fun usageEventExport(dataType: StudyParticipantDataType): UsageEventExport =
            USAGE_EVENT_EXPORTS[dataType]
                ?: throw IllegalArgumentException("Participant data type $dataType is not a usage-event export")

        internal fun usageEventSql(dataType: StudyParticipantDataType, filterParticipants: Boolean): String {
            val export = usageEventExport(dataType)
            return """
                SELECT ${export.columns.joinToString(",") { it.name }}
                FROM ${CHRONICLE_USAGE_EVENTS.name}
                WHERE ${STUDY_ID.name} = ?
                ${participantFilterSql(filterParticipants)}
                AND ${TIMESTAMP.name} >= ?
                AND ${TIMESTAMP.name} < ?
                AND ${export.rowFilter}
                ORDER BY ${TIMESTAMP.name} ASC
            """.trimIndent()
        }

        private val APP_USAGE_SURVEY_COLS = APP_USAGE_SURVEY.columns.joinToString { it.name }

        /** Seconds from the end of the answered survey day to the answer; null on rows without a survey day. */
        internal const val ANSWER_LAG_SECONDS = "answer_lag_seconds"

        internal fun appUsageSurveySql(filterParticipants: Boolean): String = """
             SELECT $APP_USAGE_SURVEY_COLS,
                 EXTRACT(EPOCH FROM ${SUBMISSION_DATE.name} - (((${SURVEY_DATE.name} + 1)::timestamp) AT TIME ZONE ${TIMEZONE.name}))::bigint
                     AS $ANSWER_LAG_SECONDS
             FROM ${APP_USAGE_SURVEY.name}
             WHERE ${STUDY_ID.name} = ?
             ${participantFilterSql(filterParticipants)}
             AND ${SURVEY_DATE.name} >= COALESCE(?::date, '-infinity'::date)
             AND ${SURVEY_DATE.name} < COALESCE(?::date, 'infinity'::date)
        """.trimIndent()

        /**
         * The first survey day starting at or after [instant] in the study's current [zone]. A range of days selects
         * the survey days that start inside it, judged by `survey_date` rather than the stored `event_timestamp`,
         * which keeps the day start of the zone in force when the answer was written.
         */
        internal fun firstSurveyDayFrom(instant: OffsetDateTime, zone: ZoneId): LocalDate? = when (instant) {
            OffsetDateTime.MIN, OffsetDateTime.MAX -> null // open bound
            else -> dayStartingAtOrAfter(instant, zone)
        }

        private fun dayStartingAtOrAfter(instant: OffsetDateTime, zone: ZoneId): LocalDate =
            instant.atZoneSameInstant(zone).toLocalDate().let { day ->
                if (day.atStartOfDay(zone).toInstant() < instant.toInstant()) day.plusDays(1) else day
            }

        private val ANDROID_SENSOR_DATA_COLS = ANDROID_SENSOR_DATA.columns.map { it.name }
        private val ANDROID_SENSOR_DATA_COLS_STR = ANDROID_SENSOR_DATA_COLS.joinToString(",")

        /** One export per sensor source: the rows of `android_sensor_data` its sensor wrote. */
        internal val SENSOR_EXPORTS: Map<StudyParticipantDataType, AndroidSensorType> =
            AndroidCollectionSource.entries.mapNotNull { source ->
                source.sensorType?.let { sensor -> checkNotNull(source.exportType) to sensor }
            }.toMap()

        internal fun sensorExport(dataType: StudyParticipantDataType): AndroidSensorType =
            SENSOR_EXPORTS[dataType]
                ?: throw IllegalArgumentException("Participant data type $dataType is not a sensor export")

        /** The stored rows of one sensor; sensor names are the generated enum's, so they inline safely. */
        internal fun sensorRowFilter(sensor: AndroidSensorType): String =
            "${PostgresColumns.SENSOR_TYPE.name} = '${sensor.name}'"

        private fun androidSensorDataSql(filterParticipants: Boolean, sensor: AndroidSensorType): String = """
            SELECT $ANDROID_SENSOR_DATA_COLS_STR
            FROM ${ANDROID_SENSOR_DATA.name}
            WHERE ${STUDY_ID.name} = ?
            ${participantFilterSql(filterParticipants)}
            AND ${PostgresColumns.SAMPLE_TIMESTAMP.name} >= ?
            AND ${PostgresColumns.SAMPLE_TIMESTAMP.name} < ?
            AND ${sensorRowFilter(sensor)}
            ORDER BY ${PostgresColumns.SAMPLE_TIMESTAMP.name} ASC
        """.trimIndent()

        internal class CollectionExportDefinition(
            val table: PostgresTableDefinition,
            val timestampColumn: PostgresColumnDefinition,
            /** Every column of the [table] rows to export that match a WHERE clause. */
            val rows: (where: String) -> String = { where ->
                "SELECT ${table.columns.joinToString(",") { it.name }} FROM ${table.name} WHERE $where"
            },
        )

        /** Every export read from one dedicated table: the Android module tables and every iOS source table. */
        internal val COLLECTION_EXPORTS: Map<StudyParticipantDataType, CollectionExportDefinition> = mapOf(
            StudyParticipantDataType.AndroidSensorAvailability to
                CollectionExportDefinition(ANDROID_DEVICE_SENSOR_AVAILABILITY, PostgresColumns.REPORTED_AT),
            StudyParticipantDataType.AndroidBattery to
                CollectionExportDefinition(BATTERY_TELEMETRY, PostgresColumns.SAMPLE_TIMESTAMP),
            StudyParticipantDataType.AndroidAccessibilityInteraction to
                CollectionExportDefinition(INTERACTION_EVENTS, PostgresColumns.SAMPLE_TIMESTAMP),
            StudyParticipantDataType.AndroidAudioActivity to
                CollectionExportDefinition(APP_AUDIO_ACTIVITY, PostgresColumns.SAMPLE_TIMESTAMP),
            StudyParticipantDataType.AndroidAudioContent to
                CollectionExportDefinition(APP_AUDIO_CONTENT, PostgresColumns.SAMPLE_TIMESTAMP),
            StudyParticipantDataType.AndroidNotificationActivity to
                CollectionExportDefinition(NOTIFICATION_ACTIVITY, PostgresColumns.SAMPLE_TIMESTAMP),
            StudyParticipantDataType.AndroidSleepSegments to
                CollectionExportDefinition(SLEEP_EVENTS, PostgresColumns.SAMPLE_TIMESTAMP),
            StudyParticipantDataType.AndroidActivityRecognition to
                CollectionExportDefinition(ACTIVITY_RECOGNITION_EVENTS, PostgresColumns.SAMPLE_TIMESTAMP),
            StudyParticipantDataType.AndroidHealthConnect to
                CollectionExportDefinition(HEALTH_METRICS, PostgresColumns.SAMPLE_TIMESTAMP),
            StudyParticipantDataType.AndroidConnectivity to
                CollectionExportDefinition(CONNECTIVITY_STATE_EVENTS, PostgresColumns.SAMPLE_TIMESTAMP),
            StudyParticipantDataType.AndroidAppNetworkUsage to
                CollectionExportDefinition(APP_NETWORK_USAGE, PostgresColumns.SAMPLE_TIMESTAMP),
            StudyParticipantDataType.AndroidDeviceSettings to
                CollectionExportDefinition(DEVICE_SETTINGS, PostgresColumns.SAMPLE_TIMESTAMP),
            // Each window is exported once, at its newest capture, and selected by the window it measures.
            StudyParticipantDataType.IosScreenTime to CollectionExportDefinition(
                IOS_SCREEN_TIME_USAGE, PostgresColumns.SCREEN_TIME_OBSERVATION_START,
                ScreenTimeUsageCaptures::newestCapturesSql,
            ),
        ) + IosSourceTables.BY_SOURCE.values.associate { table ->
            checkNotNull(table.source.exportType) to CollectionExportDefinition(table.definition, table.observedAt)
        }

        /** Where one export type's rows are stored: the table, whether it is event storage, and which of its rows. */
        internal data class ExportRows(
            val table: PostgresTableDefinition,
            val eventStorage: Boolean = false,
            val rowFilter: String? = null,
        )

        internal fun exportRows(dataType: StudyParticipantDataType): ExportRows {
            COLLECTION_EXPORTS[dataType]?.let { return ExportRows(it.table) }
            USAGE_EVENT_EXPORTS[dataType]?.let { return ExportRows(CHRONICLE_USAGE_EVENTS, true, it.rowFilter) }
            SENSOR_EXPORTS[dataType]?.let { return ExportRows(ANDROID_SENSOR_DATA, rowFilter = sensorRowFilter(it)) }
            return when (dataType) {
                StudyParticipantDataType.AppUsageSurvey -> ExportRows(APP_USAGE_SURVEY)
                StudyParticipantDataType.AndroidUploadDiagnostics ->
                    ExportRows(PostgresTableDefinition(UploadDiagnosticsUploadService.TABLE))
                else -> error("Missing export source for ${dataType.name}")
            }
        }

        private val UPLOAD_DIAGNOSTICS_COLUMNS = listOf(
            "study_id", "participant_id", "random_device_id", "event_id", "diagnostic_day", "module_family",
            "issue_code", "occurrence_count", "first_occurred_at", "last_occurred_at", "http_status",
            "error_type", "uploaded_at", "capture_hold_reason",
        )
        

        internal fun diagnosticsExclusiveEndDay(endDateTime: OffsetDateTime, studyZone: ZoneId = endDateTime.offset): LocalDate =
            dayStartingAtOrAfter(endDateTime, studyZone)

        internal fun retainedDiagnosticsSql(
            filterParticipants: Boolean,
            filterStart: Boolean,
            filterEnd: Boolean,
        ): String = """
            SELECT study_id, participant_id, random_device_id, event_id, diagnostic_day, module_family,
                   issue_code, occurrence_count, first_occurred_at, last_occurred_at,
                   http_status, error_type, uploaded_at, capture_hold_reason
            FROM upload_diagnostics
            WHERE study_id = ?
              ${participantFilterSql(filterParticipants)}
              ${if (filterStart) "AND diagnostic_day >= ?::date" else ""}
              ${if (filterEnd) "AND diagnostic_day < ?::date" else ""}
            ORDER BY diagnostic_day, participant_id, random_device_id, module_family, issue_code, event_id
        """.trimIndent()

        

        internal fun collectionDataSql(dataType: StudyParticipantDataType, filterParticipants: Boolean): String {
            val definition = COLLECTION_EXPORTS[dataType]
                ?: throw IllegalArgumentException("Participant data type $dataType is not a collection-table export")
            val where = """
                ${PostgresColumns.STUDY_ID.name} = ?
                ${participantFilterSql(filterParticipants)}
                AND ${definition.timestampColumn.name} >= ?
                AND ${definition.timestampColumn.name} < ?
            """.trimIndent()
            return "${definition.rows(where)}\nORDER BY ${definition.timestampColumn.name} ASC"
        }

        internal const val FETCH_SIZE = 1_000

        internal fun bindDownloadScope(
            statement: PreparedStatement,
            studyId: UUID,
            participantIds: Set<String>,
            eventStorage: Boolean = false,
        ): Int {
            if (eventStorage) statement.setString(1, studyId.toString()) else statement.setObject(1, studyId)
            if (participantIds.isEmpty()) return 1
            statement.setArray(2, PostgresArrays.createTextArray(statement.connection, participantIds))
            return 2
        }

        internal fun usageEventRow(rs: ResultSet, columns: List<PostgresColumnDefinition>): Map<String, Any> =
            columns.associate { column ->
                when (column.name) {
                    EVENT_TYPE.name -> associateInteger(rs, EVENT_TYPE)
                    TIMESTAMP.name -> associateOffsetDatetimeWithTimezone(rs, TIMEZONE, TIMESTAMP)
                    UPLOADED_AT.name -> associateOffsetDatetimeWithTimezone(rs, TIMEZONE, UPLOADED_AT)
                    else -> associateString(rs, column)
                }
            }

        public fun associateString(rs: ResultSet, pcd: PostgresColumnDefinition) = pcd.name to rs.getString(pcd.name)
        public fun associateInteger(rs: ResultSet, pcd: PostgresColumnDefinition) = pcd.name to rs.getInt(pcd.name)
        public fun associateOffsetDatetimeWithTimezone(
            rs: ResultSet,
            timezoneColumn: PostgresColumnDefinition,
            timestampColumn: PostgresColumnDefinition
        ): Pair<String, Any> {
            val odt = rs.getObject(timestampColumn.name, OffsetDateTime::class.java)
                ?: return timestampColumn.name to ""
            val zone = zoneOrOffset(rs.getString(timezoneColumn.name) ?: OutputConstants.DEFAULT_TIMEZONE, odt)
            return timestampColumn.name to odt.toInstant().atZone(zone).toOffsetDateTime()
        }

        public fun associateObject(rs: ResultSet, pcd: PostgresColumnDefinition, clazz: Class<*>) =
            pcd.name to rs.getObject(pcd.name, clazz)

        /**
         * The row's own `timezone` column as a zone, or null when the table has none or the
         * value is not a valid zone id. Module and sensor exports render every TIMESTAMPTZ in
         * this zone so they read like the usage-event export (participant-local offset), not a
         * mix of `-04:00` on one sheet and `Z` on the next.
         */
        internal fun rowZone(rs: ResultSet, columns: Collection<PostgresColumnDefinition>): ZoneId? {
            val timezoneColumn = columns.firstOrNull { it.name == PostgresColumns.SENSOR_TIMEZONE.name } ?: return null
            val zone = rs.getString(timezoneColumn.name) ?: return null
            return runCatching { ZoneId.of(zone) }.getOrNull()
        }

        internal fun localizedTimestamp(rs: ResultSet, column: PostgresColumnDefinition, zone: ZoneId?): Any {
            val odt = rs.getObject(column.name, OffsetDateTime::class.java) ?: return ""
            return if (zone == null) odt else odt.toInstant().atZone(zone).toOffsetDateTime()
        }

        private fun participantFilterSql(enabled: Boolean): String =
            if (enabled) "AND ${PARTICIPANT_ID.name} = ANY(?)" else ""

    }

    override fun getParticipantsAppUsageSurveyData(
        studyId: UUID,
        participantIds: Set<String>,
        startDateTime: OffsetDateTime,
        endDateTime: OffsetDateTime,
        studyZone: ZoneId,
    ): Iterable<Map<String, Any>> {

        val hds = storageResolver.getPlatformReadStorage()
        val filterParticipants = participantIds.isNotEmpty()
        val iterable = BasePostgresIterable<Map<String, Any>>(
            StreamingReadTransaction(
                hds,
                appUsageSurveySql(filterParticipants),
                FETCH_SIZE,
                studyScope = storageResolver.studyReadScope(studyId),
            ) { ps ->
                var index = bindDownloadScope(ps, studyId, participantIds)
                ps.setObject(++index, firstSurveyDayFrom(startDateTime, studyZone))
                ps.setObject(++index, firstSurveyDayFrom(endDateTime, studyZone))
            }
        ) { rs ->
            mapOf(
                associateObject(rs, STUDY_ID, UUID::class.java),
                associateString(rs, PARTICIPANT_ID),
                associateString(rs, APPLICATION_LABEL),
                associateString(rs, APP_PACKAGE_NAME),
                associateOffsetDatetimeWithTimezone(rs, TIMEZONE, TIMESTAMP),
                associateOffsetDatetimeWithTimezone(rs, TIMEZONE, SUBMISSION_DATE),
                associateString(rs, TIMEZONE),
                associateString(rs, APP_USERS),
                associateString(rs, SURVEY_DATE),
                ANSWER_LAG_SECONDS to rs.getObject(ANSWER_LAG_SECONDS),
            )
        }

        return PostgresDownloadWrapper(iterable).withColumnAdvice(APP_USAGE_SURVEY.columns.map { it.name } + ANSWER_LAG_SECONDS)
    }

    override fun getParticipantsUsageEventsData(
        studyId: UUID,
        participantIds: Set<String>,
        startDateTime: OffsetDateTime,
        endDateTime: OffsetDateTime,
        dataType: StudyParticipantDataType,
    ): Iterable<Map<String, Any>> {
        val export = usageEventExport(dataType)
        val hds = storageResolver.resolveAndGetFlavor(studyId).dataSource
        val filterParticipants = participantIds.isNotEmpty()
        val pgIter = BasePostgresIterable<Map<String, Any>>(
            StreamingReadTransaction(
                hds,
                usageEventSql(dataType, filterParticipants),
                FETCH_SIZE,
                studyScope = storageResolver.studyReadScope(studyId),
            ) { ps ->
                var index = bindDownloadScope(ps, studyId, participantIds, eventStorage = true)
                ps.setObject(++index, startDateTime)
                ps.setObject(++index, endDateTime)
            }) { rs ->
            usageEventRow(rs, export.columns)
        }

        return PostgresDownloadWrapper(pgIter).withColumnAdvice(export.columns.map { it.name })
    }

    override fun getParticipantsAndroidSensorData(
        studyId: UUID,
        participantIds: Set<String>,
        dataType: StudyParticipantDataType,
        startDateTime: OffsetDateTime,
        endDateTime: OffsetDateTime,
    ): Iterable<Map<String, Any>> {
        val sensor = sensorExport(dataType)
        val hds = storageResolver.getPlatformStorage()
        val filterParticipants = participantIds.isNotEmpty()
        val iterable = BasePostgresIterable<Map<String, Any>>(
            StreamingReadTransaction(
                hds,
                androidSensorDataSql(filterParticipants, sensor),
                FETCH_SIZE,
                studyScope = storageResolver.studyReadScope(studyId),
            ) { ps ->
                var index = bindDownloadScope(ps, studyId, participantIds)
                ps.setObject(++index, startDateTime)
                ps.setObject(++index, endDateTime)
            }
        ) { rs ->
            val zone = rowZone(rs, ANDROID_SENSOR_DATA.columns)
            ANDROID_SENSOR_DATA.columns.associate { col ->
                when (col.datatype) {
                    PostgresDatatype.TIMESTAMPTZ -> col.name to localizedTimestamp(rs, col, zone)
                    PostgresDatatype.REAL -> {
                        val v = rs.getFloat(col.name)
                        col.name to if (rs.wasNull()) "" else v
                    }
                    PostgresDatatype.INTEGER -> {
                        val v = rs.getInt(col.name)
                        col.name to if (rs.wasNull()) "" else v
                    }
                    PostgresDatatype.JSONB -> col.name to (rs.getString(col.name) ?: "[]")
                    PostgresDatatype.UUID -> col.name to rs.getString(col.name)
                    else -> col.name to (rs.getString(col.name) ?: "")
                }
            }
        }

        return PostgresDownloadWrapper(iterable).withColumnAdvice(ANDROID_SENSOR_DATA_COLS)
    }

    override fun getParticipantsCollectionData(
        studyId: UUID,
        participantIds: Set<String>,
        dataType: StudyParticipantDataType,
        startDateTime: OffsetDateTime,
        endDateTime: OffsetDateTime,
    ): Iterable<Map<String, Any>> {
        val definition = COLLECTION_EXPORTS[dataType]
            ?: throw IllegalArgumentException("Participant data type $dataType is not a collection-table export")
        val filterParticipants = participantIds.isNotEmpty()
        val iterable = BasePostgresIterable<Map<String, Any>>(
            StreamingReadTransaction(
                storageResolver.getPlatformReadStorage(),
                collectionDataSql(dataType, filterParticipants),
                FETCH_SIZE,
                studyScope = storageResolver.studyReadScope(studyId),
            ) { statement ->
                var index = bindDownloadScope(statement, studyId, participantIds)
                statement.setObject(++index, startDateTime)
                statement.setObject(++index, endDateTime)
            },
        ) { resultSet ->
            val zone = rowZone(resultSet, definition.table.columns)
            definition.table.columns.associate { column ->
                val value: Any = when (column.datatype) {
                    PostgresDatatype.TIMESTAMPTZ -> localizedTimestamp(resultSet, column, zone)
                    PostgresDatatype.JSON,
                    PostgresDatatype.JSONB,
                    PostgresDatatype.TEXT_ARRAY,
                    PostgresDatatype.UUID_ARRAY,
                    PostgresDatatype.INTEGER_ARRAY,
                    PostgresDatatype.BIGINT_ARRAY,
                    PostgresDatatype.DOUBLE_ARRAY,
                    PostgresDatatype.BOOLEAN_ARRAY -> resultSet.getString(column.name) ?: ""
                    PostgresDatatype.UUID -> resultSet.getString(column.name) ?: ""
                    else -> resultSet.getObject(column.name) ?: ""
                }
                column.name to value
            }
        }
        return PostgresDownloadWrapper(iterable).withColumnAdvice(definition.table.columns.map { it.name })
    }

    private fun diagnosticDataSupplier(
        studyId: UUID,
        participantIds: Set<String>,
        startDateTime: OffsetDateTime,
        endDateTime: OffsetDateTime,
        studyZone: ZoneId,
    ): StreamingReadTransaction {
        val filterStart = startDateTime != OffsetDateTime.MIN
        val filterEnd = endDateTime != OffsetDateTime.MAX
        return StreamingReadTransaction(
            storageResolver.getPlatformReadStorage(),
            retainedDiagnosticsSql(participantIds.isNotEmpty(), filterStart, filterEnd),
            FETCH_SIZE,
            studyScope = storageResolver.studyReadScope(studyId),
        ) { statement ->
            var index = bindDownloadScope(statement, studyId, participantIds)
            // Diagnostics are kept per day: the range binds as whole days in the study zone.
            if (filterStart) statement.setObject(++index, startDateTime.atZoneSameInstant(studyZone).toLocalDate())
            if (filterEnd) statement.setObject(++index, diagnosticsExclusiveEndDay(endDateTime, studyZone))
        }
    }

    override fun getParticipantsUploadDiagnosticsData(
        studyId: UUID,
        participantIds: Set<String>,
        startDateTime: OffsetDateTime,
        endDateTime: OffsetDateTime,
    ): Iterable<Map<String, Any>> =
        getParticipantsUploadDiagnosticsData(studyId, participantIds, startDateTime, endDateTime, endDateTime.offset)

    public fun getParticipantsUploadDiagnosticsData(
        studyId: UUID,
        participantIds: Set<String>,
        startDateTime: OffsetDateTime,
        endDateTime: OffsetDateTime,
        studyZone: ZoneId,
    ): Iterable<Map<String, Any>> {
        val iterable = BasePostgresIterable<Map<String, Any>>(
            diagnosticDataSupplier(studyId, participantIds, startDateTime, endDateTime, studyZone),
        ) { resultSet ->
            val httpStatus = resultSet.getInt("http_status").let { if (resultSet.wasNull()) "" else it }
            mapOf(
                "study_id" to resultSet.getString("study_id").orEmpty(),
                "participant_id" to resultSet.getString("participant_id").orEmpty(),
                "random_device_id" to resultSet.getString("random_device_id").orEmpty(),
                "event_id" to resultSet.getString("event_id").orEmpty(),
                "diagnostic_day" to (resultSet.getObject("diagnostic_day") ?: ""),
                "module_family" to resultSet.getString("module_family").orEmpty(),
                "issue_code" to resultSet.getString("issue_code").orEmpty(),
                "occurrence_count" to resultSet.getLong("occurrence_count"),
                "first_occurred_at" to (resultSet.getObject("first_occurred_at", OffsetDateTime::class.java) ?: ""),
                "last_occurred_at" to (resultSet.getObject("last_occurred_at", OffsetDateTime::class.java) ?: ""),
                "http_status" to httpStatus,
                "error_type" to resultSet.getString("error_type").orEmpty(),
                "uploaded_at" to (resultSet.getObject("uploaded_at", OffsetDateTime::class.java) ?: ""),
                "capture_hold_reason" to resultSet.getString("capture_hold_reason").orEmpty(),
            )
        }
        return PostgresDownloadWrapper(iterable).withColumnAdvice(UPLOAD_DIAGNOSTICS_COLUMNS)
    }

    

    override fun getQuestionnaireResponses(
        studyId: UUID,
        questionnaireId: UUID
    ): Iterable<Map<String, Any>> {
        val cols = listOf(
            PostgresColumns.PARTICIPANT_ID,
            PostgresColumns.COMPLETED_AT,
            PostgresColumns.QUESTION_TITLE,
            PostgresColumns.RESPONSES
        )
        val iterable = BasePostgresIterable<Map<String, Any>>(
            StreamingReadTransaction(
                hds = storageResolver.getPlatformStorage(),
                SurveysService.GET_QUESTIONNAIRE_SUBMISSIONS_SQL,
                FETCH_SIZE,
                studyScope = storageResolver.studyReadScope(studyId),
            ) { ps ->
                ps.setObject(1, studyId)
                ps.setObject(2, questionnaireId)
            }
        ) { rs ->
            mapOf(
                associateString(rs, PostgresColumns.PARTICIPANT_ID),
                associateObject(rs, PostgresColumns.COMPLETED_AT, OffsetDateTime::class.java),
                associateString(rs, PostgresColumns.QUESTION_TITLE),
                associateString(rs, PostgresColumns.RESPONSES)
            )
        }

        return PostgresDownloadWrapper(iterable).withColumnAdvice(cols.map { it.name })
    }
}
