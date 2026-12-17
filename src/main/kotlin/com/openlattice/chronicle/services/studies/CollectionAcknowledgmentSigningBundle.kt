package com.openlattice.chronicle.services.studies

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.openlattice.chronicle.collection.CollectionAcknowledgmentEntry
import java.io.IOException
import java.math.BigInteger
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.PosixFileAttributes
import java.nio.file.attribute.PosixFilePermission.OWNER_EXECUTE
import java.nio.file.attribute.PosixFilePermission.OWNER_READ
import java.nio.file.attribute.PosixFilePermission.OWNER_WRITE
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.Signature
import java.security.interfaces.EdECPublicKey
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import java.util.HexFormat
import java.util.UUID
import javax.crypto.spec.SecretKeySpec

/** One signing pair and the ordered public keys for every generation through the current one. */
internal class CollectionAcknowledgmentSigningBundle private constructor(
    private val history: List<VerificationKey>,
    private val privateKey: PrivateKey,
    recoveryKey: SecretKeySpec,
) {
    private class VerificationKey(val id: UUID, val key: PublicKey)

    val signingKeyId: UUID = history.last().id
    val generation: Long = history.size.toLong()
    val publicKey: PublicKey = history.last().key
    val recovery = DecisionRecovery(recoveryKey, this)

    fun sign(
        entry: CollectionAcknowledgmentEntry,
        accessCodeId: UUID,
        apiKeyId: UUID,
        revisionDigest: String,
    ): CollectionAcknowledgmentReceipt = CollectionAcknowledgmentReceipt.sign(
        entry, accessCodeId, apiKeyId, revisionDigest, signingKeyId, generation, privateKey,
    )

    fun verify(
        receipt: CollectionAcknowledgmentReceipt,
        entry: CollectionAcknowledgmentEntry,
        accessCodeId: UUID,
        apiKeyId: UUID,
        revisionDigest: String,
    ): Boolean {
        if (receipt.generation !in 1L..generation) return false
        val issuedBy = history[receipt.generation.toInt() - 1]
        return issuedBy.id == receipt.signingKeyId && receipt.verify(entry, accessCodeId, apiKeyId, revisionDigest, issuedBy.key)
    }

    companion object {
        const val MAX_BYTES = 16_384
        // Both x parities share y. These five y values cover the eight small-order Ed25519 points
        // (libsodium ref10 ge25519_has_small_order). A provider can accept them during initVerify.
        private val fieldPrime = BigInteger.TWO.pow(255) - BigInteger.valueOf(19)
        private val orderEightY = BigInteger("2707385501144840649318225287225658788936804267575313519463743609750303402022")
        private val smallOrderY = setOf(BigInteger.ZERO, BigInteger.ONE, fieldPrime - BigInteger.ONE, orderEightY, fieldPrime - orderEightY)

        private val ownerOnly = setOf(OWNER_READ, OWNER_WRITE, OWNER_EXECUTE)
        private val reader = ObjectMapper().reader()
            .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
            .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)

        fun load(path: Path): CollectionAcknowledgmentSigningBundle = try {
            val attributes = Files.readAttributes(path, PosixFileAttributes::class.java, NOFOLLOW_LINKS)
            if (!attributes.isRegularFile || !ownerOnly.containsAll(attributes.permissions())) invalid()
            Files.newInputStream(path, NOFOLLOW_LINKS).use { load(it.readNBytes(MAX_BYTES + 1)) }
        } catch (_: IOException) {
            invalid()
        }

        /** Without an authenticated external binding, only the initial bundle can be parsed. */
        fun load(bytes: ByteArray): CollectionAcknowledgmentSigningBundle = parse(bytes, 1L, null)

        /**
         * The caller must authenticate the activation decision independently. Match its lowercase SHA-256
         * of the exact bundle bytes, generation and signing key ID. Loading a bundle never grants activation.
         */
        fun loadVerified(
            bytes: ByteArray,
            expectedSha256: String,
            expectedGeneration: Long,
            expectedSigningKeyId: UUID,
        ): CollectionAcknowledgmentSigningBundle {
            if (bytes.size !in 1..MAX_BYTES) invalid()
            val snapshot = bytes.copyOf()
            val digest = MessageDigest.getInstance("SHA-256").digest(snapshot)
            if (HexFormat.of().formatHex(digest) != expectedSha256) invalid()
            return parse(snapshot, expectedGeneration, expectedSigningKeyId)
        }

        private fun parse(
            bytes: ByteArray,
            expectedGeneration: Long,
            expectedSigningKeyId: UUID?,
        ): CollectionAcknowledgmentSigningBundle = try {
            // Match the operator's ASCII identity reader and prevent Jackson from auto-detecting UTF-16.
            require(bytes.size in 1..MAX_BYTES && bytes.all { it > 0 })
            val json = requireNotNull(reader.readTree(bytes))
            require(json.isObject && json.size() == 6)
            val retired = json.path("retired")
            require(retired.isArray && retired.size() + 1L == expectedGeneration)
            val factory = KeyFactory.getInstance("Ed25519")
            val history = verificationKeys(json, retired, factory)
            require(expectedSigningKeyId == null || history.last().id == expectedSigningKeyId)

            val pkcs8 = requireNotNull(json.path("privateKeyPkcs8").textValue())
            val privateKey = factory.generatePrivate(PKCS8EncodedKeySpec(Base64.getDecoder().decode(pkcs8)))
            require(privateKey.encoded.size == 48 && Base64.getEncoder().encodeToString(privateKey.encoded) == pkcs8)

            val challenge = "chronicle/collection-acknowledgment/key-check/v1".toByteArray()
            val check = Signature.getInstance("Ed25519")
            check.initSign(privateKey)
            check.update(challenge)
            val proof = check.sign()
            check.initVerify(history.last().key)
            check.update(challenge)
            require(check.verify(proof))
            val encoded = requireNotNull(json.path("recoveryKey").textValue())
            val key = Base64.getDecoder().decode(encoded)
            require(key.size == 32 && Base64.getEncoder().encodeToString(key) == encoded)
            require(!key.contentEquals(privateKey.encoded.takeLast(32).toByteArray()))
            CollectionAcknowledgmentSigningBundle(history, privateKey, SecretKeySpec(key, "AES"))
        } catch (_: IOException) {
            invalid()
        } catch (_: IllegalArgumentException) {
            invalid()
        } catch (_: GeneralSecurityException) {
            invalid()
        }

        /**
         * The Ed25519 provider decodes and initializes every key for verification. We also require canonical
         * SPKI and exclude small-order points. This does not prove subgroup membership or possession of retired
         * private keys. The authenticated bundle digest binds the history.
         */
        private fun verificationKeys(current: JsonNode, retired: JsonNode, factory: KeyFactory): List<VerificationKey> {
            val ids = mutableSetOf<UUID>()
            val encodings = mutableSetOf<String>()
            return (0..retired.size()).map { index ->
                val item = if (index == retired.size()) current else retired[index]
                if (index < retired.size()) require(item.isObject && item.size() == 3)
                val number = item.path("generation")
                require(number.isInt && number.intValue() == index + 1)
                val id = requireNotNull(item.path("signingKeyId").textValue())
                val keyId = UUID.fromString(id)
                require(keyId.toString() == id && ids.add(keyId))
                val spki = requireNotNull(item.path("publicKeySpki").textValue())
                require(encodings.add(spki))
                val key = factory.generatePublic(X509EncodedKeySpec(Base64.getDecoder().decode(spki)))
                require(key.encoded.size == 44 && Base64.getEncoder().encodeToString(key.encoded) == spki)
                require(key is EdECPublicKey && key.point.y < fieldPrime && key.point.y !in smallOrderY)
                Signature.getInstance("Ed25519").initVerify(key)
                VerificationKey(keyId, key)
            }
        }

        // Parsing and key-provider exception messages can include untrusted key material.
        private fun invalid(): Nothing = throw IllegalArgumentException("Invalid acknowledgment signing bundle")
    }
}
