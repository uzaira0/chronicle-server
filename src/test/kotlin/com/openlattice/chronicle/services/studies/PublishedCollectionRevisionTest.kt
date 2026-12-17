package com.openlattice.chronicle.services.studies

import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.collection.CollectionAcknowledgmentEntry
import com.openlattice.chronicle.collection.CollectionPlatform
import com.openlattice.chronicle.study.StudyWithdrawalSetting
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNotNull
import org.junit.Test
import java.security.KeyPairGenerator
import java.sql.DriverManager
import java.time.OffsetDateTime
import java.util.UUID

class PublishedCollectionRevisionTest {
    private val entry = CollectionAcknowledgmentEntry(
        studyId = UUID.fromString("0034d25a-52cb-485a-95c8-b4143d748349"),
        participantId = "fixture",
        sourceRandomDeviceId = "device",
        platform = CollectionPlatform.android,
        build = "research",
        acknowledgedSources = setOf(AndroidCollectionSource.BATTERY),
        acknowledgedAt = OffsetDateTime.parse("2026-12-14T06:35:00.456789123Z"),
        settingsVersion = 7,
        disclosureVersion = "policy-3",
        manifestDigest = "ab".repeat(32),
        decisionSeq = 2,
    )
    private val content = """
        {"setting": {"ios": {"sources": {}}, "@class": "com.openlattice.chronicle.collection.CollectionSettings",
        "android": {"sources": {"android_battery": {"enabled": true, "required": false}}}, "version": 3, "settingsVersion": 7},
        "studyId": "0034d25a-52cb-485a-95c8-b4143d748349", "studyModules": {"APP_USAGE": {}}, "issuedAtMicros": 1797229923456789,
        "withdrawalMode": "ERASE", "settingsVersion": 7,
        "participantPolicy": {"@class": "com.openlattice.chronicle.study.StudyParticipantPolicy", "purpose": "Study – test\nLine 2",
        "version": "policy-3", "procedures": "Record activity", "effectiveAt": "2026-01-01T00:00:00Z",
        "withdrawalUrl": "https://example.org/leave", "serverOperator": "Operator", "researchContact": "contact@example.org",
        "expectedBenefits": "Research", "expectedDuration": "One week", "foreseeableRisks": "Privacy",
        "privacyPolicyUrl": "https://example.org/privacy", "dataUseAndSharing": "Study only",
        "consentDocumentUrl": "https://example.org/consent", "retentionAndDeletion": "One month", "responsibleInstitution": "Institución"}}
    """.trimIndent().replace("\n", " ")

    @Test
    fun matchesIndependentVectorAndRejectsChangedContentEvenWithTheSameVersion() {
        // Python hashlib over the domain, one NUL and the exact UTF-8 content above.
        val digest = PublishedCollectionRevision(content).digestFor(entry)
        assertEquals("ae83879002981a295e7f4a4e942a29d514238e318e8884900edc718ed11dd754", digest)
        val keys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val access = UUID.randomUUID()
        val api = UUID.randomUUID()
        val receipt = CollectionAcknowledgmentReceipt.sign(entry, access, api, digest, UUID.randomUUID(), 1, keys.private)
        assertTrue(receipt.verify(entry, access, api, digest, keys.public))
        for (changed in listOf(
            content.replace("Study – test", "Study – Test"),
            content.replace("Line 2", "Line  2"),
            content.replace("One month", "Two months"),
            content.replace("example.org/consent", "example.org/updated"),
            content.replace("ERASE", "KEEP_PRIOR_DATA"),
            content.replace("APP_USAGE", "TIME_USE_DIARY"),
            content.replace("1797229923456789", "1797229923456790"),
            content.replace("true", "false"),
        )) {
            val altered = PublishedCollectionRevision(changed).digestFor(entry)
            assertFalse(receipt.verify(entry, access, api, altered, keys.public))
        }
    }

