package com.openlattice.chronicle.storage

import com.fasterxml.jackson.module.kotlin.readValue
import com.geekbeast.mappers.mappers.ObjectMappers
import com.openlattice.chronicle.collection.CollectionPlatform
import com.openlattice.chronicle.collection.CollectionSource
import com.openlattice.chronicle.collection.CollectionSettings
import com.openlattice.chronicle.collection.IssuedCollectionDecision
import com.openlattice.chronicle.collection.IssuedCollectionDecisionState
import com.openlattice.chronicle.storage.PostgresColumns.Companion.SETTINGS_VERSION
import com.openlattice.chronicle.storage.PostgresColumns.Companion.ACKNOWLEDGED_MODULES
import com.openlattice.chronicle.storage.PostgresColumns.Companion.DECLINED_MODULES
import com.openlattice.chronicle.storage.PostgresColumns.Companion.UNAVAILABLE_MODULES
import com.openlattice.chronicle.storage.PostgresColumns.Companion.DECISION_SEQ
import com.openlattice.chronicle.storage.PostgresColumns.Companion.COLLECTION_PLATFORM
import java.sql.Connection
import java.util.UUID

/** One source's decision from one acknowledgment, ordered by the phone's decision sequence. */
internal data class RecordedCollectionDecision(
    val source: CollectionSource,
    val decision: IssuedCollectionDecision,
    val seq: Long,
)

/**
 * One device's decisions in the phone's decision order, and the platform they were taken on: every acknowledgment of
 * one enrollment key names sources of the key's device platform only, so [platform] is the platform consent and halt
 * rules judge this device by. Null when the device has recorded no decision.
 */
internal data class CollectionDecisionHistory(
    val platform: CollectionPlatform?,
    val decisions: List<RecordedCollectionDecision>,
    /** Exact acknowledgments, including those that name no sources. */
    val acknowledgedVersions: Map<Long, Int>,
) {
    val acknowledgedSequences: Set<Long> get() = acknowledgedVersions.keys

    /** The platforms whose required sources can halt this device: its own, once it has decided anything. */
    val platforms: Set<CollectionPlatform> get() = setOfNotNull(platform)

    fun isEmpty(): Boolean = decisions.isEmpty()

    private val latest = acknowledgedSequences.maxOrNull() ?: 0L

    private fun lastGap(seq: Long?): Long {
        if (latest == acknowledgedSequences.size.toLong()) return 0L
        var missing = seq ?: latest
        while (missing > 0 && missing in acknowledgedSequences) missing--
        return missing
    }

    /** A rejected acknowledgment can leave a permanent gap. Only explicit choices after it are reliable. */
    fun hasUnresolvedGap(settings: CollectionSettings, seq: Long? = null, sources: Set<CollectionSource> = emptySet()): Boolean {
        val device = platform ?: return false
        val missing = lastGap(seq)
        if (missing == 0L) return false
        val resolved = decisions.filter { it.seq > missing && (seq == null || it.seq <= seq) }.mapTo(mutableSetOf()) { it.source }
        return settings.effectiveSources(device).any { (source, policy) ->
            source.consentGated && policy.enabled && (policy.required || source in sources) && source !in resolved
        }
    }

    /** Keep prior declines, but never display or apply an acceptance across a missing decision. */
    fun current(seq: Long? = null): Map<CollectionSource, IssuedCollectionDecision> {
        val gap = lastGap(seq)
        if (gap == 0L) return decisions.filter { seq == null || it.seq <= seq }.associate { it.source to it.decision }
        return decisions.filter { seq == null || it.seq <= seq }.associateBy { it.source }
            .filterValues { it.seq > gap || it.decision.state == IssuedCollectionDecisionState.DECLINED }
            .mapValues { it.value.decision }
    }
}

/**
 * One evidence reader for upload authorization, reminders and participant form admission. A device's decisions come
 * from its live key in the phone's decision order; with no device, the participant's newest live key decides.
 */
