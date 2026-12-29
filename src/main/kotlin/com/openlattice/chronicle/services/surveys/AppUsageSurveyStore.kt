package com.openlattice.chronicle.services.surveys

import com.geekbeast.postgres.PostgresArrays
import com.openlattice.chronicle.storage.ChroniclePostgresTables.Companion.APP_USAGE_SURVEY
import com.openlattice.chronicle.storage.StorageLayout
import com.openlattice.chronicle.storage.StorageResolver
import com.openlattice.chronicle.storage.SurveyEnrollment
import com.openlattice.chronicle.util.SqlFailures
import java.sql.Connection
import java.sql.ResultSet
import java.sql.SQLException
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID

/** Reads usage transitions for survey days and reads and writes their answers. */
internal class AppUsageSurveyStore(private val storageResolver: StorageResolver) {
    internal companion object {
        private const val SELECTED = "app_package_name, application_label, event_timestamp, event_type, interaction_type"
        /** Legacy rows carried the device user's label; the participant's own rows have none. */
        private const val PARTICIPANT = "study_id = ? AND participant_id = ? AND (username IS NULL OR username = '')"

        private const val FOREGROUND = "(event_type = 1 OR interaction_type = 'Move to Foreground')"
        private const val SESSION = "(event_type IN (1, 2) OR interaction_type IN ('Move to Foreground', 'Move to Background'))"
        private const val RESTART = "event_type IN (26, 27)"

        /** Bind order: study, participant, span start, span end. */
        private val IN_SPAN_SQL = """
            SELECT $SELECTED FROM chronicle_usage_events
            WHERE $PARTICIPANT AND event_timestamp >= ? AND event_timestamp < ? AND ($SESSION OR $RESTART)
        """.trimIndent()

        /**
         * Each app's last session event before the span, foreground last among equal instants. Bind order: study,
         * participant, span start.
         * Known limit: scans the participant's whole history before the span; an index-only per-app lookup if it grows.
         */
        private val CARRIED_SQL = """
            SELECT DISTINCT ON (app_package_name) $SELECTED FROM chronicle_usage_events
            WHERE $PARTICIPANT AND event_timestamp < ? AND $SESSION
            ORDER BY app_package_name, event_timestamp DESC, $FOREGROUND DESC
        """.trimIndent()

        /** The last restart before the span. Bind order: study, participant, span start. */
        private val LAST_RESTART_SQL = """
            SELECT $SELECTED FROM chronicle_usage_events
            WHERE $PARTICIPANT AND event_timestamp < ? AND $RESTART
            ORDER BY event_timestamp DESC, event_type DESC LIMIT 1
        """.trimIndent()

        /** Each app's first session event from the span end, background first among equal instants. Bind: study, participant, span end. */
        private val NEXT_SQL = """
            SELECT DISTINCT ON (app_package_name) $SELECTED FROM chronicle_usage_events
            WHERE $PARTICIPANT AND event_timestamp >= ? AND $SESSION
            ORDER BY app_package_name, event_timestamp, $FOREGROUND
        """.trimIndent()

        /** The first restart from the span end. Bind order: study, participant, span end. */
        private val NEXT_RESTART_SQL = """
            SELECT $SELECTED FROM chronicle_usage_events
            WHERE $PARTICIPANT AND event_timestamp >= ? AND $RESTART
            ORDER BY event_timestamp, event_type LIMIT 1
        """.trimIndent()

        /**
         * Original Chronicle includes restarts in usage. Separated collection puts them in System Events.
         * Keep the nearest transition on either side of the span for each device and app, with a separate
         * group for that device's restarts. Shared Device Use answers are independent of survey eligibility.
         */
        private val MODERN_TRANSITIONS_SQL = """
            WITH scope AS (
                SELECT ?::text AS study, ?::text AS participant, ?::timestamptz AS from_time, ?::timestamptz AS to_time
            ), events AS NOT MATERIALIZED (
                SELECT $SELECTED, random_device_id, from_time, to_time
                FROM public.export_chronicle_usage_events CROSS JOIN scope
                WHERE study_id = study AND participant_id = participant AND ($SESSION OR $RESTART)
                UNION ALL
                SELECT app_package_name, NULL::text, event_timestamp, event_type, interaction_type,
                       random_device_id, from_time, to_time
                FROM public.export_android_system_events CROSS JOIN scope
                WHERE study_id = study::uuid AND participant_id = participant AND $RESTART
            ), timeline AS NOT MATERIALIZED (
                SELECT *, CASE WHEN $RESTART THEN NULL ELSE app_package_name END AS app_group FROM events
            )
            SELECT * FROM timeline WHERE event_timestamp >= from_time AND event_timestamp < to_time
            UNION ALL
            (SELECT DISTINCT ON (random_device_id, app_group) * FROM timeline WHERE event_timestamp < from_time
             ORDER BY random_device_id, app_group, event_timestamp DESC, $FOREGROUND DESC, event_type DESC)
            UNION ALL
            (SELECT DISTINCT ON (random_device_id, app_group) * FROM timeline WHERE event_timestamp >= to_time
             ORDER BY random_device_id, app_group, event_timestamp, $FOREGROUND, event_type)
        """.trimIndent()

        private val ANSWERS_SQL = """
            SELECT app_package_name, event_timestamp, survey_date, timezone, users FROM ${APP_USAGE_SURVEY.name}
            WHERE study_id = ? AND participant_id = ?
        """.trimIndent()

        private val INSERT_SQL = """
            INSERT INTO ${APP_USAGE_SURVEY.name}
                (study_id, participant_id, submission_date, application_label, app_package_name, event_timestamp,
                 timezone, users, survey_date)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
        """.trimIndent()

        private val MODERN_ANSWERS_SQL = """
            SELECT app_package_name, event_at AS event_timestamp, survey_date, time_zone AS timezone,
                   device_user_names AS users FROM public.app_usage_survey_answers
            WHERE study_id = ? AND participant_id = ?
        """.trimIndent()

        private val MODERN_INSERT_SQL = """
            INSERT INTO public.app_usage_survey_answers
                (study_id, participant_id, submitted_at, application_label, app_package_name, event_at,
                 time_zone, device_user_names, survey_date)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
        """.trimIndent()

        private const val UNIQUE_VIOLATION = "23505"

        private fun kind(rows: ResultSet): UsageTransitionKind? = when (rows.getInt("event_type")) {
            1 -> UsageTransitionKind.FOREGROUND
            2 -> UsageTransitionKind.BACKGROUND
            26 -> UsageTransitionKind.SHUTDOWN
            27 -> UsageTransitionKind.STARTUP
            else -> when (rows.getString("interaction_type")) {
                "Move to Foreground" -> UsageTransitionKind.FOREGROUND
                "Move to Background" -> UsageTransitionKind.BACKGROUND
                else -> null
            }
        }
    }

