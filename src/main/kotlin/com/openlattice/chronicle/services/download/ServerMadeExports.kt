package com.openlattice.chronicle.services.download

import com.geekbeast.postgres.PostgresArrays
import com.geekbeast.postgres.streams.BasePostgresIterable
import com.openlattice.chronicle.android.originalChronicleInteractionType
import com.openlattice.chronicle.android.usageInteractionType
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.collection.CollectionSettings
import com.openlattice.chronicle.collection.CollectionSource
import com.openlattice.chronicle.collection.IosCollectionSource
import com.openlattice.chronicle.converters.PostgresDownloadWrapper
import com.openlattice.chronicle.generated.ResearchExportContracts
import com.openlattice.chronicle.generated.ResearchExportField
import com.openlattice.chronicle.generated.ResearchFieldType
import com.openlattice.chronicle.storage.ParticipantHistoryRepository
import com.openlattice.chronicle.storage.StorageResolver
import com.openlattice.chronicle.storage.StreamingReadTransaction
import com.openlattice.chronicle.storage.studyReadScope
import com.openlattice.chronicle.storage.zoneOrOffset
import com.openlattice.chronicle.study.ParticipantDataType
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.util.UUID

/**
 * The downloads the server puts together from several tables (contract section 3): the combined Android usage file
 * and the Original Chronicle file for the preprocessing app, each participant's study dates, phones and shared-phone
 * answer, the study-team notes and the server's running record. They read the PG19 export views; the V17 layout,
 * which every new server replaces, has none of the tables and answers with the header only.
 */
internal class ServerMadeExports(private val storageResolver: StorageResolver) {

    data class Scope(
        val studyId: UUID,
        val participantIds: Set<String>,
        val start: OffsetDateTime,
        val end: OffsetDateTime,
        val studyZone: ZoneId,
    )

    fun combinedUsage(scope: Scope, typed: Boolean): Iterable<Map<String, Any>> =
        rows(scope, ParticipantDataType.AndroidCombinedUsage, typed, combinedUsageSql(originalChronicle = false)) { rs, row ->
            row["interaction_type"] = rs.getString("interaction_type") ?: usageInteractionType(rs.getInt("event_type"))
        }

    fun originalChronicleUsage(scope: Scope, inAppSectionsOn: Boolean): Iterable<Map<String, Any>> {
        val fields = ResearchExportContracts.projection(ParticipantDataType.AndroidOriginalChronicleUsage).fields
            .filter { inAppSectionsOn || it.name != "activity_class" }
        return rows(scope, fields, combinedUsageSql(originalChronicle = true), typed = false) { rs, row ->
            row["interaction_type"] = originalChronicleInteractionType(rs.getInt("event_type"))
        }
    }

    fun studyDates(scope: Scope): Iterable<Map<String, Any>> =
        rows(scope, ParticipantDataType.StudyDates, typed = false, STUDY_DATES_SQL)

    fun enrolledDevices(scope: Scope, typed: Boolean): Iterable<Map<String, Any>> =
        rows(scope, ParticipantDataType.EnrolledDevices, typed, ENROLLED_DEVICES_SQL)

    fun deviceSharing(scope: Scope, typed: Boolean): Iterable<Map<String, Any>> =
        rows(scope, ParticipantDataType.DeviceSharing, typed, DEVICE_SHARING_SQL)

    fun studyTeamNotes(scope: Scope, typed: Boolean): Iterable<Map<String, Any>> =
        rows(scope, ParticipantDataType.StudyTeamNotes, typed, STUDY_TEAM_NOTES_SQL)

    fun serverAvailability(scope: Scope, typed: Boolean): Iterable<Map<String, Any>> =
        rows(scope, ParticipantDataType.ServerAvailability, typed, SERVER_AVAILABILITY_SQL)

