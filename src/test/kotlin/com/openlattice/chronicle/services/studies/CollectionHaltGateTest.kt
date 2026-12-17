package com.openlattice.chronicle.services.studies

import com.geekbeast.mappers.mappers.ObjectMappers
import com.openlattice.chronicle.collection.IosCollectionSection
import com.openlattice.chronicle.collection.IosCollectionSource
import com.openlattice.chronicle.collection.IosSourceSetting
import com.openlattice.chronicle.collection.AndroidCollectionSection
import com.openlattice.chronicle.collection.CollectionSettings
import com.openlattice.chronicle.collection.AndroidSourceSetting
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.collection.CollectionCadence
import com.openlattice.chronicle.services.upload.BurstEntry
import com.openlattice.chronicle.services.upload.DiscardedBurst
import com.openlattice.chronicle.services.upload.burstReceipt
import com.openlattice.chronicle.storage.RecordedCollectionDecision
import com.openlattice.chronicle.storage.CollectionDecisionHistory
import com.openlattice.chronicle.collection.CollectionPlatform
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import java.util.UUID
import org.junit.Test

class CollectionHaltGateTest {
    private val moduleId = AndroidCollectionSource.BATTERY

    private companion object {
        val ANDROID = setOf(CollectionPlatform.android)
    }

    /** Each source's decision in force at [seq], read by the repository's own history type. */
    private fun List<RecordedCollectionDecision>.current(seq: Long? = null) =
        CollectionDecisionHistory(CollectionPlatform.android, this, emptyMap()).current(seq)

    @Test
    fun `uploaded optional module must be enabled and accepted at its current policy`() {
        val settings = setting(version = 1, enabled = true, required = false)
        listOf(emptyMap(), mapOf(moduleId to declined(version = 1))).forEach { decisions ->
            assertTrue(collectionIsHalted(settings, listOf(settings), ANDROID, decisions, setOf(moduleId)))
        }
        assertFalse(collectionIsHalted(settings, listOf(settings), ANDROID, mapOf(moduleId to accepted(version = 1)), setOf(moduleId)))
        val disabled = setting(version = 2, enabled = false, required = false)
        assertTrue(collectionIsHalted(disabled, listOf(settings, disabled), ANDROID, mapOf(moduleId to accepted(version = 1)), setOf(moduleId)))
    }

    @Test
    fun `currently required module with no decision leaves accepted siblings collecting`() {
        assertFalse(
            collectionIsHalted(
                latestSettings = setting(version = 2, enabled = true, required = true),
                issuedRevisions = listOf(
                    setting(version = 1, enabled = true, required = false),
                    setting(version = 2, enabled = true, required = true),
                ),
                platforms = ANDROID,
                decisions = emptyMap(),
            ),
        )
    }

    @Test
    fun `newly required module preserves an acceptance from its optional revision`() {
        assertFalse(
            collectionIsHalted(
                latestSettings = setting(version = 2, enabled = true, required = true),
                issuedRevisions = listOf(
                    setting(version = 1, enabled = true, required = false),
                    setting(version = 2, enabled = true, required = true),
                ),
                platforms = ANDROID,
                decisions = mapOf(moduleId to accepted(version = 1)),
            ),
        )
    }

    @Test
    fun `acceptance at the newly required revision lifts the halt`() {
        assertFalse(
            collectionIsHalted(
                latestSettings = setting(version = 2, enabled = true, required = true),
                issuedRevisions = listOf(
                    setting(version = 1, enabled = true, required = false),
                    setting(version = 2, enabled = true, required = true),
                ),
                platforms = ANDROID,
                decisions = mapOf(moduleId to accepted(version = 2)),
            ),
        )
    }

