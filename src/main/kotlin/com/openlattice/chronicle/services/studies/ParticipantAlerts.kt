package com.openlattice.chronicle.services.studies

import com.geekbeast.mappers.mappers.ObjectMappers
import com.fasterxml.jackson.databind.JsonNode
import com.openlattice.chronicle.android.AndroidSensorType
import com.openlattice.chronicle.collection.withConsentEpochs
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.collection.AndroidSourceSetting
import com.openlattice.chronicle.collection.CollectionCadence
import com.openlattice.chronicle.collection.CollectionPrivacyClass
import com.openlattice.chronicle.collection.CollectionSettings
import com.openlattice.chronicle.collection.CollectionSource
import com.openlattice.chronicle.collection.IosSourceSetting
import com.openlattice.chronicle.collection.SourceSetting
import com.openlattice.chronicle.notifications.StudyNotificationSettings
import com.openlattice.chronicle.storage.StorageLayout
import com.openlattice.chronicle.storage.StorageResolver
import com.openlattice.chronicle.storage.withTransaction
import com.openlattice.chronicle.study.ComplianceViolation
import com.openlattice.chronicle.study.ParticipantActivity
import com.openlattice.chronicle.study.ParticipantAlert
import com.openlattice.chronicle.study.ParticipantAlertDetail
import com.openlattice.chronicle.study.ParticipantAlertPage
import com.openlattice.chronicle.study.StudySetting
import com.openlattice.chronicle.study.StudySettingType
import com.openlattice.chronicle.study.ViolationReason
import com.openlattice.chronicle.util.PaginationDefaults
import java.sql.Connection
import java.sql.ResultSet
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.UUID

/** The hourly job owns refresh. A dashboard read never starts a scan or sends a notification. */
internal class ParticipantAlerts(private val storage: StorageResolver) {
    fun page(study: UUID, limit: Int, offset: Int): ParticipantAlertPage? =
        storage.getPlatformStorage().connection.use { connection ->
            if (!StorageLayout.isModern(connection)) return null
            val size = PaginationDefaults.clampLimit(limit)
            val start = PaginationDefaults.clampOffset(offset)
            connection.prepareStatement(PAGE).use { statement ->
                statement.setObject(1, study)
                statement.setInt(2, size + 1)
                statement.setInt(3, start)
                statement.executeQuery().use { rows -> readPage(rows, size, start) }
            }
        }

    fun acknowledge(study: UUID, alert: UUID, actor: String): Boolean =
        update(study, alert, "SELECT public.chronicle_acknowledge_alert(?, ?, ?)", actor)

    fun clear(study: UUID, alert: UUID): Boolean =
        update(study, alert, "SELECT public.chronicle_clear_alert(?, ?)", null)

    private fun update(study: UUID, alert: UUID, sql: String, actor: String?): Boolean =
        storage.getPlatformStorage().connection.use { connection ->
            if (!StorageLayout.isModern(connection)) return false
            connection.prepareStatement(sql).use { statement ->
                statement.setObject(1, study)
                statement.setObject(2, alert)
                if (actor != null) statement.setString(3, actor)
                statement.executeQuery().use { rows -> rows.next() && rows.getBoolean(1) }
            }
        }

    fun refresh(
        studies: Map<UUID, Map<StudySettingType, StudySetting>>,
    ): Map<UUID, Map<String, List<ComplianceViolation>>>? =
        storage.getPlatformStorage().connection.use { connection ->
            if (!StorageLayout.isModern(connection)) return null
            val today = LocalDate.now(ZoneOffset.UTC)
            buildMap {
                for ((study, settings) in studies) {
                    val alerts = refreshStudy(connection, study, settings, today)
                    if (alerts.isNotEmpty()) put(study, alerts)
                }
            }
        }

    private fun refreshStudy(
        connection: Connection,
        study: UUID,
        settings: Map<StudySettingType, StudySetting>,
        today: LocalDate,
    ): Map<String, List<ComplianceViolation>> = connection.withTransaction {
        val ledger = CollectionSettingsRepository(connection)
        val latest = ledger.latest(study)
        val revisions = latest?.let { ledger.through(study, it.settingsVersion) }.orEmpty()
        val windows = windows(settings, today, latest) +
            consentWindows(latest, revisions, issuedAt(connection, study))
        connection.prepareStatement("SELECT public.chronicle_refresh_alerts(?, ?::jsonb)").use {
            it.setObject(1, study)
            it.setString(2, ObjectMappers.getJsonMapper().writeValueAsString(windows))
            it.execute()
        }
        val violations = connection.prepareStatement(NOTIFICATIONS).use {
            it.setObject(1, study)
            it.executeQuery().use { rows ->
                buildMap {
                    while (rows.next()) {
                        val violation = when (rows.getString("kind")) {
                            "NOT_ENROLLED" -> ComplianceViolation(ViolationReason.NOT_ENROLLED, "No device is enrolled.")
                            else -> ComplianceViolation(ViolationReason.NO_RECENT_DATA_UPLOADED, "A source has no recent data.")
                        }
                        put(rows.getString("participant_id"), listOf(violation))
                    }
                }
            }
        }
        connection.commit()
        violations
    }

