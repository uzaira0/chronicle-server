package com.openlattice.chronicle.services.studies

import com.openlattice.chronicle.collection.AndroidCollectionSource.BATTERY
import com.openlattice.chronicle.collection.AndroidCollectionSource.DEVICE_LIFECYCLE
import com.openlattice.chronicle.collection.AndroidCollectionSource.SENSOR_ACCELEROMETER
import com.openlattice.chronicle.collection.AndroidCollectionSource.USAGE_EVENTS
import com.openlattice.chronicle.collection.CollectionAcknowledgmentEntry
import com.openlattice.chronicle.collection.CollectionPlatform
import com.openlattice.chronicle.collection.ConsentTrigger
import com.openlattice.chronicle.collection.IosCollectionSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Path
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.spec.X509EncodedKeySpec
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.Base64
import java.util.HexFormat
import java.util.UUID
import java.util.concurrent.TimeUnit

class CollectionAcknowledgmentReceiptTest {
    private val keys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
    private val signingKeyId = UUID.fromString("f00dba5e-d1ff-4444-b000-123456789abc")
    private val generation = 2_147_483_651L
    private val accessCodeId = UUID.fromString("1c6fb1f9-daac-4fca-bbf8-dc471f20af43")
    private val apiKeyId = UUID.fromString("19b2cd22-ad84-4438-a9bc-f44a98edb1a9")
    private val revisionDigest = "ab".repeat(32)
    private val entry = CollectionAcknowledgmentEntry(
        id = UUID.fromString("42978de2-55f9-47b9-9e83-b735c1a5889e"),
        studyId = UUID.fromString("0034d25a-52cb-485a-95c8-b4143d748349"),
        participantId = "ñ|p",
        sourceRandomDeviceId = "hone",
        platform = CollectionPlatform.android,
        build = "research",
        acknowledgedSources = linkedSetOf(DEVICE_LIFECYCLE, BATTERY),
        declinedSources = setOf(USAGE_EVENTS),
        unavailableSources = setOf(SENSOR_ACCELEROMETER),
        trigger = ConsentTrigger.SETTINGS_CHANGE,
        acknowledgedAt = OffsetDateTime.parse("2026-12-14T03:04:05.999999999-03:30:15"),
        recordedAt = OffsetDateTime.parse("2026-12-14T06:35:00.456789Z"),
        appVersion = "1.2.3",
        settingsVersion = 7,
        disclosureVersion = "policy-3",
        manifestDigest = "cd".repeat(32),
        decisionSeq = 4_294_967_297L,
    )

    private fun sign(row: CollectionAcknowledgmentEntry = entry) =
        CollectionAcknowledgmentReceipt.sign(row, accessCodeId, apiKeyId, revisionDigest, signingKeyId, generation, keys.private)

    @Test
    fun opensTheOriginalV1PhoneFixtureWithOnlyTheRetiredPublicKey() {
        // Two lines: synthetic Ed25519 public key and envelope. The test recovery key is bytes 0..31.
        val (publicKey, token) = requireNotNull(javaClass.getResourceAsStream("/decision-recovery-v1.txt"))
            .bufferedReader().use { it.readLines() }
        val history = listOf(retired(1, signingKeyId, Base64.getDecoder().decode(publicKey)))
        val current = UUID.randomUUID()
        val json = bundleJson(keys.private.encoded, keys.public.encoded, history, current).toByteArray()
        val active = CollectionAcknowledgmentSigningBundle.loadVerified(json, digest(json), 2, current)
        val original = active.recovery.open(token, accessCodeId, apiKeyId)
        assertEquals(entry, original.entry)
        assertEquals(1L, requireNotNull(original.receipt).generation)
        assertEquals("ae83879002981a295e7f4a4e942a29d514238e318e8884900edc718ed11dd754",
            requireNotNull(original.revision).digestFor(entry))
    }