    /**
     * Each participant's history in time order: what [ParticipantHistoryRepository] and the status trigger recorded
     * (pauses and other status changes, shared-phone answers, a new phone model, silence form answers), the data types
     * the study turned on or off (study settings audit) and the ones the participant turned on or off (their consent
     * decisions). Study-wide changes have an empty participant_id.
     */
    fun participantHistory(scope: Scope, typed: Boolean): Iterable<Map<String, Any>> {
        val fields = ResearchExportContracts.projection(ParticipantDataType.ParticipantHistory).fields
        val rows = mutableListOf<HistoryRow>()
        read(scope, HISTORY_SQL) { rs ->
            rows += HistoryRow(rs.getString(1), rs.getString(2), rs.getObject(3, OffsetDateTime::class.java),
                rs.getString(4), "participant", rs.getString(5), null, rs.getString(6), rs.getString(7))
        }
        read(scope, STUDY_COLLECTION_CHANGES_SQL) { rs ->
            val at = rs.getObject(1, OffsetDateTime::class.java)
            val before = rs.getString(2)?.let { historyMapper.readValue(it, CollectionSettings::class.java) }
            val after = historyMapper.readValue(rs.getString(3), CollectionSettings::class.java)
            collectionChanges(before, after).forEach { (platform, source, on) ->
                rows += HistoryRow("", null, at, "DATA_TYPE", "study", platform, source, onOff(!on), onOff(on))
            }
        }
        val decided = mutableMapOf<String, Set<String>>()
        read(scope, PARTICIPANT_DECISIONS_SQL) { rs ->
            val participant = rs.getString(1)
            val device = rs.getString(2)
            val at = rs.getObject(3, OffsetDateTime::class.java)
            val platform = rs.getString(4)
            val accepted = historyMapper.readValue(rs.getString(5), Array<String>::class.java).toSet()
            val declined = historyMapper.readValue(rs.getString(6), Array<String>::class.java).toSet()
            val key = "$participant/$device"
            val previous = decided[key]
            decided[key] = accepted
            if (at < scope.start || at >= scope.end) return@read
            (accepted + declined).sorted().forEach { source ->
                val on = source in accepted
                val was = previous?.contains(source)
                if (was == on) return@forEach
                rows += HistoryRow(participant, device, at, "DATA_TYPE", "participant", platform, sourceLabel(source),
                    was?.let(::onOff), onOff(on))
            }
        }
        val ordered = rows.sortedWith(compareBy<HistoryRow>({ it.occurredAt }, { it.participantId }, { it.eventKind }, { it.dataType }))
            .map { row -> row.toMap(typed) }
        return PostgresDownloadWrapper(ordered).withColumnAdvice(fields.map { it.name })
    }

    private fun read(scope: Scope, modernSql: String, row: (ResultSet) -> Unit) {
        BasePostgresIterable(
            StreamingReadTransaction(
                storageResolver.getPlatformReadStorage(), "$PARAMS SELECT 1 FROM params WHERE false",
                DataDownloadService.FETCH_SIZE, modernSql = modernSql,
                studyScope = storageResolver.studyReadScope(scope.studyId),
            ) { statement -> bindScope(statement, scope) },
        ) { rs -> row(rs) }.forEach { }
    }

    private data class HistoryRow(
        val participantId: String, val randomDeviceId: String?, val occurredAt: OffsetDateTime, val eventKind: String,
        val scope: String, val platform: String?, val dataType: String?, val valueBefore: String?, val valueAfter: String,
    ) {
        fun toMap(typed: Boolean): Map<String, Any> {
            val empty: Any = if (typed) com.fasterxml.jackson.databind.node.NullNode.instance else ""
            return linkedMapOf(
                "participant_id" to participantId, "random_device_id" to (randomDeviceId ?: empty),
                "occurred_at" to occurredAt, "event_kind" to eventKind, "scope" to scope, "platform" to (platform ?: empty),
                "data_type" to (dataType ?: empty), "value_before" to (valueBefore ?: empty), "value_after" to valueAfter,
            )
        }
    }

    private fun rows(
        scope: Scope, type: ParticipantDataType, typed: Boolean, modernSql: String,
        adjust: (ResultSet, MutableMap<String, Any>) -> Unit = { _, _ -> },
    ): Iterable<Map<String, Any>> {
        val projection = ResearchExportContracts.projection(type)
        return rows(scope, if (typed) projection.fields + projection.typedOnlyFields else projection.fields, modernSql, typed, adjust)
    }