    @Test
    fun `current decline of a required module halts every upload`() {
        assertTrue(
            collectionIsHalted(
                latestSettings = setting(version = 2, enabled = true, required = true),
                issuedRevisions = listOf(
                    setting(version = 1, enabled = true, required = true),
                    setting(version = 2, enabled = true, required = true),
                ),
                platforms = ANDROID,
                decisions = mapOf(moduleId to declined(version = 2)),
            ),
        )
    }

    @Test
    fun `disable then reenable requires a new acceptance even when final policy matches`() {
        assertTrue(
            collectionIsHalted(
                latestSettings = setting(version = 3, enabled = true, required = true),
                issuedRevisions = listOf(
                    setting(version = 1, enabled = true, required = true),
                    setting(version = 2, enabled = false, required = false),
                    setting(version = 3, enabled = true, required = true),
                ),
                platforms = ANDROID,
                decisions = mapOf(moduleId to accepted(version = 1)),
                uploadSources = setOf(moduleId),
            ),
        )
    }

    @Test
    fun `acceptance after reenable lifts the halt`() {
        assertFalse(
            collectionIsHalted(
                latestSettings = setting(version = 3, enabled = true, required = true),
                issuedRevisions = listOf(
                    setting(version = 1, enabled = true, required = true),
                    setting(version = 2, enabled = false, required = false),
                    setting(version = 3, enabled = true, required = true),
                ),
                platforms = ANDROID,
                decisions = mapOf(moduleId to accepted(version = 3)),
            ),
        )
    }

    @Test
    fun `continuous required acceptance survives unrelated collection revisions`() {
        assertFalse(
            collectionIsHalted(
                latestSettings = setting(
                    version = 3,
                    enabled = true,
                    required = true,
                    unrelatedEnabled = false,
                ),
                issuedRevisions = listOf(
                    setting(version = 1, enabled = true, required = true, unrelatedEnabled = false),
                    setting(version = 2, enabled = true, required = true, unrelatedEnabled = true),
                    setting(version = 3, enabled = true, required = true, unrelatedEnabled = false),
                ),
                platforms = ANDROID,
                decisions = mapOf(moduleId to accepted(version = 1)),
            ),
        )
    }

    @Test
    fun `required module cadence edit keeps its acceptance`() {
        assertFalse(
            collectionIsHalted(
                latestSettings = setting(
                    version = 2,
                    enabled = true,
                    required = true,
                    collectionIntervalSeconds = 60,
                ),
                issuedRevisions = listOf(
                    setting(
                        version = 1,
                        enabled = true,
                        required = true,
                        collectionIntervalSeconds = 900,
                    ),
                    setting(
                        version = 2,
                        enabled = true,
                        required = true,
                        collectionIntervalSeconds = 60,
                    ),
                ),
                platforms = ANDROID,
                decisions = mapOf(moduleId to accepted(version = 1)),
                uploadSources = setOf(moduleId),
            ),
        )
    }

    @Test
    fun `required decline survives every settings edit until accepted or disabled`() {
        val declinedAt = setting(version = 1, enabled = true, required = true)
        for (edit in listOf(
            setting(version = 2, enabled = true, required = true, collectionIntervalSeconds = 60),
            setting(version = 2, enabled = true, required = true, unrelatedEnabled = true),
            setting(version = 2, enabled = true, required = true, unrelatedEnabled = false),
        )) {
            assertTrue("$edit", collectionIsHalted(edit, listOf(declinedAt, edit), ANDROID, mapOf(moduleId to declined(version = 1))))
            assertFalse("$edit", collectionIsHalted(edit, listOf(declinedAt, edit), ANDROID, mapOf(moduleId to accepted(version = 2))))
        }
        val disabled = setting(version = 2, enabled = false, required = false)
        assertFalse(collectionIsHalted(disabled, listOf(declinedAt, disabled), ANDROID, mapOf(moduleId to declined(version = 1))))
    }