    @Test
    fun verifiesIndependentVersionOneVector() {
        // Python struct.pack (network order) and cryptography Ed25519, ephemeral key. Only its public SPKI survives.
        val spki = Base64.getDecoder().decode("MCowBQYDK2VwAyEAdoC3hixGJCYSx9/4PlCxRx4Fu/irhvOJ4U1Xiz/JuPI=")
        val key = KeyFactory.getInstance("Ed25519").generatePublic(X509EncodedKeySpec(spki))
        val receipt = CollectionAcknowledgmentReceipt(
            signingKeyId, generation, revisionDigest,
            "KKFRe_jxT3w0BKhq0p9rbU75MAXkgEjiDEBzPOYsMNDrpd6uOgE0ZmxiTS-XyeoSvhcwZnkpLE4XDDKV7oCYDw",
        )
        assertTrue(receipt.verify(entry, accessCodeId, apiKeyId, revisionDigest, key))
        // The same decoded bytes with non-zero Base64 pad bits are not the canonical signature.
        val aliased = receipt.copy(signature = receipt.signature.dropLast(1) + "x")
        assertFalse(aliased.verify(entry, accessCodeId, apiKeyId, revisionDigest, key))
    }

    @Test
    fun replayIsStableAcrossSetOrderAndServerTimeZone() {
        val replay = entry.copy(
            acknowledgedSources = linkedSetOf(BATTERY, DEVICE_LIFECYCLE),
            recordedAt = entry.recordedAt.withOffsetSameInstant(ZoneOffset.ofHours(3)),
        )
        assertEquals(sign(), sign(replay))
        assertTrue(sign().verify(replay, accessCodeId, apiKeyId, revisionDigest, keys.public))
    }

    @Test
    fun changedEnrollmentRevisionDecisionOrTimestampFails() {
        val receipt = sign()
        assertFalse(receipt.verify(entry, apiKeyId, accessCodeId, revisionDigest, keys.public))
        assertFalse(receipt.verify(entry, accessCodeId, signingKeyId, revisionDigest, keys.public))
        assertFalse(receipt.verify(entry, signingKeyId, apiKeyId, revisionDigest, keys.public))
        assertFalse(receipt.verify(entry, accessCodeId, apiKeyId, "c".repeat(64), keys.public))
        val changed = listOf(
            entry.copy(id = signingKeyId),
            entry.copy(studyId = signingKeyId),
            entry.copy(participantId = "ñ|"),
            entry.copy(sourceRandomDeviceId = "phone"),
            entry.copy(participantId = "ñ|", sourceRandomDeviceId = "phone"),
            entry.copy(settingsVersion = 8),
            entry.copy(disclosureVersion = "policy-4"),
            entry.copy(manifestDigest = revisionDigest),
            entry.copy(build = "open"),
            entry.copy(appVersion = null),
            entry.copy(trigger = ConsentTrigger.WITHDRAWAL),
            entry.copy(acknowledgedSources = setOf(BATTERY)),
            entry.copy(declinedSources = emptySet()),
            entry.copy(unavailableSources = emptySet()),
            entry.copy(acknowledgedSources = setOf(BATTERY), declinedSources = setOf(DEVICE_LIFECYCLE, USAGE_EVENTS)),
            entry.copy(decisionSeq = 1L),
            entry.copy(acknowledgedAt = entry.acknowledgedAt.minusNanos(1)),
            entry.copy(acknowledgedAt = entry.acknowledgedAt.plusSeconds(1)),
            entry.copy(acknowledgedAt = entry.acknowledgedAt.withOffsetSameInstant(ZoneOffset.UTC)),
            entry.copy(recordedAt = entry.recordedAt.plusNanos(1_000)),
            entry.copy(recordedAt = entry.recordedAt.minusSeconds(1)),
            entry.copy(currentConsentedSources = setOf(BATTERY)),
        )
        changed.forEachIndexed { index, row ->
            assertFalse("altered entry $index", receipt.verify(row, accessCodeId, apiKeyId, revisionDigest, keys.public))
        }
    }