    private fun rows(
        scope: Scope, fields: List<ResearchExportField>, modernSql: String, typed: Boolean,
        adjust: (ResultSet, MutableMap<String, Any>) -> Unit = { _, _ -> },
    ): Iterable<Map<String, Any>> {
        val iterable = BasePostgresIterable<Map<String, Any>>(
            StreamingReadTransaction(
                storageResolver.getPlatformReadStorage(),
                legacySql(fields),
                DataDownloadService.FETCH_SIZE,
                modernSql = modernSql,
                studyScope = storageResolver.studyReadScope(scope.studyId),
            ) { statement -> bindScope(statement, scope) },
        ) { rs ->
            val row = LinkedHashMap<String, Any>()
            val zone = rs.zoneColumn(fields)
            fields.forEach { field -> row[field.name] = rs.value(field, typed, zone) }
            adjust(rs, row)
            row
        }
        return PostgresDownloadWrapper(iterable).withColumnAdvice(fields.map { it.name })
    }

    companion object {
        /** Every query starts from the same bound scope, so the binds are the same on both layouts. */
        private const val PARAMS = """
            WITH params AS MATERIALIZED (
                SELECT ?::uuid AS study_id, ?::text[] AS participants, ?::timestamptz AS start_at,
                       ?::timestamptz AS end_at, ?::text AS zone
            )
        """

        private fun participantFilter(alias: String) =
            "(cardinality(p.participants) = 0 OR $alias.participant_id = ANY(p.participants))"

        internal fun bindScope(statement: PreparedStatement, scope: Scope) {
            statement.setObject(1, scope.studyId)
            statement.setArray(2, PostgresArrays.createTextArray(statement.connection, scope.participantIds))
            statement.setObject(3, scope.start)
            statement.setObject(4, scope.end)
            statement.setString(5, scope.studyZone.id)
        }

        internal fun legacySql(fields: List<ResearchExportField>): String = "$PARAMS SELECT ${nullColumns(fields)} FROM params WHERE false"

        internal fun nullColumns(fields: List<ResearchExportField>): String =
            fields.joinToString { "NULL::${sqlType(it.type)} AS ${it.name}" }

        internal fun sqlType(type: ResearchFieldType): String = when (type) {
            ResearchFieldType.TEXT -> "text"
            ResearchFieldType.INSTANT -> "timestamptz"
            ResearchFieldType.DAY -> "date"
            ResearchFieldType.INTEGER -> "bigint"
            ResearchFieldType.NUMBER -> "double precision"
            ResearchFieldType.BOOLEAN -> "boolean"
            ResearchFieldType.ARRAY -> "text[]"
            ResearchFieldType.JSON -> "jsonb"
        }

        private fun range(alias: String, column: String) =
                "$alias.study_id = p.study_id AND ${participantFilter(alias)} AND $alias.$column >= p.start_at AND $alias.$column < p.end_at"

        private val additionalUsageRows = """
                UNION ALL
                SELECT s.participant_id, s.random_device_id, s.app_package_name, NULL, s.interaction_type, s.event_type,
                       s.event_timestamp, s.timezone, NULL, s.uploaded_at, s.event_id, s.uncertain_reread, s.timezone_provenance
                FROM public.export_android_system_events s, params p
                WHERE ${range("s", "event_timestamp")} AND s.event_type IN (15, 16, 17, 18, 26, 27, 28, 29)
                UNION ALL
                SELECT n.participant_id, n.random_device_id, n.app_package_name, NULL, n.interaction_type, n.event_type,
                       n.event_timestamp, n.timezone, n.application_label, n.uploaded_at, n.client_event_id,
                       n.uncertain_reread, n.timezone_provenance
                FROM public.export_android_notifications n, params p
                WHERE ${range("n", "event_timestamp")}
                UNION ALL
                SELECT t.participant_id, t.random_device_id, 'android', NULL, NULL,
                       CASE t.trigger WHEN 'CONFIGURATION_CHANGE' THEN 5 WHEN 'BATTERY_SAVER_ON' THEN 65552 ELSE 65553 END,
                       t.sample_timestamp, t.timezone, NULL, t.uploaded_at, t.event_id, NULL, NULL
                FROM public.export_device_settings t, params p
                WHERE ${range("t", "sample_timestamp")} AND t.trigger IN ('CONFIGURATION_CHANGE', 'BATTERY_SAVER_ON', 'BATTERY_SAVER_OFF')
                UNION ALL
                SELECT b.participant_id, b.random_device_id, 'android', NULL, NULL,
                       CASE b.trigger WHEN 'BATTERY_LOW' THEN 65537 WHEN 'BATTERY_OKAY' THEN 65538
                                      WHEN 'POWER_CONNECTED' THEN 65539 ELSE 65540 END,
                       b.sample_timestamp, b.timezone, NULL, b.uploaded_at, b.sample_id, NULL, NULL
                FROM public.export_battery_telemetry b, params p
                WHERE ${range("b", "sample_timestamp")} AND b.trigger IN ('BATTERY_LOW', 'BATTERY_OKAY', 'POWER_CONNECTED', 'POWER_DISCONNECTED')
                UNION ALL
                SELECT c.participant_id, c.random_device_id, 'android', NULL, NULL,
                       CASE WHEN c.event_type = 'AVAILABLE' THEN 65568 WHEN c.event_type = 'LOST' THEN 65569
                            WHEN c.airplane_mode THEN 65570 ELSE 65571 END,
                       c.sample_timestamp, c.timezone, NULL, c.uploaded_at, c.event_id, NULL, NULL
                FROM public.export_connectivity_state_events c, params p
                WHERE ${range("c", "sample_timestamp")} AND c.event_type IN ('AVAILABLE', 'LOST', 'AIRPLANE_MODE_CHANGED')
            """

        /**
         * App Usage rows and the other usage-log types the study keeps in their own tables (System Events 15-18 and
         * 26-29, Notifications, Configuration Change from Settings History), plus the Battery, Connection Status and
         * Battery Saver change rows under their Chronicle row codes. The Original Chronicle file has only App Usage
         * rows, as previous Chronicle's file had. `username` is the Shared Device Use answer whose span holds the row;
         * `activity_class` is the In-App Sections value of types 1, 2 and 23, or the service class of 19 and 20.
         */
        internal fun combinedUsageSql(originalChronicle: Boolean): String {
            val others = if (originalChronicle) "" else additionalUsageRows
            val serviceClass = if (originalChronicle) "NULL" else "CASE WHEN e.event_type IN (19, 20) THEN e.service_class END"
            return """
                $PARAMS,
                usage_rows AS (
                    SELECT e.participant_id, e.random_device_id, e.app_package_name, $serviceClass AS service_class,
                           e.interaction_type, e.event_type, e.event_timestamp, e.timezone, e.application_label,
                           e.uploaded_at, e.client_event_id, e.uncertain_reread, e.timezone_provenance
                    FROM public.export_chronicle_usage_events e, params p
                    WHERE e.study_id = p.study_id::text AND ${participantFilter("e")}
                      AND e.event_timestamp >= p.start_at AND e.event_timestamp < p.end_at
                    $others
                ),
                sections AS MATERIALIZED (
                    SELECT i.participant_id, i.random_device_id, i.client_event_id, i.activity_class
                    FROM public.export_android_in_app_sections i, params p
                    WHERE ${range("i", "event_timestamp")}
                ),
                answers AS MATERIALIZED (
                    SELECT a.participant_id, a.random_device_id, a.answer, a.answered_at, a.applies_from, a.applies_until
                    FROM public.export_android_shared_device_use a, params p
                    WHERE a.study_id = p.study_id AND ${participantFilter("a")}
                      AND a.applies_until > p.start_at AND a.applies_from < p.end_at
                )
                SELECT p.study_id::text AS study_id, r.participant_id, r.app_package_name,
                       coalesce(sections.activity_class, r.service_class) AS activity_class, r.interaction_type,
                       r.event_type, r.event_timestamp, r.timezone, label.answer AS username, r.application_label,
                       r.uploaded_at, r.client_event_id, r.random_device_id::text AS random_device_id, r.uncertain_reread,
                       r.timezone_provenance
                FROM usage_rows r CROSS JOIN params p
                LEFT JOIN sections ON r.event_type IN (1, 2, 23) AND sections.participant_id = r.participant_id
                     AND sections.random_device_id = r.random_device_id AND sections.client_event_id = r.client_event_id
                LEFT JOIN LATERAL (
                    SELECT answers.answer FROM answers
                    WHERE answers.participant_id = r.participant_id AND answers.random_device_id = r.random_device_id
                      AND r.event_timestamp >= answers.applies_from AND r.event_timestamp < answers.applies_until
                    ORDER BY answers.answered_at DESC LIMIT 1
                ) label ON true
                ORDER BY r.event_timestamp, r.participant_id, r.random_device_id, r.client_event_id, r.event_type
            """.trimIndent()
        }

        /** A participant's phones: the devices whose enrollment the participant accepted (an ENROLLMENT decision). */
        private fun enrolled() = """
            enrolled AS MATERIALIZED (
                SELECT key.participant_id, key.random_device_id, min(ack.acknowledged_at) AS enrolled_at
                FROM public.api_keys key
                JOIN public.participant_collection_acknowledgment ack
                  ON ack.evidence_api_key_id = key.key_id AND ack.collection_trigger = 'ENROLLMENT'
                CROSS JOIN params p
                WHERE key.study_id = p.study_id AND key.random_device_id IS NOT NULL AND ${participantFilter("key")}
                GROUP BY key.participant_id, key.random_device_id
            )
        """

        /**
         * One row per participant from the enrollment day to the day collection stopped (withdrawal, completion or
         * the study end) or today, then one row per run of whole days inside a pause, all in the study time zone.
         */
        private val STUDY_DATES_SQL = """
            $PARAMS, ${enrolled()},
            windows AS (
                SELECT e.participant_id, min(e.enrolled_at) AS started_at,
                       least(clock_timestamp(), limits.study_ends_at, (
                           SELECT max(h.occurred_at) FROM public.participant_history h
                           WHERE h.study_id = p.study_id AND h.participant_id = e.participant_id
                             AND h.event_kind = 'PARTICIPATION_STATUS'
                             AND h.value_after IN ('NOT_ENROLLED', 'COLLECTION_COMPLETED')
                             AND participant.participation_status IN ('NOT_ENROLLED', 'COLLECTION_COMPLETED')
                       )) AS ended_at
                FROM enrolled e CROSS JOIN params p
                JOIN public.study_participants participant
                  ON participant.study_id = p.study_id AND participant.participant_id = e.participant_id
                LEFT JOIN public.study_limits limits ON limits.study_id = p.study_id
                GROUP BY e.participant_id, p.study_id, limits.study_ends_at, participant.participation_status
            ),
            dated AS (
                SELECT w.participant_id, (w.started_at AT TIME ZONE p.zone)::date AS start_date,
                       greatest((w.ended_at AT TIME ZONE p.zone)::date, (w.started_at AT TIME ZONE p.zone)::date) AS end_date
                FROM windows w CROSS JOIN params p
            ),
            pauses AS (
                SELECT h.participant_id, h.occurred_at AS paused_at,
                       coalesce(lead(h.occurred_at) OVER (PARTITION BY h.participant_id ORDER BY h.occurred_at, h.recorded_at),
                                clock_timestamp()) AS resumed_at, h.value_after
                FROM public.participant_history h CROSS JOIN params p
                WHERE h.study_id = p.study_id AND h.event_kind = 'PARTICIPATION_STATUS' AND ${participantFilter("h")}
            ),
            excluded AS (
                SELECT d.participant_id, d.start_date, d.end_date,
                       greatest(d.start_date, CASE WHEN (x.paused_at AT TIME ZONE p.zone)::time = '00:00'
                           THEN (x.paused_at AT TIME ZONE p.zone)::date ELSE (x.paused_at AT TIME ZONE p.zone)::date + 1 END) AS first_day,
                       least(d.end_date, (x.resumed_at AT TIME ZONE p.zone)::date - 1) AS last_day
                FROM pauses x JOIN dated d USING (participant_id) CROSS JOIN params p
                WHERE x.value_after = 'PAUSED'
            )
            SELECT participant_id, start_date, end_date, NULL::date AS exclusion_start_date,
                   NULL::date AS exclusion_end_date, NULL::text AS exclusion_label
            FROM dated
            UNION ALL
            SELECT participant_id, start_date, end_date, first_day, last_day, 'Paused'
            FROM excluded WHERE first_day <= last_day
            ORDER BY participant_id, exclusion_start_date NULLS FIRST
        """.trimIndent()

        private val ENROLLED_DEVICES_SQL = """
            $PARAMS, ${enrolled()}
            SELECT e.participant_id, count(*) AS device_count,
                   count(*) FILTER (WHERE d.device_type = 'Android') AS android_device_count,
                   count(*) FILTER (WHERE d.device_type = 'Ios') AS ios_device_count,
                   array_remove(array_agg(DISTINCT d.model ORDER BY d.model), NULL) AS device_models,
                   min(e.enrolled_at) AS first_enrolled_at
            FROM enrolled e CROSS JOIN params p
            JOIN public.devices d ON d.study_id = p.study_id AND d.random_device_id = e.random_device_id
            GROUP BY e.participant_id
            ORDER BY e.participant_id
        """.trimIndent()

        /**
         * One status per enrolled participant: Shared when an answer in force during the download's period said
         * someone else uses the phone (the answer standing at the start counts), Non-Shared otherwise.
         */
        private val DEVICE_SHARING_SQL = """
            $PARAMS, ${enrolled()},
            sharing_history AS (
                SELECT h.*
                FROM public.participant_history h CROSS JOIN params p
                WHERE h.study_id = p.study_id AND h.event_kind = 'SHARED_DEVICE' AND ${participantFilter("h")}
            ),
            ${ParticipantHistoryRepository.SHARING_TIMES_SQL},
            answers AS (
                SELECT s.*, lead(s.effective_at) OVER (
                    PARTITION BY s.participant_id ORDER BY s.effective_at, s.recorded_at, s.history_id
                ) AS replaced_at
                FROM sharing_times s
            )
            SELECT e.participant_id,
                   CASE WHEN bool_or(a.value_after = 'Shared') THEN 'Shared' ELSE 'Non-Shared' END AS sharing_status,
                   max(a.effective_at) AS answered_at
            FROM (SELECT DISTINCT participant_id FROM enrolled) e CROSS JOIN params p
            LEFT JOIN answers a ON a.participant_id = e.participant_id AND a.effective_at < p.end_at
                 AND (a.replaced_at IS NULL OR a.replaced_at > p.start_at)
            GROUP BY e.participant_id
            ORDER BY e.participant_id
        """.trimIndent()

        private val STUDY_TEAM_NOTES_SQL = """
            $PARAMS
            SELECT n.participant_id, n.note_id::text AS note_id, n.refers_to, n.note, n.written_by, n.written_at,
                   n.edited_by, n.edited_at
            FROM public.study_team_notes n CROSS JOIN params p
            WHERE n.study_id = p.study_id AND ${participantFilter("n")}
              AND n.refers_to >= (p.start_at AT TIME ZONE p.zone)::date
              AND n.refers_to <= ((p.end_at - interval '1 microsecond') AT TIME ZONE p.zone)::date
            ORDER BY n.participant_id, n.refers_to, n.written_at, n.note_id
        """.trimIndent()

        private val historyMapper = com.geekbeast.mappers.mappers.ObjectMappers.newJsonMapper()

        /** The data types whose effective on/off changed between two DataCollection settings, as (platform, label, on). */
        internal fun collectionChanges(before: CollectionSettings?, after: CollectionSettings): List<Triple<String, String, Boolean>> {
            fun <S : CollectionSource> changes(platform: String, sources: Collection<S>, enabled: (CollectionSettings) -> Set<S>) =
                sources.mapNotNull { source ->
                    val on = source in enabled(after)
                    val was = before?.let { source in enabled(it) } ?: false
                    if (on == was || source.label() == null) null else Triple(platform, checkNotNull(source.label()), on)
                }
            return changes("android", AndroidCollectionSource.entries) { it.android.effectiveEnabledSources() } +
                changes("ios", IosCollectionSource.entries) { it.ios.effectiveEnabledSources() }
        }

        private val HISTORY_SQL = """
            $PARAMS
            SELECT h.participant_id, h.random_device_id::text, h.occurred_at, h.event_kind, h.platform, h.value_before,
                   h.value_after
            FROM public.participant_history h CROSS JOIN params p
            WHERE h.study_id = p.study_id AND ${participantFilter("h")}
              AND h.occurred_at >= p.start_at AND h.occurred_at < p.end_at
        """.trimIndent()

        private val STUDY_COLLECTION_CHANGES_SQL = """
            $PARAMS
            SELECT a.changed_at, a.before_value::text, a.after_value::text
            FROM public.study_settings_audit a CROSS JOIN params p
            WHERE a.study_id = p.study_id AND a.setting_key = 'DataCollection'
              AND a.changed_at >= p.start_at AND a.changed_at < p.end_at
            ORDER BY a.changed_at, a.id
        """.trimIndent()

        /** Every decision in order, so the first one in the period is compared with the one before it. */
        private val PARTICIPANT_DECISIONS_SQL = """
            $PARAMS
            SELECT ack.participant_id, coalesce(key.random_device_id::text, ack.source_random_device_id), ack.acknowledged_at,
                   ack.platform, ack.acknowledged_modules::text, ack.declined_modules::text
            FROM public.participant_collection_acknowledgment ack CROSS JOIN params p
            LEFT JOIN public.api_keys key ON key.key_id = ack.evidence_api_key_id
            WHERE ack.study_id = p.study_id AND ${participantFilter("ack")}
            ORDER BY ack.participant_id, ack.source_random_device_id, ack.decision_seq
        """.trimIndent()

        /** The longest pause between two heartbeats that still counts as running ([ServerAvailabilityRecorder]). */
        const val DOWN_AFTER_SECONDS: Long = 90

        /**
         * Each server run, and each gap between runs (or within one, past [DOWN_AFTER_SECONDS] without a heartbeat)
         * when the server was not running or could not write to its database, so took no uploads.
         */
        private val SERVER_AVAILABILITY_SQL = """
            $PARAMS,
            runs AS (
                SELECT started_at, ended_at, detail,
                       lag(ended_at) OVER (ORDER BY started_at, run_id) AS previous_end
                FROM public.server_availability
            )
            SELECT started_at, ended_at, kind, detail FROM (
                SELECT r.started_at, r.ended_at, 'Running' AS kind, r.detail FROM runs r
                UNION ALL
                SELECT r.previous_end, r.started_at, 'Down',
                       'Server not running or database unavailable; uploads were refused or waited on the phones'
                FROM runs r WHERE r.started_at - r.previous_end > make_interval(secs => $DOWN_AFTER_SECONDS)
            ) spans CROSS JOIN params p
            WHERE spans.ended_at >= p.start_at AND spans.started_at < p.end_at
            ORDER BY started_at, kind
        """.trimIndent()
    }
}