    @Test
    fun `unavailable required sensor is an explicit valid exemption`() {
        val sensor = AndroidCollectionSource.SENSOR_ACCELEROMETER
        val current = setting(
            version = 2,
            moduleId = sensor,
            enabled = true,
            required = true,
        )
        assertFalse(
            collectionIsHalted(
                latestSettings = current,
                issuedRevisions = listOf(
                    setting(version = 1, moduleId = sensor, enabled = true, required = true),
                    current,
                ),
                platforms = ANDROID,
                decisions = mapOf(sensor to unavailable(version = 1)),
            ),
        )
    }

    @Test
    fun `unavailable non sensor cannot exempt a required module`() {
        assertTrue(
            collectionIsHalted(
                latestSettings = setting(version = 1, enabled = true, required = true),
                issuedRevisions = listOf(setting(version = 1, enabled = true, required = true)),
                platforms = ANDROID,
                decisions = mapOf(moduleId to unavailable(version = 1)),
                uploadSources = setOf(moduleId),
            ),
        )
    }

    @Test
    fun `missing authoritative revision in an older decision suffix fails closed`() {
        assertTrue(
            collectionIsHalted(
                latestSettings = setting(version = 3, enabled = true, required = true),
                issuedRevisions = listOf(
                    setting(version = 1, enabled = true, required = true),
                    setting(version = 3, enabled = true, required = true),
                ),
                platforms = ANDROID,
                decisions = mapOf(moduleId to accepted(version = 1)),
                uploadSources = setOf(moduleId),
            ),
        )
    }

    @Test
    fun `exact current acceptance safely dominates omitted older migration history`() {
        assertFalse(
            collectionIsHalted(
                latestSettings = setting(version = 3, enabled = true, required = true),
                issuedRevisions = listOf(setting(version = 3, enabled = true, required = true)),
                platforms = ANDROID,
                decisions = mapOf(moduleId to accepted(version = 3)),
            ),
        )
    }

    @Test
    fun `missing current authoritative revision fails closed even with a current decision`() {
        assertTrue(
            collectionIsHalted(
                latestSettings = setting(version = 3, enabled = true, required = true),
                issuedRevisions = listOf(setting(version = 2, enabled = true, required = true)),
                platforms = ANDROID,
                decisions = mapOf(moduleId to accepted(version = 3)),
                uploadSources = setOf(moduleId),
            ),
        )
    }

    @Test
    fun `optional or disabled current modules do not halt without a decision`() {
        listOf(
            setting(version = 1, enabled = true, required = false),
            setting(version = 1, enabled = false, required = true),
        ).forEach { current ->
            assertFalse(collectionIsHalted(current, listOf(current), ANDROID, emptyMap()))
        }
    }

    @Test
    fun `rows captured while a module was enabled upload after it is disabled and none are held`() {
        val enabled = setting(version = 1, enabled = true, required = false)
        val disabled = setting(version = 2, enabled = false, required = false)
        val history = listOf(RecordedCollectionDecision(moduleId, accepted(1), seq = 1))
        val beforeDisable = collectionUploadAuthorization(enabled, listOf(enabled, disabled), ANDROID, history.current(1), setOf(moduleId))
        val afterDisable = collectionUploadAuthorization(disabled, listOf(enabled, disabled), ANDROID, history.current(1), setOf(moduleId))
        assertEquals(setOf(moduleId), beforeDisable.acceptedSources)
        assertEquals(setOf(moduleId), afterDisable.discardedSources)
        assertTrue(afterDisable.acceptedSources.isEmpty())
    }

    @Test
    fun `a cadence edit keeps rows on both sides of it accepted`() {
        val old = setting(version = 1, enabled = true, required = false)
        val edited = setting(version = 2, enabled = true, required = false, collectionIntervalSeconds = 300)
        val history = listOf(RecordedCollectionDecision(moduleId, accepted(1), seq = 1))
        listOf(old, edited).forEach { captured ->
            assertEquals(setOf(moduleId),
                collectionUploadAuthorization(captured, listOf(old, edited), ANDROID, history.current(1), setOf(moduleId)).acceptedSources)
        }
    }