    @Test
    fun iosDistinguishesOmittedFromEmptyAppVersionAndRejectsInvalidText() {
        val ios = entry.copy(
            platform = CollectionPlatform.ios,
            build = "app_store",
            acknowledgedSources = setOf(IosCollectionSource.SCREEN_TIME),
            declinedSources = emptySet(),
            unavailableSources = emptySet(),
            appVersion = null,
        )
        val receipt = sign(ios)
        assertTrue(receipt.verify(ios, accessCodeId, apiKeyId, revisionDigest, keys.public))
        assertFalse(receipt.verify(ios.copy(appVersion = ""), accessCodeId, apiKeyId, revisionDigest, keys.public))
        assertFalse(sign(ios.copy(appVersion = "?")).verify(ios.copy(appVersion = "\uD800"), accessCodeId, apiKeyId, revisionDigest, keys.public))
    }

    @Test
    fun wrongKeyGenerationDigestAndMalformedSignaturesFailClosed() {
        val receipt = sign()
        val otherKey = KeyPairGenerator.getInstance("Ed25519").generateKeyPair().public
        assertFalse(receipt.verify(entry, accessCodeId, apiKeyId, revisionDigest, otherKey))
        val changed = listOf(
            receipt.copy(signingKeyId = apiKeyId),
            receipt.copy(generation = 3L),
            receipt.copy(generation = 0L),
            receipt.copy(revisionDigest = "c".repeat(64)),
            receipt.copy(signature = receipt.signature + "=="),
            receipt.copy(signature = "!".repeat(86)),
            receipt.copy(signature = "_".repeat(85) + "w"),
            receipt.copy(signature = ""),
        )
        changed.forEachIndexed { index, altered ->
            assertFalse("altered receipt $index", altered.verify(entry, accessCodeId, apiKeyId, altered.revisionDigest, keys.public))
        }
    }

    @Test
    fun missingOrInvalidEvidenceCannotBeSigned() {
        listOf(
            entry.copy(recordedAt = entry.recordedAt.plusNanos(1)),
            entry.copy(settingsVersion = null),
            entry.copy(settingsVersion = 0),
            entry.copy(disclosureVersion = null, manifestDigest = null),
            entry.copy(decisionSeq = null),
            entry.copy(decisionSeq = 0L),
            entry.copy(acknowledgedSources = emptySet(), declinedSources = emptySet(), unavailableSources = emptySet()),
        ).forEach { row ->
            assertThrows(IllegalArgumentException::class.java) { sign(row) }
            assertFalse(sign().verify(row, accessCodeId, apiKeyId, revisionDigest, keys.public))
        }
        assertThrows(IllegalArgumentException::class.java) {
            CollectionAcknowledgmentReceipt.sign(entry, accessCodeId, apiKeyId, revisionDigest, signingKeyId, 0, keys.private)
        }
        assertThrows(IllegalArgumentException::class.java) {
            CollectionAcknowledgmentReceipt.sign(entry, accessCodeId, apiKeyId, "AB".repeat(32), signingKeyId, generation, keys.private)
        }
    }

    @Test
    fun loadsOpenSslKeysFromTheOperatorFormatWithoutAStoredPrivateFixture() {
        val privateDer = openssl(listOf("genpkey", "-algorithm", "ED25519", "-outform", "DER"))
        val publicDer = openssl(listOf("pkey", "-inform", "DER", "-pubout", "-outform", "DER"), privateDer)
        val bundle = CollectionAcknowledgmentSigningBundle.load(bundleJson(privateDer, publicDer).toByteArray())
        val receipt = bundle.sign(entry, accessCodeId, apiKeyId, revisionDigest)
        assertEquals(signingKeyId, receipt.signingKeyId)
        assertEquals(1L, receipt.generation)
        assertTrue(publicDer.contentEquals(bundle.publicKey.encoded))
        assertTrue(receipt.verify(entry, accessCodeId, apiKeyId, revisionDigest, bundle.publicKey))
    }