private fun onOff(on: Boolean) = if (on) "On" else "Off"

private fun sourceLabel(id: String): String =
    (AndroidCollectionSource.entries.firstOrNull { it.id == id }?.label
        ?: IosCollectionSource.entries.firstOrNull { it.id == id }?.label) ?: id

private fun CollectionSource.label(): String? = when (this) {
    is AndroidCollectionSource -> label
    is IosCollectionSource -> label
}

private fun ResultSet.zoneColumn(fields: List<ResearchExportField>): String? =
    if (fields.any { it.name == "timezone" }) getString("timezone") else null

/** CSV cells: instants in the row's own zone where it has one, empty cells for nulls; typed rows keep types. */
private fun ResultSet.value(field: ResearchExportField, typed: Boolean, zone: String?): Any {
    val name = field.name
    val value: Any? = when (field.type) {
        ResearchFieldType.TEXT -> getString(name)
        ResearchFieldType.INSTANT -> getObject(name, OffsetDateTime::class.java)?.let { instant ->
            zone?.let { instant.toInstant().atZone(zoneOrOffset(it, instant)).toOffsetDateTime() } ?: instant
        }
        ResearchFieldType.DAY -> getObject(name, LocalDate::class.java)
        ResearchFieldType.INTEGER, ResearchFieldType.NUMBER, ResearchFieldType.BOOLEAN -> getObject(name)
        ResearchFieldType.ARRAY -> if (typed) arrayValue(name) else getString(name)
        ResearchFieldType.JSON -> getString(name)
    }
    return value ?: if (typed) com.fasterxml.jackson.databind.node.NullNode.instance else ""
}

private fun ResultSet.arrayValue(name: String): Any? {
    val array = getArray(name) ?: return null
    return try { array.array } finally { array.free() }
}