    @Test
    fun `decline and reaccept at one version judge each row by the decision in force at its sequence`() {
        val settings = setting(version = 1, enabled = true, required = false)
        val history = listOf(
            RecordedCollectionDecision(moduleId, accepted(1), seq = 1),
            RecordedCollectionDecision(moduleId, declined(1), seq = 2),
            RecordedCollectionDecision(moduleId, accepted(1), seq = 3),
        )
        val accepted = (1L..3L).map { seq ->
            collectionUploadAuthorization(settings, listOf(settings), ANDROID, history.current(seq), setOf(moduleId)).acceptedSources
        }
        assertEquals(listOf(setOf(moduleId), emptySet(), setOf(moduleId)), accepted)
    }

    @Test
    fun `never consented disabled fields are discarded and consented usage is accepted`() {
        val usage = AndroidCollectionSource.USAGE_EVENTS
        val fields = setOf(AndroidCollectionSource.USAGE_EVENTS_ACTIVITY_CLASS, AndroidCollectionSource.USER_IDENTIFICATION)
        val lifecycle = AndroidCollectionSource.DEVICE_LIFECYCLE
        val settings = CollectionSettings(android = AndroidCollectionSection(mapOf(usage to AndroidSourceSetting(enabled = true),
            lifecycle to AndroidSourceSetting(enabled = false)) +
            fields.associateWith { AndroidSourceSetting(enabled = false) }), ios = IosCollectionSection(), settingsVersion = 1)
        val history = listOf(RecordedCollectionDecision(usage, accepted(1), seq = 1))
        val authorization = collectionUploadAuthorization(settings, listOf(settings), ANDROID, history.current(), fields + usage + lifecycle)
        assertEquals(setOf(usage), authorization.acceptedSources)
        assertEquals(fields + lifecycle, authorization.discardedSources)
    }

    @Test
    fun `a required decline in force at capture discards every module of the batch`() {
        val settings = CollectionSettings(android = AndroidCollectionSection(mapOf(
            moduleId to AndroidSourceSetting(enabled = true, required = true),
            AndroidCollectionSource.USAGE_EVENTS to AndroidSourceSetting(enabled = true))), ios = IosCollectionSection(), settingsVersion = 1)
        val history = listOf(
            RecordedCollectionDecision(moduleId, accepted(1), seq = 1),
            RecordedCollectionDecision(AndroidCollectionSource.USAGE_EVENTS, accepted(1), seq = 1),
            RecordedCollectionDecision(moduleId, declined(1), seq = 2),
        )
        val modules = setOf(moduleId, AndroidCollectionSource.USAGE_EVENTS)
        assertEquals(modules, collectionUploadAuthorization(settings, listOf(settings), ANDROID, history.current(1), modules).acceptedSources)
        assertEquals(modules, collectionUploadAuthorization(settings, listOf(settings), ANDROID, history.current(2), modules).discardedSources)
    }