    private fun openssl(arguments: List<String>, input: ByteArray = byteArrayOf()): ByteArray {
        val process = ProcessBuilder(listOf("openssl") + arguments).redirectError(ProcessBuilder.Redirect.DISCARD).start()
        process.outputStream.use { it.write(input) }
        if (!process.waitFor(15, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            error("OpenSSL test key generation timed out")
        }
        check(process.exitValue() == 0) { "OpenSSL test key generation failed" }
        return process.inputStream.use { it.readBytes() }
    }

    private fun bundleJson(
        privateDer: ByteArray,
        publicDer: ByteArray,
        retired: List<String> = emptyList(),
        activeId: UUID = signingKeyId,
    ): String = """
        {
            "generation": ${retired.size + 1},
            "recoveryKey": "${Base64.getEncoder().encodeToString(ByteArray(32) { it.toByte() })}",
            "privateKeyPkcs8": "${Base64.getEncoder().encodeToString(privateDer)}",
            "publicKeySpki": "${Base64.getEncoder().encodeToString(publicDer)}",
            "retired": [${retired.joinToString()}],
            "signingKeyId": "$activeId"
        }
    """.trimIndent()

    private fun retired(number: Int, id: UUID, publicDer: ByteArray): String {
        val spki = Base64.getEncoder().encodeToString(publicDer)
        return """{"generation": $number, "signingKeyId": "$id", "publicKeySpki": "$spki"}"""
    }

    private fun digest(bytes: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

    @Test
    fun verifiesOnlyTheRecordedKeyIdAndGenerationAndSignsWithTheCurrentPair() {
        val first = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val second = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val firstId = UUID.randomUUID()
        val secondId = UUID.randomUUID()
        val retired = listOf(retired(1, firstId, first.public.encoded), retired(2, secondId, second.public.encoded))
        val bytes = bundleJson(keys.private.encoded, keys.public.encoded, retired).toByteArray()
        val bundle = CollectionAcknowledgmentSigningBundle.loadVerified(bytes, digest(bytes), 3, signingKeyId)
        val current = bundle.sign(entry, accessCodeId, apiKeyId, revisionDigest)
        assertEquals(3L, current.generation)
        assertEquals(signingKeyId, current.signingKeyId)
        assertTrue(current.verify(entry, accessCodeId, apiKeyId, revisionDigest, keys.public))

        fun issued(id: UUID, number: Long, pair: KeyPair) =
            CollectionAcknowledgmentReceipt.sign(entry, accessCodeId, apiKeyId, revisionDigest, id, number, pair.private)
        fun accepts(receipt: CollectionAcknowledgmentReceipt) =
            bundle.verify(receipt, entry, accessCodeId, apiKeyId, revisionDigest)

        val old = issued(firstId, 1, first)
        assertTrue(accepts(old))
        assertTrue(accepts(issued(secondId, 2, second)))
        assertTrue(accepts(current))
        assertFalse(bundle.verify(old, entry.copy(decisionSeq = 1), accessCodeId, apiKeyId, revisionDigest))
        assertFalse(bundle.verify(old, entry, apiKeyId, accessCodeId, revisionDigest))
        assertFalse(bundle.verify(old, entry, accessCodeId, apiKeyId, "cd".repeat(32)))

        // These signatures are genuine, but their key claims disagree with the verified history.
        assertFalse(accepts(issued(firstId, 2, first)))
        assertFalse(accepts(issued(firstId, 2, second)))
        assertFalse(accepts(issued(firstId, 1, second)))
        assertFalse(accepts(issued(signingKeyId, 1, keys)))
        assertFalse(accepts(issued(UUID.randomUUID(), 3, keys)))
        assertFalse(accepts(issued(signingKeyId, 4, keys)))
        assertFalse(accepts(issued(firstId, 4_294_967_297L, first)))
        assertFalse(accepts(old.copy(generation = 0)))
        assertFalse(accepts(old.copy(generation = Long.MIN_VALUE)))
    }

    @Test
    fun rotationRequiresAnExactExternalBindingAndRespectsTheByteLimit() {
        val first = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val initial = bundleJson(keys.private.encoded, keys.public.encoded).toByteArray()
        val one = CollectionAcknowledgmentSigningBundle.loadVerified(initial, digest(initial), 1, signingKeyId)
        assertEquals(1L, one.generation)
        val json = bundleJson(keys.private.encoded, keys.public.encoded, listOf(retired(1, UUID.randomUUID(), first.public.encoded)))
        val original = json.toByteArray()
        val bytes = json.padEnd(16_384).toByteArray()
        val hash = digest(bytes)
        assertEquals(2L, CollectionAcknowledgmentSigningBundle.loadVerified(bytes, hash, 2, signingKeyId).generation)
        assertThrows(IllegalArgumentException::class.java) { CollectionAcknowledgmentSigningBundle.load(original) }
        fun refused(input: ByteArray, expectedHash: String, number: Long, id: UUID) {
            val refusal = assertThrows(IllegalArgumentException::class.java) {
                CollectionAcknowledgmentSigningBundle.loadVerified(input, expectedHash, number, id)
            }
            assertTrue(refusal.cause == null && refusal.message == "Invalid acknowledgment signing bundle")
        }
        refused(bytes, digest(original), 2, signingKeyId)
        refused(bytes, "A" + hash.drop(1), 2, signingKeyId)
        refused(bytes, hash, 1, signingKeyId)
        refused(bytes, hash, 3, signingKeyId)
        refused(bytes, hash, 4_294_967_298L, signingKeyId)
        refused(bytes, hash, 2, UUID.randomUUID())
        val oversized = bytes + " ".toByteArray()
        refused(oversized, digest(oversized), 2, signingKeyId)
    }

    @Test
    fun malformedOrSmallOrderEd25519PublicPointsAreRejected() {
        val prefix = keys.public.encoded.copyOf(12)
        val invalid = listOf(
            ByteArray(32) { -1 }, // noncanonical y
            byteArrayOf(2) + ByteArray(31), // off the curve
            ByteArray(32), // order four
            byteArrayOf(1) + ByteArray(31), // identity
            Base64.getDecoder().decode("7P///////////////////////////////////////38="), // order two
            Base64.getDecoder().decode("JuiVj8KyJ7BFw/SJ8u+Y8NXfrAXTxjM5sTgCiG1T/AU="), // order eight
            Base64.getDecoder().decode("xxdqcD1N2E+6PAt2DRBnDyogU/osOczGTsf9d5KsA/o="), // order eight, opposite x parity
        )
        invalid.forEachIndexed { index, point ->
            val history = listOf(retired(1, UUID.randomUUID(), prefix + point))
            val bytes = bundleJson(keys.private.encoded, keys.public.encoded, history).toByteArray()
            assertThrows("point $index", IllegalArgumentException::class.java) {
                CollectionAcknowledgmentSigningBundle.loadVerified(bytes, digest(bytes), 2, signingKeyId)
            }
        }
    }

    @Test
    fun invalidRetiredHistoryIsRejectedEvenWhenTheExternalBindingMatches() {
        val first = KeyPairGenerator.getInstance("Ed25519").generateKeyPair().public.encoded
        val second = KeyPairGenerator.getInstance("Ed25519").generateKeyPair().public.encoded
        val firstId = UUID.fromString("eb4d7f76-d7ba-4812-b465-716749acfab8")
        val secondId = UUID.randomUUID()
        val a = retired(1, firstId, first)
        val b = retired(2, secondId, second)
        val wrongAlgorithm = KeyPairGenerator.getInstance("Ed448").generateKeyPair().public.encoded
        val invalid = listOf(
            "null", "[]", "{}", b,
            a.replace("1,", "0,"),
            a.replace("1,", "-1,"),
            a.replace("1,", "4294967297,"),
            a.replace("1,", "1.0,"),
            a.replace("1,", "true,"),
            a.replace("1,", "\"1\","),
            a.replaceFirst("{", """{"generation": 1,"""),
            a.replaceFirst("{", """{"privateKeyPkcs8": null,"""),
            a.replace("publicKeySpki", "privateKeyPkcs8"),
            a.replace(firstId.toString(), firstId.toString().uppercase()),
            a.replace(firstId.toString(), "1-2-3-4-5"),
            a.replace("=", ""),
            retired(1, firstId, first + 0),
            retired(1, firstId, wrongAlgorithm),
            retired(1, signingKeyId, first),
            retired(1, firstId, keys.public.encoded),
        ).map { listOf(it) } + listOf(
            listOf(b, a),
            listOf(a, retired(1, secondId, second)),
            listOf(a, retired(3, secondId, second)),
            listOf(a, retired(2, firstId, second)),
            listOf(a, retired(2, secondId, first)),
        )
        invalid.forEachIndexed { index, history ->
            val bytes = bundleJson(keys.private.encoded, keys.public.encoded, history).toByteArray()
            val refusal = assertThrows("history $index", IllegalArgumentException::class.java) {
                CollectionAcknowledgmentSigningBundle.loadVerified(bytes, digest(bytes), history.size + 1L, signingKeyId)
            }
            assertTrue(refusal.cause == null && refusal.message == "Invalid acknowledgment signing bundle")
        }
    }

    @Test
    fun invalidBundleRefusalsNeverIncludeKeyMaterialOrParsingCauses() {
        val json = bundleJson(keys.private.encoded, keys.public.encoded)
        val encoder = Base64.getEncoder()
        val reused = json.replace(encoder.encodeToString(ByteArray(32) { it.toByte() }),
            encoder.encodeToString(keys.private.encoded.takeLast(32).toByteArray()))
        assertThrows(IllegalArgumentException::class.java) {
            CollectionAcknowledgmentSigningBundle.load(reused.toByteArray())
        }
        val differentKey = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val otherAlgorithm = KeyPairGenerator.getInstance("Ed448").generateKeyPair()
        assertThrows(IllegalArgumentException::class.java) {
            CollectionAcknowledgmentSigningBundle.load(json.toByteArray(Charsets.UTF_16))
        }
        listOf(
            "", "null", "{}", json + "{}", json + " ".repeat(16_384), json.dropLast(2),
            json.replaceFirst("{", """{"generation": 1,"""),
            json.replaceFirst("{", """{"other": 0,"""),
            json.replace("1,", "2,"),
            json.replace("1,", "1.0,"),
            json.replace("1,", "\"1\","),
            json.replace("1,", "18446744073709551617,"),
            json.replace("[]", "{}"),
            json.replace("[]", "[{}]"),
            json.replace(signingKeyId.toString(), signingKeyId.toString().uppercase()),
            json.replace(signingKeyId.toString(), "1-2-3-4-5"),
            json.replace("privateKeyPkcs8", "unrecognized"),
            json.replace("recoveryKey", "unrecognized"),
            json.replace("AAECAwQF", "AAAA"),
            json.replace("=", ""),
            bundleJson(byteArrayOf(), keys.public.encoded),
            bundleJson(keys.private.encoded + 0, keys.public.encoded),
            bundleJson(keys.private.encoded, keys.public.encoded + 0),
            bundleJson(keys.private.encoded, differentKey.public.encoded),
            bundleJson(otherAlgorithm.private.encoded, otherAlgorithm.public.encoded),
        ).forEachIndexed { index, invalid ->
            val refusal = assertThrows("bundle $index", IllegalArgumentException::class.java) {
                CollectionAcknowledgmentSigningBundle.load(invalid.toByteArray())
            }
            assertTrue(refusal.cause == null && refusal.message == "Invalid acknowledgment signing bundle")
        }
        assertThrows(IllegalArgumentException::class.java) {
            CollectionAcknowledgmentSigningBundle.load(Path.of("missing-bundle-" + UUID.randomUUID()))
        }
    }
}