    @Test
    fun rejectsWrongStudyRevisionAndIncompleteOrAmbiguousDisclosure() {
        val revision = PublishedCollectionRevision(content)
        listOf(
            entry.copy(studyId = UUID.randomUUID()),
            entry.copy(settingsVersion = 8),
            entry.copy(settingsVersion = null),
            entry.copy(disclosureVersion = "policy-4"),
        ).forEach { other ->
            assertThrows(IllegalArgumentException::class.java) { revision.digestFor(other) }
        }
        listOf(
            content.replaceFirst(""""settingsVersion": 7""", """"settingsVersion": 8"""),
            content.replace("participantPolicy", "omittedPolicy"),
            content.replace("One month", " "),
            content.replace("purpose", "missing"),
            content.replace("\"One month\"", "1"),
            content.replace("ERASE", "unknown"),
            content.replaceFirst("{", """{"studyId": "another","""),
            content + "{}",
        ).forEach { invalid ->
            assertThrows(IllegalArgumentException::class.java) { PublishedCollectionRevision(invalid).digestFor(entry) }
        }
    }

    @Test
    fun freshLedgerSelectsTheCitedRevisionAndItsLockedDisclosure() {
        val port = System.getenv("STORAGE_FRESH_PORT")
        assumeNotNull(port)
        val url = "jdbc:postgresql://127.0.0.1:" + port.toInt() + "/chronicle_fresh"
        DriverManager.getConnection(url, "fresh_owner", System.getenv("POSTGRES_PASSWORD")).use { db ->
            db.autoCommit = false
            try {
                db.prepareStatement("""
                    INSERT INTO studies (study_id, title, modules, settings)
                    SELECT (doc->>'studyId')::uuid, 'Receipt fixture', doc->'studyModules',
                           jsonb_build_object('DataCollection', doc->'setting', 'ParticipantPolicy', doc->'participantPolicy',
                               'Withdrawal', jsonb_build_object('@class', 'com.openlattice.chronicle.study.StudyWithdrawalSetting',
                                   'mode', doc->'withdrawalMode'))
                    FROM (SELECT ?::jsonb AS doc) supplied
                """.trimIndent()).use { sql ->
                    sql.setString(1, content)
                    assertEquals(1, sql.executeUpdate())
                }
                db.createStatement().use { it.execute("SET LOCAL ROLE chronicle_app; SET LOCAL app.is_admin TO 'true'") }
                val seven = PublishedCollectionRevision.load(db, entry)
                val normalized = seven.content.replace(Regex(""""issuedAtMicros": [0-9]+"""), """"issuedAtMicros": 1797229923456789""")
                assertEquals(content, normalized)
                val eight = entry.copy(settingsVersion = 8)
                assertThrows(IllegalArgumentException::class.java) { PublishedCollectionRevision.load(db, eight) }
                db.prepareStatement("""
                    UPDATE studies SET settings = jsonb_set(settings, '{DataCollection,settingsVersion}', '8'),
                        modules = '{}' WHERE study_id = ?
                """.trimIndent()).use { sql ->
                    sql.setObject(1, entry.studyId)
                    assertEquals(1, sql.executeUpdate())
                }
                db.createStatement().use { it.execute("SET LOCAL TIME ZONE 'Asia/Kathmandu'") }
                assertEquals(seven.content, PublishedCollectionRevision.load(db, entry).content)
                assertNotEquals(seven.digestFor(entry), PublishedCollectionRevision.load(db, eight).digestFor(eight))
                db.prepareStatement("UPDATE studies SET settings = settings - 'Withdrawal' WHERE study_id = ?").use { sql ->
                    sql.setObject(1, entry.studyId)
                    assertEquals(1, sql.executeUpdate())
                }
                val defaultMode = PublishedCollectionRevision.load(db, entry)
                assertEquals(seven.content.replace("ERASE", StudyWithdrawalSetting().mode.name), defaultMode.content)
                db.prepareStatement("""
                    UPDATE studies SET settings = jsonb_set(settings, '{ParticipantPolicy,purpose}', '"Revised purpose"')
                    WHERE study_id = ?
                """.trimIndent()).use { sql ->
                    sql.setObject(1, entry.studyId)
                    assertEquals(1, sql.executeUpdate())
                }
                assertNotEquals(defaultMode.digestFor(entry), PublishedCollectionRevision.load(db, entry).digestFor(entry))
            } finally {
                db.rollback()
            }
        }
    }
}