    @Test
    fun `fresh discard requires an explicit optional decline under the cited capture evidence`() {
        val settings = setting(1, enabled = true, required = false)
        val request = CollectionUploadRequest(UUID.randomUUID(), "participant", UUID.randomUUID(), 1, 1L, UUID.randomUUID())
        val history = CollectionDecisionHistory(CollectionPlatform.android,
            listOf(RecordedCollectionDecision(moduleId, declined(1), 1L),
                RecordedCollectionDecision(moduleId, accepted(1), 2L)), mapOf(1L to 1, 2L to 1))
        val denied = collectionUploadAuthorization(settings, listOf(settings), ANDROID, history.current(1L), setOf(moduleId))
        val id = UUID.randomUUID()
        val proof = denied.proveDiscards(request, settings, listOf(settings), history)
        val row = proof.receipt(emptySet(), setOf(id)).discarded.single()
        assertEquals(id, row.id)
        assertEquals("NOT_CONSENTED", row.reason)
        assertTrue(denied.receipt(emptySet(), setOf(id)).discarded.isEmpty())
        listOf(request.copy(apiKeyId = null), request.copy(settingsVersion = null), request.copy(settingsVersion = 2),
            request.copy(decisionSeq = null), request.copy(decisionSeq = 2L), request.copy(decisionSeq = 3L)).forEach {
            assertThrows(CollectionDecisionPendingException::class.java) { denied.proveDiscards(it, settings, listOf(settings), history) }
        }
        listOf(history.copy(decisions = emptyList()), history.copy(platform = CollectionPlatform.ios),
            history.copy(acknowledgedVersions = mapOf(1L to 2)),
            history.copy(decisions = listOf(RecordedCollectionDecision(moduleId, unavailable(1), 1L)))).forEach {
            assertThrows(CollectionDecisionPendingException::class.java) { denied.proveDiscards(request, settings, listOf(settings), it) }
        }
        val disabled = setting(2, enabled = false, required = false)
        val reenabled = setting(3, enabled = true, required = false)
        val carried = history.copy(decisions = history.decisions.take(1), acknowledgedVersions = mapOf(1L to 1, 2L to 3))
        val later = request.copy(settingsVersion = 3, decisionSeq = 2L)
        for (ledger in listOf(listOf(settings, disabled, reenabled), listOf(settings, reenabled))) {
            assertThrows(CollectionDecisionPendingException::class.java) { denied.proveDiscards(later, reenabled, ledger, carried) }
        }
        val required = setting(1, enabled = true, required = true)
        assertThrows(CollectionDecisionPendingException::class.java) { denied.proveDiscards(request, required, listOf(required), history) }
    }

    @Test
    fun `fresh iOS receipt preserves the capture revision and names the proved refusal once`() {
        val source = IosCollectionSource.BATTERY
        val settings = CollectionSettings(AndroidCollectionSection(),
            IosCollectionSection(mapOf(source to IosSourceSetting(enabled = true))), settingsVersion = 2)
        val history = CollectionDecisionHistory(CollectionPlatform.ios,
            listOf(RecordedCollectionDecision(source, declined(1), 1L)), mapOf(1L to 1, 2L to 2))
        val request = CollectionUploadRequest(UUID.randomUUID(), "participant", UUID.randomUUID(), 2, 2L, UUID.randomUUID())
        val ledger = listOf(settings.copy(settingsVersion = 1), settings)
        val consent = collectionUploadAuthorization(settings, ledger, history.platforms, history.current(2L), setOf(source))
        val id = UUID.randomUUID()
        val receipt = consent.proveDiscards(request, settings, ledger, history).receipt(emptySet(), setOf(id))
        val mapper = ObjectMappers.newJsonMapper()
        val wire = mapper.readTree(mapper.writeValueAsBytes(receipt))
        assertEquals(2, wire["settingsVersion"].intValue())
        assertEquals(0, wire["acceptedIds"].size())
        assertEquals(id.toString(), wire["discardedIds"].single().asText())
        val refused = wire["discarded"].single()
        assertEquals(id.toString(), refused["id"].asText())
        assertEquals("NOT_CONSENTED", refused["reason"].asText())
    }

