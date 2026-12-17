package com.openlattice.chronicle.services.studies

import com.fasterxml.jackson.databind.DeserializationFeature
import com.geekbeast.mappers.mappers.ObjectMappers
import com.openlattice.chronicle.collection.CollectionAcknowledgmentEntry
import com.openlattice.chronicle.collection.CollectionSettings
import com.openlattice.chronicle.configuration.JacksonSecurityConfig
import com.openlattice.chronicle.study.StudyParticipantPolicy
import com.openlattice.chronicle.study.StudyWithdrawalSetting
import com.openlattice.chronicle.study.WithdrawalMode
import java.io.IOException
import java.security.MessageDigest
import java.sql.Connection
import java.util.HexFormat

/**
 * Private receipt evidence. Retain [content] verbatim, including the study's disclosure and both platform sections.
 * Rebuilding it from a device projection loses the original revision and its module configuration.
 */
internal class PublishedCollectionRevision(val content: String) {
    companion object {
        private val mapper = JacksonSecurityConfig.hardenObjectMapper(ObjectMappers.getJsonMapper().copy())
        private val reader = mapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)

        /** Within the acknowledgment transaction, ParticipantPolicy and Withdrawal are locked for this enrollment. */
        fun load(connection: Connection, entry: CollectionAcknowledgmentEntry): PublishedCollectionRevision =
            connection.prepareStatement("""
                SELECT jsonb_build_object(
                    'studyId', r.study_id, 'settingsVersion', r.settings_version,
                    'issuedAtMicros', (extract(epoch FROM r.issued_at) * 1000000)::bigint,
                    'setting', r.setting, 'studyModules', r.study_modules,
                    'participantPolicy', s.settings -> 'ParticipantPolicy',
                    'withdrawalMode', CASE WHEN s.settings -> 'Withdrawal' IS NULL THEN ?::text
                                           ELSE s.settings #>> '{Withdrawal,mode}' END
                )::text
                FROM public.data_collection_settings_revisions r
                JOIN public.studies s USING (study_id)
                WHERE r.study_id = ? AND r.settings_version = ?
                FOR SHARE OF s
            """.trimIndent()).use { statement ->
                statement.setString(1, StudyWithdrawalSetting().mode.name)
                statement.setObject(2, entry.studyId)
                statement.setInt(3, requireNotNull(entry.settingsVersion))
                statement.executeQuery().use { rows ->
                    require(rows.next()) { "The cited collection revision is unavailable" }
                    PublishedCollectionRevision(rows.getString(1))
                }
            }
    }

    /** V1 hashes the exact UTF-8 JSON emitted by PG19, prefixed by the domain and one zero byte. */
    fun digestFor(entry: CollectionAcknowledgmentEntry): String = try {
        val revision = requireNotNull(reader.readTree(content))
        require(revision.isObject && revision.size() == 7)
        require(revision.path("studyId").textValue() == entry.studyId.toString())
        val version = revision.path("settingsVersion")
        require(version.isInt && version.intValue() == entry.settingsVersion)
        val issued = revision.path("issuedAtMicros")
        require(issued.isIntegralNumber && issued.canConvertToLong())
        require(revision.path("studyModules").isObject)
        val setting = revision.path("setting")
        require(setting.path("settingsVersion") == version)
        mapper.treeToValue(setting, CollectionSettings::class.java).requireWritable()
        require(WithdrawalMode.entries.any { it.name == revision.path("withdrawalMode").textValue() })
        val policy = revision.path("participantPolicy")
        require(policy.isObject)
        require(mapper.treeToValue(policy, StudyParticipantPolicy::class.java).validate().version == entry.disclosureVersion)

        val digest = MessageDigest.getInstance("SHA-256")
        digest.update("chronicle/collection-revision/v1\u0000".toByteArray())
        HexFormat.of().formatHex(digest.digest(content.encodeToByteArray(throwOnInvalidSequence = true)))
    } catch (_: IOException) {
        throw IllegalArgumentException("Invalid collection revision content")
    }
}
