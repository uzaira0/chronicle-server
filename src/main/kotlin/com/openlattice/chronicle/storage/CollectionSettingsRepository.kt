package com.openlattice.chronicle.storage

import com.fasterxml.jackson.module.kotlin.readValue
import com.geekbeast.mappers.mappers.ObjectMappers
import com.openlattice.chronicle.collection.CollectionSettings
import com.openlattice.chronicle.collection.withConsentEpochs
import com.openlattice.chronicle.collection.collectionSettingsForFeatures
import com.openlattice.chronicle.services.studies.StudyDeletionGuard
import com.openlattice.chronicle.study.StudySettings
import com.openlattice.chronicle.study.StudySettingType
import com.openlattice.chronicle.util.LogSanitizer
import org.slf4j.LoggerFactory
import java.sql.Connection
import java.sql.ResultSet
import java.util.UUID

/** Public collection configuration and its exact study settings revision, read from one row. */
internal data class DeviceCollectionSettingsSnapshot(
    val setting: CollectionSettings,
    val revision: Long,
    /** The study's SilenceForm length, sent to phones with their platform's projection. */
    val silentAfterHours: Int? = null,
    /** The study's Original Chronicle switch (CollectionMode), sent to phones with their platform's projection. */
    val originalChronicle: Boolean = false,
)

/**
 * Revision evidence retains choices and features; every policy consumer receives the same read projection. The ledger
 * keeps revisions issued before per-platform sources in their stored shape; V11's
 * `chronicle_collection_settings_v3` reads each such row as the per-platform setting the migration gave the study.
 */
internal class CollectionSettingsRepository(private val connection: Connection) {
    private companion object {
        private val logger = LoggerFactory.getLogger(CollectionSettingsRepository::class.java)

        /** A ledger row in the per-platform shape, whatever shape it was issued in. */
        private const val LEDGER_SETTING = "public.chronicle_collection_settings_v3(setting) AS setting"
    }

    fun latest(studyId: UUID): CollectionSettings? =
        effectiveSettings(studyId)?.get(StudySettingType.DataCollection) as? CollectionSettings

    fun effectiveSettings(studyId: UUID): StudySettings? = connection.prepareStatement(
        "SELECT settings, modules FROM studies WHERE study_id = ?" + if (connection.isReadOnly) "" else " FOR SHARE",
    ).use { statement ->
        statement.setObject(1, studyId)
        statement.executeQuery().use { rows ->
            if (!rows.next()) return@use null
            val settings = readStudySettings(rows) ?: return@use null
            collectionSettingsForFeatures(settings, featureKeys(rows.getString("modules")))
        }
    }

    /** A ledger that lags the current projection forces re-consent for the diverged sources instead of failing every phone. */
    fun forDevice(studyId: UUID): CollectionSettings? = latest(studyId)?.let { current -> consentProjection(studyId, current) }

    /** This public projection never returns a full study or bypasses its durable erasure boundary. */
    fun forDeviceSnapshot(studyId: UUID): DeviceCollectionSettingsSnapshot? = connection.prepareStatement(
        """
        SELECT settings, modules, settings_revision FROM studies
        WHERE study_id = ? AND NOT ${StudyDeletionGuard.blockedStudySql("studies.study_id")}
        """.trimIndent() + if (connection.isReadOnly) "" else " FOR SHARE",
    ).use { statement ->
        statement.setObject(1, studyId)
        statement.executeQuery().use { rows ->
            if (!rows.next()) return@use null
            val settings = readStudySettings(rows) ?: StudySettings(emptyMap())
            val storedCollection = settings[StudySettingType.DataCollection] as? CollectionSettings
            val effective = collectionSettingsForFeatures(
                StudySettings(settings + (StudySettingType.DataCollection to settings.collection())),
                featureKeys(rows.getString("modules")),
            ).collection()
            val revision = rows.getLong("settings_revision")
            val setting = if (storedCollection == null) effective else consentProjection(studyId, effective)
            DeviceCollectionSettingsSnapshot(setting, revision, settings.silenceForm().silentAfterHours, settings.originalChronicle())
        }
    }

    private fun readStudySettings(rows: ResultSet): StudySettings? = rows.getString("settings")?.let {
        ObjectMappers.getJsonMapper().readValue<StudySettings>(it)
    }

    private fun consentProjection(studyId: UUID, current: CollectionSettings): CollectionSettings {
        val revisions = through(studyId, current.settingsVersion)
        if (revisions.lastOrNull() != current) logger.warn("Settings ledger of {} lags its current collection settings",
            LogSanitizer.stableFingerprint(studyId.toString(), prefix = "study"))
        return current.withConsentEpochs(revisions)
    }

    fun through(studyId: UUID, latestVersion: Int): List<CollectionSettings> = connection.prepareStatement(
        "SELECT $LEDGER_SETTING, study_modules FROM data_collection_settings_revisions " +
            "WHERE study_id = ? AND settings_version <= ? ORDER BY settings_version",
    ).use { statement ->
        statement.setObject(1, studyId)
        statement.setInt(2, latestVersion)
        statement.executeQuery().use { rows -> buildList { while (rows.next()) add(effectiveRevision(rows)) } }
    }

    fun issued(studyId: UUID, version: Int): CollectionSettings = connection.prepareStatement(
        "SELECT $LEDGER_SETTING, study_modules FROM data_collection_settings_revisions " +
            "WHERE study_id = ? AND settings_version = ?",
    ).use { statement ->
        statement.setObject(1, studyId)
        statement.setInt(2, version)
        statement.executeQuery().use { rows ->
            require(rows.next()) { "settingsVersion was not issued by the immutable server ledger" }
            val issued = effectiveRevision(rows)
            require(issued.settingsVersion == version) { "Immutable settings ledger revision does not match settingsVersion" }
            require(!rows.next()) { "settingsVersion has ambiguous immutable server evidence" }
            issued
        }
    }

    private fun effectiveRevision(rows: ResultSet): CollectionSettings {
        val setting = ObjectMappers.getJsonMapper().readValue<CollectionSettings>(rows.getString("setting"))
        return collectionSettingsForFeatures(
            StudySettings(mapOf(StudySettingType.DataCollection to setting)), featureKeys(rows.getString("study_modules")),
        ).collection()
    }

    private fun featureKeys(json: String?): Set<String> =
        ObjectMappers.getJsonMapper().readTree(json ?: "{}").fieldNames().asSequence().toSet()
}