    @Test
    fun `a settings only edit carries the last Android decision into a mixed capture`() {
        val lifecycle = AndroidCollectionSource.DEVICE_LIFECYCLE
        val sources = setOf(moduleId, lifecycle)
        val first = CollectionSettings(AndroidCollectionSection(sources.associateWith { AndroidSourceSetting(enabled = true) }),
            IosCollectionSection(), settingsVersion = 1)
        val second = first.copy(settingsVersion = 2)
        val ledger = listOf(first, second)
        val history = CollectionDecisionHistory(CollectionPlatform.android, listOf(
            RecordedCollectionDecision(moduleId, declined(1), 1L), RecordedCollectionDecision(lifecycle, accepted(1), 1L),
        ), mapOf(1L to 1))
        val request = CollectionUploadRequest(UUID.randomUUID(), "participant", UUID.randomUUID(), 2, 1L, UUID.randomUUID())
        val result = collectionUploadAuthorization(second, ledger, ANDROID, history.current(1L), sources)
        val proof = result.proveDiscards(request, second, ledger, history)
        assertEquals(setOf(lifecycle), proof.acceptedSources)
        assertEquals(setOf(moduleId), proof.discardedSources)
        val batteryId = UUID.randomUUID()
        val receipt = proof.receipt(setOf(UUID.randomUUID()), setOf(batteryId))
        assertEquals(2, receipt.settingsVersion)
        assertEquals(batteryId, receipt.discarded.single().id)
        assertEquals("NOT_CONSENTED", receipt.discarded.single().reason)
        assertThrows(CollectionDecisionPendingException::class.java) { result.proveDiscards(request, second, listOf(second), history) }
    }

    @Test
    fun `burst decision sequence appears only for proved discards`() {
        val sensor = AndroidCollectionSource.SENSOR_ACCELEROMETER
        val settings = setting(1, sensor, enabled = true, required = false)
        val request = CollectionUploadRequest(UUID.randomUUID(), "participant", UUID.randomUUID(), 1, 1L, UUID.randomUUID())
        val history = CollectionDecisionHistory(CollectionPlatform.android,
            listOf(RecordedCollectionDecision(sensor, declined(1), 1L)), mapOf(1L to 1))
        val result = collectionUploadAuthorization(settings, listOf(settings), ANDROID, history.current(), setOf(sensor))
        val discarded = listOf(DiscardedBurst(sensor.id, 42L, "NOT_CONSENTED"))
        assertThrows(IllegalStateException::class.java) { result.burstReceipt(emptyList(), discarded) }
        val mapper = ObjectMappers.newJsonMapper()
        val proof = result.proveDiscards(request, settings, listOf(settings), history)
        val wire = mapper.readTree(mapper.writeValueAsBytes(proof.burstReceipt(emptyList(), discarded)))
        assertEquals(1L, wire["decisionSeq"].longValue())
        assertEquals(42L, wire["discarded"].single()["captureSeq"].longValue())
        val accepted = proof.burstReceipt(listOf(BurstEntry(sensor.id, 43L, 0)), emptyList())
        assertFalse(mapper.readTree(mapper.writeValueAsBytes(accepted)).has("decisionSeq"))
    }

    private fun accepted(version: Int) = IssuedCollectionDecision(
        state = IssuedCollectionDecisionState.ACCEPTED,
        settingsVersion = version,
    )

    private fun declined(version: Int) = IssuedCollectionDecision(
        state = IssuedCollectionDecisionState.DECLINED,
        settingsVersion = version,
    )

    private fun unavailable(version: Int) = IssuedCollectionDecision(
        state = IssuedCollectionDecisionState.UNAVAILABLE,
        settingsVersion = version,
    )

    private fun setting(
        version: Int,
        moduleId: AndroidCollectionSource = this.moduleId,
        enabled: Boolean,
        required: Boolean,
        unrelatedEnabled: Boolean? = null,
        collectionIntervalSeconds: Long = 900,
    ): CollectionSettings {
        val modules = linkedMapOf(
            moduleId to AndroidSourceSetting(
                enabled = enabled,
                required = required,
                collectionCadence = CollectionCadence(collectionIntervalSeconds),
            )
        )
        if (unrelatedEnabled != null) {
            modules[AndroidCollectionSource.USAGE_EVENTS] = AndroidSourceSetting(enabled = unrelatedEnabled)
        }
        return CollectionSettings(android = AndroidCollectionSection(modules), ios = IosCollectionSection(), settingsVersion = version)
    }
}