internal class CollectionDecisionRepository(private val connection: Connection) {
    companion object {
        val SQL = """
            SELECT acknowledgment.acknowledged_modules, acknowledgment.declined_modules,
                   acknowledgment.unavailable_modules, acknowledgment.settings_version, acknowledgment.decision_seq,
                   acknowledgment.platform
            FROM participant_collection_acknowledgment AS acknowledgment
            JOIN api_keys AS mobile_key ON mobile_key.key_id = acknowledgment.evidence_api_key_id
            WHERE mobile_key.study_id = ? AND mobile_key.participant_id = ?
              AND mobile_key.revoked = false AND mobile_key.expires_at > now()
              AND mobile_key.random_device_id = COALESCE(?::uuid, (
                  SELECT newest.random_device_id FROM api_keys AS newest
                  WHERE newest.study_id = mobile_key.study_id AND newest.participant_id = mobile_key.participant_id
                    AND newest.revoked = false AND newest.expires_at > now()
                  ORDER BY newest.created_at DESC, newest.key_id DESC LIMIT 1))
            ORDER BY acknowledgment.decision_seq, acknowledgment.recorded_at, acknowledgment.id
        """.trimIndent()
    }

    fun history(studyId: UUID, participantId: String, device: UUID? = null): CollectionDecisionHistory {
        var platform: CollectionPlatform? = null
        val acknowledgedVersions = mutableMapOf<Long, Int>()
        val decisions = connection.prepareCredentialStatement(SQL).use { statement ->
            statement.setObject(1, studyId)
            statement.setString(2, participantId)
            statement.setObject(3, device)
            statement.executeQuery().use { rows -> buildList {
                while (rows.next()) {
                    val version = rows.getInt(SETTINGS_VERSION.name)
                    if (rows.wasNull()) continue
                    val rowPlatform = CollectionPlatform.valueOf(rows.getString(COLLECTION_PLATFORM.name))
                    check(platform == null || platform == rowPlatform) {
                        "One enrollment key recorded collection decisions for two platforms"
                    }
                    platform = rowPlatform
                    val accepted = decodeCollectionSources(rows.getString(ACKNOWLEDGED_MODULES.name), rowPlatform)
                    val declined = decodeCollectionSources(rows.getString(DECLINED_MODULES.name), rowPlatform)
                    val unavailable = decodeCollectionSources(rows.getString(UNAVAILABLE_MODULES.name), rowPlatform)
                    require((accepted + declined + unavailable).size == accepted.size + declined.size + unavailable.size) {
                        "Collection acknowledgment contains contradictory source decisions"
                    }
                    val seq = rows.getLong(DECISION_SEQ.name)
                    if (!rows.wasNull()) check(acknowledgedVersions.put(seq, version) == null) { "Duplicate decision sequence" }
                    val decisions = accepted.associateWith { IssuedCollectionDecisionState.ACCEPTED } +
                        declined.associateWith { IssuedCollectionDecisionState.DECLINED } +
                        unavailable.associateWith { IssuedCollectionDecisionState.UNAVAILABLE }
                    decisions.forEach { (source, state) ->
                        add(RecordedCollectionDecision(source, IssuedCollectionDecision(state, version), seq))
                    }
                }
            } }
        }
        return CollectionDecisionHistory(platform, decisions, acknowledgedVersions)
    }
}

/**
 * Source ids stored in a receipt or acknowledgment column, all of [platform] when given. A stored id that no source
 * carries, or one of another platform, means the stored evidence is corrupt: the read fails rather than guessing.
 */
internal fun decodeCollectionSources(json: String?, platform: CollectionPlatform? = null): Set<CollectionSource> =
    ObjectMappers.getJsonMapper().readValue<List<String>>(json ?: "[]").mapTo(linkedSetOf()) { id ->
        val source = requireNotNull(CollectionSource.fromIdOrNull(id)) { "Unknown collection source in stored evidence" }
        require(platform == null || source.platform == platform) { "Stored evidence names a source of another platform" }
        source
    }

/** The stored form of a source set: sorted ids. */
internal fun encodeCollectionSources(sources: Set<CollectionSource>): String =
    ObjectMappers.getJsonMapper().writeValueAsString(sources.map { it.id }.sorted())