    private fun issuedAt(connection: Connection, study: UUID): Map<Int, Long> =
        connection.prepareStatement(
            "SELECT settings_version, ceil(extract(epoch FROM issued_at))::bigint " +
                "FROM public.data_collection_settings_revisions WHERE study_id = ?",
        ).use { query ->
            query.setObject(1, study)
            query.executeQuery().use { rows ->
                buildMap { while (rows.next()) put(rows.getInt(1), rows.getLong(2)) }
            }
        }

    internal companion object {
        internal fun consentWindows(
            latest: CollectionSettings?,
            revisions: List<CollectionSettings>,
            issued: Map<Int, Long>,
        ): Map<String, Long> {
            if (latest == null || revisions.lastOrNull() != latest) return emptyMap()
            val projection = latest.withConsentEpochs(revisions)
            val contiguous = revisions.zipWithNext().lastOrNull { (before, after) ->
                after.settingsVersion - before.settingsVersion != 1
            }?.second?.settingsVersion ?: revisions.first().settingsVersion
            return buildMap {
                put("settings_version", latest.settingsVersion.toLong())
                put("first_contiguous_version", contiguous.toLong())
                for (source in CollectionSource.entries.filter { it.active }) {
                    val policy = projection.effectiveSettings(source)
                    if (!policy.enabled) continue
                    val current = latest.effectiveSettings(source)
                    val since = revisions.asReversed().takeWhile {
                        it.settingsVersion >= contiguous && it.effectiveSettings(source) == current
                    }.last().settingsVersion
                    val timestamp = issued[since] ?: return emptyMap()
                    put("policy_since_" + source.id, timestamp)
                    put("epoch_" + source.id, policy.consentEpoch.toLong())
                    if (source.consentGated && policy.required) put("required_" + source.id, 1L)
                }
            }
        }

        // Keep the existing SMS recipient and repeat policy. Quality flags are for the dashboard only.
        private const val NOTIFICATIONS = """
            SELECT DISTINCT participant_id, kind FROM public.chronicle_notifiable_alerts WHERE study_id = ?
        """

        // Page participants before expanding their sources so an alert group is never split.
        private const val PAGE = """
            WITH page AS (
                SELECT p.*, EXISTS (
                    SELECT FROM public.participant_alerts a
                    WHERE a.study_id = p.study_id AND a.participant_id = p.participant_id AND a.cleared_at IS NULL
                ) AS has_alerts
                FROM public.participant_activity p WHERE study_id = ?
                ORDER BY has_alerts DESC, participant_id COLLATE "C" LIMIT ? OFFSET ?
            )
            SELECT p.participant_id, p.last_data_at, p.last_contact_at, a.alert_id, a.kind, s.name AS source,
                   a.first_seen_at, a.last_seen_at, a.acknowledged_at,
                   a.details, (
                       SELECT max(CASE a.source_id WHEN 1 THEN st.last_usage_at
                           WHEN 3 THEN st.last_lifecycle_at ELSE st.last_stored_at END)
                       FROM public.streams stream JOIN public.stream_status st USING (stream_id)
                       WHERE (stream.study_id, stream.participant_id) = (p.study_id, p.participant_id)
                           AND stream.source_id = CASE WHEN a.source_id = 3 THEN 1 ELSE a.source_id END
                   ) AS source_last_data
            FROM page p LEFT JOIN public.participant_alerts a
                ON a.study_id = p.study_id AND a.participant_id = p.participant_id AND a.cleared_at IS NULL
            LEFT JOIN public.sources s ON s.source_id = a.source_id
            ORDER BY p.has_alerts DESC, p.participant_id COLLATE "C", a.alert_id
        """

        private fun ResultSet.time(column: String): String? = getObject(column, OffsetDateTime::class.java)?.toInstant()?.toString()

        internal fun readPage(rows: ResultSet, limit: Int, offset: Int): ParticipantAlertPage {
            val participants = mutableListOf<ParticipantActivity>()
            var more = rows.next()
            while (more && participants.size < limit) {
                val id = rows.getString("participant_id")
                val alerts = mutableListOf<ParticipantAlert>()
                participants.add(ParticipantActivity(id, rows.time("last_data_at"), rows.time("last_contact_at"), alerts))
                do {
                    readAlert(rows)?.let(alerts::add)
                    more = rows.next()
                } while (more && rows.getString("participant_id") == id)
            }
            return ParticipantAlertPage(participants, if (more) offset.toLong() + limit else null)
        }

        private fun readAlert(rows: ResultSet): ParticipantAlert? {
            val alert = rows.getObject("alert_id", UUID::class.java) ?: return null
            return ParticipantAlert(
                alert, rows.getString("kind"), rows.getString("source"), checkNotNull(rows.time("first_seen_at")),
                checkNotNull(rows.time("last_seen_at")), rows.time("source_last_data"), rows.time("acknowledged_at"),
                details(rows.getString("details")),
            )
        }

        internal fun details(json: String?): List<ParticipantAlertDetail> {
            val node = json?.let { ObjectMappers.getJsonMapper().readTree(it) } ?: return emptyList()
            return (if (node.isArray) node.toList() else listOf(node)).filter { it.isObject }.map { item ->
                ParticipantAlertDetail(
                    day = item["day"]?.textValue()?.let { LocalDate.parse(it).toString() },
                    observed = item.number("observed"), threshold = item.number("threshold"),
                    since = item.instant("since"), windowSeconds = item.number("window_seconds"),
                    reason = item["reason"]?.textValue()?.takeIf { it in setOf("refused", "dropped", "deleted", "expired") },
                    total = item.number("total"), first = item.instant("first"), last = item.instant("last"),
                    occurrenceCount = item.number("occurrence_count"),
                )
            }
        }

        private fun JsonNode.number(key: String): String? = get(key)?.takeIf { it.isNumber }?.asText()
        private fun JsonNode.instant(key: String): String? =
            get(key)?.textValue()?.let { OffsetDateTime.parse(it).toInstant().toString() }

        private val researchStreams = CollectionSource.entries.filter { source ->
            source.active && source.table != null && source.privacyClass !in setOf(
                CollectionPrivacyClass.OPERATIONAL_DIAGNOSTICS, CollectionPrivacyClass.DEVICE_CAPABILITY,
            ) && source !in setOf<CollectionSource>(
                AndroidCollectionSource.USAGE_EVENTS_ACTIVITY_CLASS, AndroidCollectionSource.USER_IDENTIFICATION,
            )
        }

        // Match Android SensorTypeMapping. Persistent triggers have no scheduled burst quota.
        private val continuous = setOf(
            AndroidSensorType.accelerometer, AndroidSensorType.gyroscope, AndroidSensorType.magnetometer,
            AndroidSensorType.gravity, AndroidSensorType.linearAcceleration, AndroidSensorType.rotationVector,
        )

        private fun cadenceSeconds(source: CollectionSource, setting: SourceSetting): Long? = when (setting) {
            is AndroidSourceSetting -> setting.collectionCadence?.intervalSeconds
                ?: setting.sensorPolicy?.takeIf { (source as? AndroidCollectionSource)?.sensorType in continuous }
                    ?.dutyCyclePeriodSeconds?.toLong()
            is IosSourceSetting -> setting.pedometerPolicy?.binSeconds?.toLong()
                ?: setting.soundClassificationPolicy?.periodSeconds?.toLong()
        }

        // An Android cadence can occupy a whole Long. A deadline beyond any PostgreSQL
        // timestamp must never abort the hourly scan for other sources or other studies.
        private fun gapSeconds(factor: Long, cadence: Long): Long =
            if (cadence > Long.MAX_VALUE / factor) Long.MAX_VALUE else factor * cadence

        internal fun windows(
            settings: Map<StudySettingType, StudySetting>,
            today: LocalDate,
            collection: CollectionSettings? = settings[StudySettingType.DataCollection] as? CollectionSettings,
        ): Map<String, Long> {
            val policy = settings.getValue(StudySettingType.Notifications) as StudyNotificationSettings
            val duration = policy.noDataUploaded
            // Subtract calendar months as the study policy does, including end-of-month clamping.
            val start = today.minusMonths(duration.years * 12L + duration.months).minusDays(duration.days.toLong())
            val seconds = ChronoUnit.DAYS.between(start, today) * 86_400L
            val factor = policy.gapFactor.toLong()
            return buildMap {
                put("NOT_ENROLLED", seconds)
                put("gap_factor", factor)
                put("volume_percent", policy.lowVolumePercent.toLong())
                put("clock_skew_seconds", policy.clockSkewSeconds.toLong())
                for (source in researchStreams) {
                    val setting = collection?.effectiveSettings(source) ?: continue
                    if (!setting.enabled) continue
                    val cadence = cadenceSeconds(source, setting)
                    // Event-driven sources have no daily quota. Allow at least the normal polling interval.
                    val interval = cadence ?: CollectionCadence.DEFAULT_COLLECTION.intervalSeconds
                    put(source.id, maxOf(seconds, gapSeconds(factor, interval)))
                    if (cadence != null) {
                        put("cadence_" + source.id, cadence)
                        if (cadence <= 86_400L) put("expected_" + source.id, 86_400L / cadence)
                    }
                }
            }
        }
    }
}