    /** What [AppUsageDays.foreground] needs for [span]: carried-in state, the span's own transitions and what ends them. */
    fun transitions(studyId: UUID, participantId: String, span: OpenEndRange<Instant>, excluded: Collection<String>): List<UsageTransition> {
        val events = storageResolver.resolveAndGetFlavor(studyId).dataSource
        return events.connection.use { connection ->
            val modern = StorageLayout.isModern(connection)
            val start = span.start.atOffset(ZoneOffset.UTC)
            val end = span.endExclusive.atOffset(ZoneOffset.UTC)
            val queries = if (modern) {
                listOf(MODERN_TRANSITIONS_SQL to listOf(start, end))
            } else {
                listOf(IN_SPAN_SQL to listOf(start, end), CARRIED_SQL to listOf(start), LAST_RESTART_SQL to listOf(start),
                    NEXT_SQL to listOf(end), NEXT_RESTART_SQL to listOf(end))
            }
            queries.flatMap { (query, bounds) ->
                connection.prepareStatement(query).use { statement ->
                    statement.setString(1, studyId.toString())
                    statement.setString(2, participantId)
                    bounds.forEachIndexed { index, bound -> statement.setObject(index + 3, bound) }
                    statement.executeQuery().use { rows ->
                        generateSequence { if (rows.next()) rows else null }.mapNotNull { row ->
                            val kind = kind(row) ?: return@mapNotNull null
                            val app = row.getString("app_package_name") ?: return@mapNotNull null
                            UsageTransition(app, row.getString("application_label"),
                                row.getObject("event_timestamp", OffsetDateTime::class.java).toInstant(), kind,
                                if (modern) row.getObject("random_device_id", UUID::class.java) else null)
                        }.toList()
                    }
                }
            }
        }.filter { it.kind == UsageTransitionKind.SHUTDOWN || it.kind == UsageTransitionKind.STARTUP || it.app !in excluded }
    }

    fun answers(connection: Connection, studyId: UUID, participantId: String, enrollment: SurveyEnrollment? = null): List<StoredAnswer> {
        val modern = StorageLayout.isModern(connection)
        val query = if (modern) MODERN_ANSWERS_SQL else ANSWERS_SQL
        // Answers are participant-level. Exclude legacy Android events and responses made before this phone enrolled.
        val since = enrollment?.from?.takeIf { enrollment.iosDevice != null }
        val column = if (modern) "submitted_at" else "submission_date"
        val condition = if (since != null) " AND survey_date IS NOT NULL AND $column >= ?" else ""
        return connection.prepareStatement(query + condition).use { statement ->
            statement.setObject(1, studyId)
            statement.setString(2, participantId)
            if (since != null) statement.setObject(3, since.atOffset(ZoneOffset.UTC))
            statement.executeQuery().use { rows ->
                generateSequence { if (rows.next()) rows else null }.map { row ->
                    StoredAnswer(row.getString("app_package_name"),
                        row.getObject("event_timestamp", OffsetDateTime::class.java).toInstant(),
                        row.getObject("survey_date", LocalDate::class.java),
                        row.getString("timezone")?.let(ZoneId::of),
                        (row.getArray("users")?.array as? Array<*>)?.map { it.toString() }.orEmpty())
                }.toList()
            }
        }
    }

    /** Plain inserts: an answer that already exists is a conflict, never silently kept or replaced. */
    fun insert(
        connection: Connection,
        studyId: UUID,
        participantId: String,
        date: LocalDate,
        zone: ZoneId,
        answeredAt: OffsetDateTime,
        rows: List<AppUsageAnswerRow>,
    ): Boolean = try {
        connection.prepareStatement(if (StorageLayout.isModern(connection)) MODERN_INSERT_SQL else INSERT_SQL).use { statement ->
            rows.forEach { row ->
                statement.setObject(1, studyId)
                statement.setString(2, participantId)
                statement.setObject(3, answeredAt)
                statement.setString(4, row.app?.label)
                statement.setString(5, row.app?.app ?: "")
                statement.setObject(6, row.blockStart.atZone(zone).toOffsetDateTime())
                statement.setString(7, zone.id)
                statement.setArray(8, PostgresArrays.createTextArray(connection, row.users))
                statement.setObject(9, date)
                statement.addBatch()
            }
            statement.executeBatch()
        }
        true
    } catch (failure: SQLException) {
        // A batch reports its statement's error as the next exception.
        if (generateSequence(failure) { it.nextException }.any { it.sqlState == UNIQUE_VIOLATION }) false else throw SqlFailures.sanitize(failure)
    }
}
