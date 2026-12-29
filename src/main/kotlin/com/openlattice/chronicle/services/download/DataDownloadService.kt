package com.openlattice.chronicle.services.download

import com.fasterxml.jackson.databind.node.NullNode
import com.geekbeast.mappers.mappers.ObjectMappers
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
import com.openlattice.chronicle.data.FileType
import com.openlattice.chronicle.generated.ResearchExportContracts
import com.openlattice.chronicle.generated.ResearchExportField
import com.openlattice.chronicle.generated.ResearchExportProjection
import com.openlattice.chronicle.generated.ResearchFieldType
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
import com.openlattice.chronicle.storage.PostgresEventColumns.Companion.APP_PACKAGE_NAME
import com.openlattice.chronicle.storage.PostgresEventColumns.Companion.PARTICIPANT_ID
import com.openlattice.chronicle.storage.PostgresEventColumns.Companion.STUDY_ID
import com.openlattice.chronicle.storage.PostgresEventColumns.Companion.TIMESTAMP
import com.openlattice.chronicle.storage.PostgresEventColumns.Companion.TIMEZONE
import com.openlattice.chronicle.storage.PostgresEventColumns.Companion.UNCERTAIN_REREAD
import com.openlattice.chronicle.storage.PostgresEventColumns.Companion.USAGE_RANDOM_DEVICE_ID
import com.openlattice.chronicle.storage.PostgresEventColumns.Companion.CLIENT_EVENT_ID
import com.openlattice.chronicle.storage.PostgresEventTables.Companion.CHRONICLE_USAGE_EVENTS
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
import com.openlattice.chronicle.storage.StorageResolver
import com.openlattice.chronicle.storage.IosSourceTables
import com.openlattice.chronicle.study.ParticipantDataType as StudyParticipantDataType
import java.io.OutputStream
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
        internal class CollectionExportDefinition(
            val table: PostgresTableDefinition,
            val rows: (where: String, columns: String, modern: Boolean) -> String = { where, columns, modern ->
                val source = if (modern) exportSource(table) else table.name
                "SELECT $columns FROM $source WHERE $where"
            },
        )

        /** Every export read from one dedicated table: the Android module tables and every iOS source table. */
        internal val COLLECTION_EXPORTS: Map<StudyParticipantDataType, CollectionExportDefinition> = mapOf(
            StudyParticipantDataType.AndroidSensorAvailability to
                CollectionExportDefinition(ANDROID_DEVICE_SENSOR_AVAILABILITY),
            StudyParticipantDataType.AndroidBattery to
                CollectionExportDefinition(BATTERY_TELEMETRY),
            StudyParticipantDataType.AndroidAccessibilityInteraction to
                CollectionExportDefinition(INTERACTION_EVENTS),
            StudyParticipantDataType.AndroidAudioActivity to
                CollectionExportDefinition(APP_AUDIO_ACTIVITY),
            StudyParticipantDataType.AndroidAudioContent to
                CollectionExportDefinition(APP_AUDIO_CONTENT),
            StudyParticipantDataType.AndroidNotificationActivity to
                CollectionExportDefinition(NOTIFICATION_ACTIVITY),
            StudyParticipantDataType.AndroidSleepSegments to
                CollectionExportDefinition(SLEEP_EVENTS),
            StudyParticipantDataType.AndroidActivityRecognition to
                CollectionExportDefinition(ACTIVITY_RECOGNITION_EVENTS),
            StudyParticipantDataType.AndroidHealthConnect to
                CollectionExportDefinition(HEALTH_METRICS),
            StudyParticipantDataType.AndroidConnectionStatus to
                CollectionExportDefinition(CONNECTIVITY_STATE_EVENTS),
            StudyParticipantDataType.AndroidAppNetworkUsage to
                CollectionExportDefinition(APP_NETWORK_USAGE),
            StudyParticipantDataType.AndroidSettingsHistory to
                CollectionExportDefinition(DEVICE_SETTINGS),
            // Each window is exported once, at its newest capture, and selected by the window it measures.
            StudyParticipantDataType.IosScreenTime to CollectionExportDefinition(
                IOS_SCREEN_TIME_USAGE, ScreenTimeUsageCaptures::newestCapturesSql,
            ),
            StudyParticipantDataType.IosScreenTime15Min to CollectionExportDefinition(IOS_SCREEN_TIME_USAGE),
        ) + IosSourceTables.BY_SOURCE.values.associate { table ->
            checkNotNull(table.source.exportType) to CollectionExportDefinition(table.definition)
        } + listOf(
            StudyParticipantDataType.AndroidSystemEvents to "android_system_events",
            StudyParticipantDataType.AndroidInAppSections to "android_in_app_sections",
            StudyParticipantDataType.AndroidSharedDeviceUse to "android_shared_device_use",
            StudyParticipantDataType.AndroidNotifications to "android_notifications",
            StudyParticipantDataType.IosChronicleDiagnostics to "ios_upload_diagnostics",
        ).associate { (type, table) -> type to pg19OnlyExport(type, table) }

        /**
         * A type that has a table only in the PG19 layout (the separated data types, 19 Dec 2026): its columns are the
         * generated projection, read from `public.export_<table>`; the V17 layout answers no rows.
         */
        private fun pg19OnlyExport(type: StudyParticipantDataType, table: String): CollectionExportDefinition {
            val projection = ResearchExportContracts.projection(type)
            val fields = projection.fields + projection.typedOnlyFields
            val definition = PostgresTableDefinition(table)
            fields.forEach { definition.addColumns(projectedColumn(it)) }
            // The empty V17 answer keeps study_id a uuid, as the shared scope binds it, so the scope still type-checks.
            val absent = fields.joinToString { field ->
                if (field.name == PostgresColumns.STUDY_ID.name) "NULL::uuid AS ${field.name}"
                else "NULL::${ServerMadeExports.sqlType(field.type)} AS ${field.name}"
            }
            return CollectionExportDefinition(definition) { where, columns, modern ->
                if (modern) "SELECT $columns FROM public.export_$table WHERE $where"
                else "SELECT $columns FROM (SELECT $absent) absent WHERE false AND $where"
            }
        }

        /** Tables that exist only in the PG19 layout; the V17 layout reports no rows for them. */
        internal val PG19_ONLY_TABLES: Set<String> = setOf(
            "android_system_events", "android_in_app_sections", "android_shared_device_use", "android_notifications",
            "ios_upload_diagnostics", "participant_history", "study_team_notes",
        )

        /** The storage table and connection type for an export. */
        internal data class ExportRows(
            val table: PostgresTableDefinition,
            val eventStorage: Boolean = false,
        )

        internal fun exportRows(dataType: StudyParticipantDataType): ExportRows {
            COLLECTION_EXPORTS[dataType]?.let { return ExportRows(it.table) }
            return when (dataType) {
                StudyParticipantDataType.AndroidAppUsage -> ExportRows(CHRONICLE_USAGE_EVENTS, eventStorage = true)
                StudyParticipantDataType.AndroidSensor -> ExportRows(ANDROID_SENSOR_DATA)
                StudyParticipantDataType.AppUsageSurvey -> ExportRows(APP_USAGE_SURVEY)
                StudyParticipantDataType.AndroidChronicleDiagnostics ->
                    ExportRows(PostgresTableDefinition(UploadDiagnosticsUploadService.TABLE))
                // Put together from App Usage and the other usage-log and change rows; present whenever App Usage is.
                StudyParticipantDataType.AndroidCombinedUsage,
                StudyParticipantDataType.AndroidOriginalChronicleUsage -> ExportRows(CHRONICLE_USAGE_EVENTS, eventStorage = true)
                StudyParticipantDataType.StudyDates,
                StudyParticipantDataType.EnrolledDevices,
                StudyParticipantDataType.DeviceSharing -> ExportRows(PostgresTableDefinition("devices"))
                StudyParticipantDataType.ParticipantHistory -> ExportRows(PostgresTableDefinition("participant_history"))
                StudyParticipantDataType.StudyTeamNotes -> ExportRows(PostgresTableDefinition("study_team_notes"))
                StudyParticipantDataType.ServerAvailability -> ExportRows(PostgresTableDefinition("server_availability"))
                else -> error("Missing export source for ${dataType.name}")
            }
        }

        internal fun diagnosticsExclusiveEndDay(endDateTime: OffsetDateTime, studyZone: ZoneId = endDateTime.offset): LocalDate =
            dayStartingAtOrAfter(endDateTime, studyZone)

        internal fun collectionDataSql(
            dataType: StudyParticipantDataType, filterParticipants: Boolean, modern: Boolean = false, typed: Boolean = false,
        ): String {
            val definition = COLLECTION_EXPORTS[dataType]
                ?: throw IllegalArgumentException("Participant data type $dataType is not a collection-table export")
            val projection = ResearchExportContracts.projection(dataType)
            if (dataType == StudyParticipantDataType.IosScreenTime15Min) {
                return screenTimeIntervals(projection, filterParticipants, modern)
            }
            val range = projection.rangeField
            val bounds = if (modern && dataType == StudyParticipantDataType.IosScreenTime) {
                ScreenTimeUsageCaptures.STARTS_IN_RANGE
            } else "$range >= ? AND $range < ?"
            val where = """
                ${PostgresColumns.STUDY_ID.name} = ?
                ${participantFilterSql(filterParticipants)}
                AND $bounds
            """.trimIndent()
            // A column the separated types added exists only in the PG19 export view.
            val absent = if (modern) emptySet() else projection.fields.filterTo(hashSetOf()) { field ->
                definition.table.columns.none { it.name == field.name }
            }
            val columns = projection.fieldsFor(typed && modern).joinToString(",") { field ->
                if (field in absent) "NULL::${ServerMadeExports.sqlType(field.type)} AS ${field.name}" else field.exportColumn(typed)
            }
            val rows = definition.rows(where, columns, modern)
            val query = if (typed && !modern && dataType == StudyParticipantDataType.IosScreenTime) {
                "SELECT captures.*, 'unknown'::text AS timezone_provenance FROM ($rows) captures"
            } else if (absent.isNotEmpty()) {
                // ORDER BY expressions (array and JSON casts) read input columns, so order the projected rows.
                "SELECT * FROM ($rows) exported"
            } else rows
            return "$query\n${exportOrder(projection.fields, range)}"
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
                    // The driver's Boolean, or null where the phone recorded nothing (historical rows): CSV writes
                    // true, false or an empty cell; JSON true, false or null, as the typed export does.
                    UNCERTAIN_REREAD.name -> column.name to rs.getObject(column.name)
                    else -> associateString(rs, column)
                }
            }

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

    }

    override fun getParticipantsAppUsageSurveyData(
        studyId: UUID,
        participantIds: Set<String>,
        startDateTime: OffsetDateTime,
        endDateTime: OffsetDateTime,
        studyZone: ZoneId,
        typed: Boolean,
    ): Iterable<Map<String, Any>> {

        val hds = storageResolver.getPlatformReadStorage()
        val filterParticipants = participantIds.isNotEmpty()
        val startDay = firstSurveyDayFrom(startDateTime, studyZone)
        val endDay = firstSurveyDayFrom(endDateTime, studyZone)
        val iterable = BasePostgresIterable<Map<String, Any>>(
            StreamingReadTransaction(
                hds,
                appUsageSurveySql(filterParticipants, startDay != null, endDay != null, typed),
                FETCH_SIZE,
                modernSql = appUsageSurveySql(filterParticipants, startDay != null, endDay != null, typed, modern = true),
                studyScope = storageResolver.studyReadScope(studyId),
            ) { ps ->
                var index = bindDownloadScope(ps, studyId, participantIds)
                if (startDay != null) ps.setObject(++index, startDay)
                if (endDay != null) ps.setObject(++index, endDay)
            }
        ) { rs ->
            if (typed) typedRow(rs, APP_USAGE_SURVEY_FIELDS, rowZone(rs, APP_USAGE_SURVEY.columns)) else mapOf(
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

        return PostgresDownloadWrapper(iterable).withColumnAdvice(APP_USAGE_SURVEY_FIELDS.map { it.name })
    }

    override fun getParticipantsUsageEventsData(
        studyId: UUID,
        participantIds: Set<String>,
        startDateTime: OffsetDateTime,
        endDateTime: OffsetDateTime,
        typed: Boolean,
    ): Iterable<Map<String, Any>> {
        val projection = ResearchExportContracts.projection(StudyParticipantDataType.AndroidAppUsage)
        val fields = projection.fieldsFor(typed)
        val columns = storageColumns(projection.fields, CHRONICLE_USAGE_EVENTS)
        val hds = storageResolver.resolveAndGetFlavor(studyId).dataSource
        val filterParticipants = participantIds.isNotEmpty()
        val pgIter = BasePostgresIterable<Map<String, Any>>(
            StreamingReadTransaction(
                hds,
                usageEventSql(filterParticipants, fields),
                FETCH_SIZE,
                modernSql = usageEventSql(filterParticipants, fields, modern = true),
                studyScope = storageResolver.studyReadScope(studyId),
            ) { ps ->
                var index = bindDownloadScope(ps, studyId, participantIds, eventStorage = true)
                ps.setObject(++index, startDateTime)
                ps.setObject(++index, endDateTime)
            }) { rs ->
            if (typed) typedRow(rs, fields, rowZone(rs, columns)) else usageEventRow(rs, columns)
        }

        return PostgresDownloadWrapper(pgIter).withColumnAdvice(fields.map { it.name })
    }

    override fun getParticipantsAndroidSensorData(
        studyId: UUID,
        participantIds: Set<String>,
        startDateTime: OffsetDateTime,
        endDateTime: OffsetDateTime,
        sensorTypes: Set<String>?,
        typed: Boolean,
    ): Iterable<Map<String, Any>> {
        val columns = storageColumns(ANDROID_SENSOR_FIELDS, ANDROID_SENSOR_DATA)
        val iterable = BasePostgresIterable<Map<String, Any>>(
            sensorQuery(studyId, participantIds, startDateTime, endDateTime, sensorTypes),
        ) { rs ->
            rs.sensorReading()?.let { return@BasePostgresIterable it.row(typed) }
            val zone = rowZone(rs, columns)
            if (typed) typedRow(rs, ANDROID_SENSOR_FIELDS, zone) else columns.associate { col ->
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

        return PostgresDownloadWrapper(iterable).withColumnAdvice(ANDROID_SENSOR_FIELDS.map { it.name })
    }

    internal fun downloadSensorParquet(
        studyId: UUID, participantIds: Set<String>, start: OffsetDateTime, end: OffsetDateTime,
        sensorTypes: Set<String>?, open: () -> OutputStream,
    ) {
        val query = sensorQuery(studyId, participantIds, start, end, sensorTypes, requireBursts = true)
        BasePostgresIterable(query) { checkNotNull(it.sensorReading()) }.iterator().use { rows ->
            writeSensorParquet(rows, open())
        }
    }

    private fun sensorQuery(
        studyId: UUID, participantIds: Set<String>, start: OffsetDateTime, end: OffsetDateTime,
        sensorTypes: Set<String>?, requireBursts: Boolean = false,
    ): StreamingReadTransaction {
        val bursts = SensorBurstExport(studyId, participantIds, start, end, sensorTypes)
        return StreamingReadTransaction(
            storageResolver.getPlatformStorage(),
            androidSensorDataSql(participantIds.isNotEmpty(), !sensorTypes.isNullOrEmpty()),
            FETCH_SIZE,
            modernSql = bursts.sql,
            modernBind = bursts::bind,
            modernRows = { SensorReadingCursor(it, bursts) },
            studyScope = storageResolver.studyReadScope(studyId),
        ) { ps ->
            if (requireBursts) throw SensorParquetUnavailable()
            var index = bindDownloadScope(ps, studyId, participantIds)
            ps.setObject(++index, start)
            ps.setObject(++index, end)
            if (!sensorTypes.isNullOrEmpty()) {
                ps.setArray(++index, PostgresArrays.createTextArray(ps.connection, sensorTypes))
            }
        }
    }

    override fun getParticipantsCollectionData(
        studyId: UUID,
        participantIds: Set<String>,
        dataType: StudyParticipantDataType,
        startDateTime: OffsetDateTime,
        endDateTime: OffsetDateTime,
        typed: Boolean,
    ): Iterable<Map<String, Any>> {
        val filterParticipants = participantIds.isNotEmpty()
        return collectionDownload(dataType, typed,
            StreamingReadTransaction(
                storageResolver.getPlatformReadStorage(),
                collectionDataSql(dataType, filterParticipants, typed = typed),
                FETCH_SIZE,
                modernSql = collectionDataSql(dataType, filterParticipants, modern = true, typed = typed),
                modernBind = if (dataType == StudyParticipantDataType.IosScreenTime ||
                    dataType == StudyParticipantDataType.IosScreenTime15Min) { statement ->
                    val first = bindDownloadScope(statement, studyId, participantIds) + 1
                    ScreenTimeUsageCaptures.bindModernRange(statement, first, startDateTime, endDateTime)
                } else null,
                studyScope = storageResolver.studyReadScope(studyId),
            ) { statement ->
                var index = bindDownloadScope(statement, studyId, participantIds)
                statement.setObject(++index, startDateTime)
                statement.setObject(++index, endDateTime)
            },
        )
    }

    internal fun collectionDownload(
        dataType: StudyParticipantDataType, typed: Boolean, query: StreamingReadTransaction,
    ): PostgresDownloadWrapper {
        val definition = COLLECTION_EXPORTS[dataType]
            ?: throw IllegalArgumentException("Participant data type $dataType is not a collection-table export")
        val projection = ResearchExportContracts.projection(dataType)
        val fields = projection.fieldsFor(typed)
        val columns = storageColumns(projection.fields, definition.table)
        val iterable = BasePostgresIterable<Map<String, Any>>(query) { resultSet ->
            val zone = rowZone(resultSet, columns)
            if (typed) typedRow(resultSet, fields, zone) else columns.associate { column ->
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
        return PostgresDownloadWrapper(iterable).withColumnAdvice(fields.map { it.name })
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
            modernSql = retainedDiagnosticsSql(participantIds.isNotEmpty(), filterStart, filterEnd, modern = true),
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
        typed: Boolean = false,
    ): Iterable<Map<String, Any>> {
        val iterable = BasePostgresIterable<Map<String, Any>>(
            diagnosticDataSupplier(studyId, participantIds, startDateTime, endDateTime, studyZone),
        ) { resultSet ->
            if (typed) return@BasePostgresIterable typedRow(resultSet, DIAGNOSTIC_FIELDS)
            DIAGNOSTIC_FIELDS.associate { field ->
                field.name to when (field.type) {
                    ResearchFieldType.TEXT -> resultSet.getString(field.name).orEmpty()
                    ResearchFieldType.INSTANT -> resultSet.getObject(field.name, OffsetDateTime::class.java) ?: ""
                    else -> resultSet.getObject(field.name) ?: ""
                }
            }
        }
        return PostgresDownloadWrapper(iterable).withColumnAdvice(DIAGNOSTIC_FIELDS.map { it.name })
    }

    

    override fun getQuestionnaireResponses(
        studyId: UUID,
        questionnaireId: UUID,
        v2Format: FileType?,
    ): Iterable<Map<String, Any>> {
        val cols = buildList {
            add(PostgresColumns.PARTICIPANT_ID)
            add(PostgresColumns.COMPLETED_AT)
            add(PostgresColumns.QUESTION_TITLE)
            add(PostgresColumns.RESPONSES)
            if (v2Format != null) add(PostgresColumns.SUBMISSION_ID)
        }
        val iterable = BasePostgresIterable<Map<String, Any>>(
            StreamingReadTransaction(
                hds = storageResolver.getPlatformStorage(),
                SurveysService.questionnaireSubmissionsSql(v2Format != null),
                FETCH_SIZE,
                studyScope = storageResolver.studyReadScope(studyId),
            ) { ps ->
                ps.setObject(1, studyId)
                ps.setObject(2, questionnaireId)
            }
        ) { rs ->
            val row = linkedMapOf<String, Any>(
                associateString(rs, PostgresColumns.PARTICIPANT_ID),
                associateObject(rs, PostgresColumns.COMPLETED_AT, OffsetDateTime::class.java),
                associateString(rs, PostgresColumns.QUESTION_TITLE),
            )
            if (v2Format == null) {
                row += associateString(rs, PostgresColumns.RESPONSES)
            } else {
                // One JSON value per CSV cell keeps null, [], embedded delimiters and null elements distinct.
                val answers = rs.getString(PostgresColumns.RESPONSES.name) ?: "null"
                row[PostgresColumns.RESPONSES.name] = if (v2Format == FileType.csv) answers else jsonMapper.readTree(answers)
                row += associateString(rs, PostgresColumns.SUBMISSION_ID)
            }
            row
        }

        return PostgresDownloadWrapper(iterable).withColumnAdvice(cols.map { it.name })
    }
}

private val jsonMapper = ObjectMappers.getJsonMapper()

private fun typedRow(
    rs: ResultSet, fields: List<ResearchExportField>, zone: ZoneId? = null,
): Map<String, Any> = fields.associate { (name, type) ->
    val value = when (type) {
        ResearchFieldType.TEXT -> rs.getString(name)
        ResearchFieldType.INSTANT -> rs.getObject(name, OffsetDateTime::class.java)?.let { instant ->
            zone?.let { instant.atZoneSameInstant(it).toOffsetDateTime() } ?: instant
        }
        ResearchFieldType.DAY -> rs.getObject(name, LocalDate::class.java)
        ResearchFieldType.JSON -> rs.getString(name)?.let { jsonMapper.readTree(it) }
        ResearchFieldType.ARRAY -> rs.getArray(name)?.let { array ->
            try {
                array.array
            } finally {
                array.free()
            }
        }
        ResearchFieldType.BOOLEAN, ResearchFieldType.INTEGER, ResearchFieldType.NUMBER -> rs.getObject(name)
    }
    name to (value ?: NullNode.instance)
}

private fun ResearchExportProjection.fieldsFor(typed: Boolean) = if (typed) fields + typedOnlyFields else fields

private fun projectedColumn(field: ResearchExportField): PostgresColumnDefinition =
    PostgresColumnDefinition(field.name, when (field.type) {
        ResearchFieldType.TEXT -> PostgresDatatype.TEXT
        ResearchFieldType.INSTANT -> PostgresDatatype.TIMESTAMPTZ
        ResearchFieldType.DAY -> PostgresDatatype.DATE
        ResearchFieldType.INTEGER -> PostgresDatatype.BIGINT
        ResearchFieldType.NUMBER -> PostgresDatatype.DOUBLE
        ResearchFieldType.BOOLEAN -> PostgresDatatype.BOOLEAN
        ResearchFieldType.ARRAY -> PostgresDatatype.TEXT_ARRAY
        ResearchFieldType.JSON -> PostgresDatatype.JSONB
    })

private fun storageColumns(fields: List<ResearchExportField>, table: PostgresTableDefinition) =
    fields.map { field -> table.columns.singleOrNull { it.name == field.name } ?: projectedColumn(field) }

private fun usageEventSql(filterParticipants: Boolean, fields: List<ResearchExportField>, modern: Boolean = false): String {
    val expressions = fields.joinToString(",") { field ->
        if (!modern && field.name == "timezone_provenance") {
            "CASE WHEN usage_identity_version = 2 AND timezone IS NOT NULL AND timezone <> '' " +
                "THEN 'reported_at_read' ELSE 'unknown' END AS timezone_provenance"
        } else {
            field.name
        }
    }
    return """
        SELECT $expressions
        FROM ${if (modern) exportSource(CHRONICLE_USAGE_EVENTS) else CHRONICLE_USAGE_EVENTS.name}
        WHERE ${STUDY_ID.name} = ?
        ${participantFilterSql(filterParticipants)}
        AND ${TIMESTAMP.name} >= ?
        AND ${TIMESTAMP.name} < ?
        ${exportOrder(USAGE_EVENT_FIELDS, TIMESTAMP.name, USAGE_RANDOM_DEVICE_ID.name, CLIENT_EVENT_ID.name)}
    """.trimIndent()
}

private val USAGE_EVENT_FIELDS = ResearchExportContracts.projection(StudyParticipantDataType.AndroidAppUsage).fields

/**
 * Rows by [leading] and then by every other exported column, so rows that tie on the leading columns (several at
 * one instant) come out in one order and two downloads of the same rows are byte-identical. JSON compares as text.
 */
internal fun exportOrder(fields: List<ResearchExportField>, vararg leading: String): String =
    (leading.map { "\"$it\" ASC" } + fields.filter { it.name !in leading }.map { field ->
        when (field.type) {
            ResearchFieldType.JSON -> "\"${field.name}\"::text"
            ResearchFieldType.ARRAY -> "\"${field.name}\"::text[]" // Sort the source array, not its display string.
            else -> "\"${field.name}\""
        }
    }).joinToString(", ", prefix = "ORDER BY ")

private val APP_USAGE_SURVEY_FIELDS = ResearchExportContracts.projection(StudyParticipantDataType.AppUsageSurvey).fields
private val APP_USAGE_SURVEY_COLS = APP_USAGE_SURVEY_FIELDS.filter { it.name != ANSWER_LAG_SECONDS }

// PostgreSQL renders legacy arrays consistently even when JDBC switches to binary transfer on repeated reads.
private fun ResearchExportField.exportColumn(typed: Boolean): String =
    if (!typed && type == ResearchFieldType.ARRAY) "$name::text AS $name" else name

/** Seconds from the end of the answered survey day to the answer; null on rows without a survey day. */
private const val ANSWER_LAG_SECONDS = "answer_lag_seconds"

/** Undated legacy answers belong in a full export. A day filter requires an actual survey date. */
private fun appUsageSurveySql(
    filterParticipants: Boolean,
    filterStart: Boolean,
    filterEnd: Boolean,
    typed: Boolean,
    modern: Boolean = false,
): String = """
     SELECT ${APP_USAGE_SURVEY_COLS.joinToString { it.exportColumn(typed) }},
         EXTRACT(EPOCH FROM ${SUBMISSION_DATE.name} - (((${SURVEY_DATE.name} + 1)::timestamp) AT TIME ZONE ${TIMEZONE.name}))::bigint
             AS $ANSWER_LAG_SECONDS
     FROM ${if (modern) exportSource(APP_USAGE_SURVEY) else APP_USAGE_SURVEY.name}
     WHERE ${STUDY_ID.name} = ?
     ${participantFilterSql(filterParticipants)}
     ${if (filterStart) "AND ${SURVEY_DATE.name} >= ?::date" else ""}
     ${if (filterEnd) "AND ${SURVEY_DATE.name} < ?::date" else ""}
     ${exportOrder(APP_USAGE_SURVEY_COLS, SURVEY_DATE.name)}
""".trimIndent()

/**
 * The first survey day starting at or after [instant] in the study's current [zone]. A range of days selects
 * the survey days that start inside it, judged by `survey_date` rather than the stored `event_timestamp`,
 * which keeps the day start of the zone in force when the answer was written.
 */
private fun firstSurveyDayFrom(instant: OffsetDateTime, zone: ZoneId): LocalDate? = when (instant) {
    OffsetDateTime.MIN, OffsetDateTime.MAX -> null // open bound
    else -> dayStartingAtOrAfter(instant, zone)
}

private fun dayStartingAtOrAfter(instant: OffsetDateTime, zone: ZoneId): LocalDate =
    instant.atZoneSameInstant(zone).toLocalDate().let { day ->
        if (day.atStartOfDay(zone).toInstant() < instant.toInstant()) day.plusDays(1) else day
    }

private val ANDROID_SENSOR_FIELDS = ResearchExportContracts.projection(StudyParticipantDataType.AndroidSensor).fields
private val ANDROID_SENSOR_DATA_COLS_STR = ANDROID_SENSOR_FIELDS.joinToString(",") { it.name }

/** Sensor rows in capture order; sample_id is the primary key, so the order is total without comparing the JSON values. */
internal fun androidSensorDataSql(filterParticipants: Boolean, filterSensors: Boolean): String = """
    SELECT $ANDROID_SENSOR_DATA_COLS_STR
    FROM ${ANDROID_SENSOR_DATA.name}
    WHERE ${STUDY_ID.name} = ?
    ${participantFilterSql(filterParticipants)}
    AND ${PostgresColumns.SAMPLE_TIMESTAMP.name} >= ?
    AND ${PostgresColumns.SAMPLE_TIMESTAMP.name} < ?
    ${if (filterSensors) "AND ${PostgresColumns.SENSOR_TYPE.name} = ANY(?)" else ""}
    ORDER BY ${PostgresColumns.SAMPLE_TIMESTAMP.name} ASC, ${PostgresColumns.SAMPLE_ID.name} ASC
""".trimIndent()

private val DIAGNOSTIC_FIELDS = ResearchExportContracts.projection(StudyParticipantDataType.AndroidChronicleDiagnostics).fields

/** The V17 upload_diagnostics columns; the detail columns of 19 Dec 2026 are in the PG19 export view only. */
private val LEGACY_DIAGNOSTIC_COLUMNS = setOf(
    "study_id", "participant_id", "random_device_id", "event_id", "diagnostic_day", "module_family", "issue_code",
    "occurrence_count", "first_occurred_at", "last_occurred_at", "http_status", "error_type", "uploaded_at",
    "capture_hold_reason",
)

private fun retainedDiagnosticsSql(
    filterParticipants: Boolean,
    filterStart: Boolean,
    filterEnd: Boolean,
    modern: Boolean = false,
): String = """
    SELECT ${DIAGNOSTIC_FIELDS.joinToString(",") { field ->
        if (modern || field.name in LEGACY_DIAGNOSTIC_COLUMNS) field.name else "NULL::${ServerMadeExports.sqlType(field.type)} AS ${field.name}"
    }}
    FROM ${if (modern) "public.export_upload_diagnostics" else "upload_diagnostics"}
    WHERE study_id = ?
      ${participantFilterSql(filterParticipants)}
      ${if (filterStart) "AND diagnostic_day >= ?::date" else ""}
      ${if (filterEnd) "AND diagnostic_day < ?::date" else ""}
    ORDER BY diagnostic_day, participant_id, random_device_id, module_family, issue_code, event_id
""".trimIndent()

private fun associateString(rs: ResultSet, pcd: PostgresColumnDefinition) = pcd.name to rs.getString(pcd.name)
private fun associateInteger(rs: ResultSet, pcd: PostgresColumnDefinition) = pcd.name to rs.getInt(pcd.name)
private fun associateObject(rs: ResultSet, pcd: PostgresColumnDefinition, clazz: Class<*>) =
    pcd.name to rs.getObject(pcd.name, clazz)

private fun participantFilterSql(enabled: Boolean): String =
    if (enabled) "AND ${PARTICIPANT_ID.name} = ANY(?)" else ""

/** The same study-visible relation drives discovery and the download itself. */
internal fun exportSource(table: PostgresTableDefinition): String = when (table.name) {
    ANDROID_SENSOR_DATA.name -> "(SELECT study_id FROM public.android_sensor_bursts JOIN public.streams USING (stream_id, study_key)) AS readings"
    ANDROID_DEVICE_SENSOR_AVAILABILITY.name -> "public.android_device_capabilities"
    APP_USAGE_SURVEY.name -> """(SELECT study_id, participant_id, submitted_at AS submission_date,
        application_label, app_package_name, event_at AS event_timestamp, time_zone AS timezone,
        device_user_names AS users, survey_date FROM public.app_usage_survey_answers) AS answers"""
    CHRONICLE_USAGE_EVENTS.name, UploadDiagnosticsUploadService.TABLE -> "public.export_${table.name}"
    else -> if (DataDownloadService.COLLECTION_EXPORTS.values.any { it.table.name == table.name })
        "public.export_${table.name}" else table.name
}

internal class SensorParquetUnavailable : IllegalStateException()
