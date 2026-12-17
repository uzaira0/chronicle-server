package com.openlattice.chronicle.services.studies

import com.openlattice.chronicle.collection.CollectionAcknowledgmentEntry
import com.openlattice.chronicle.collection.CollectionSource
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.nio.charset.CharacterCodingException
import java.security.GeneralSecurityException
import java.security.PrivateKey
import java.security.PublicKey
import java.security.Signature
import java.util.Base64
import java.util.UUID

/** Detached proof of an issued decision. Enrollment and revocation checks still belong to the restore gate. */
internal data class CollectionAcknowledgmentReceipt(
    val signingKeyId: UUID,
    val generation: Long,
    val revisionDigest: String,
    val signature: String,
) {
    companion object {
        private val sha256 = Regex("[0-9a-f]{64}")
        private val encoder = Base64.getUrlEncoder().withoutPadding()

        /** Sign the persisted row, including the assigned sequence and server receipt time, with its enrollment IDs. */
        fun sign(
            entry: CollectionAcknowledgmentEntry,
            accessCodeId: UUID,
            apiKeyId: UUID,
            revisionDigest: String,
            signingKeyId: UUID,
            generation: Long,
            key: PrivateKey,
        ): CollectionAcknowledgmentReceipt {
            val signer = Signature.getInstance("Ed25519")
            signer.initSign(key)
            signer.update(payload(entry, accessCodeId, apiKeyId, revisionDigest, signingKeyId, generation))
            return CollectionAcknowledgmentReceipt(signingKeyId, generation, revisionDigest, encoder.encodeToString(signer.sign()))
        }

        // V1 uses big-endian integers, 16-byte UUIDs and UTF-8 with an int32 byte count. Only appVersion may be null (-1).
        private fun payload(
            entry: CollectionAcknowledgmentEntry,
            accessCodeId: UUID,
            apiKeyId: UUID,
            revisionDigest: String,
            signingKeyId: UUID,
            generation: Long,
        ): ByteArray {
            require(generation > 0 && sha256.matches(revisionDigest))
            val version = requireNotNull(entry.settingsVersion)
            val sequence = requireNotNull(entry.decisionSeq)
            require(version > 0 && sequence > 0)
            require(entry.recordedAt.nano % 1_000 == 0) { "Use the server timestamp persisted by PostgreSQL" }
            require(entry.participantId.isNotBlank() && entry.sourceRandomDeviceId.isNotBlank())
            require(entry.acknowledgedSources.isNotEmpty() || entry.declinedSources.isNotEmpty() || entry.unavailableSources.isNotEmpty())
            require(entry.currentConsentedSources.isEmpty()) { "Current upload consent is a computed history field" }

            val bytes = ByteArrayOutputStream()
            DataOutputStream(bytes).use { out ->
                out.text("chronicle/collection-acknowledgment/v1")
                out.uuid(signingKeyId)
                out.writeLong(generation)
                out.uuid(entry.studyId)
                out.text(entry.participantId)
                out.text(entry.sourceRandomDeviceId)
                out.uuid(accessCodeId)
                out.uuid(apiKeyId)
                out.uuid(entry.id)
                out.writeInt(version)
                out.text(revisionDigest)
                out.text(requireNotNull(entry.disclosureVersion))
                out.text(requireNotNull(entry.manifestDigest))
                out.text(entry.platform.name)
                out.text(entry.build)
                out.text(entry.appVersion)
                out.text(entry.trigger.name)
                out.sources(entry.acknowledgedSources)
                out.sources(entry.declinedSources)
                out.sources(entry.unavailableSources)
                out.writeLong(sequence)
                out.writeLong(entry.acknowledgedAt.toEpochSecond())
                out.writeInt(entry.acknowledgedAt.nano)
                out.writeInt(entry.acknowledgedAt.offset.totalSeconds)
                // PostgreSQL keeps only the instant for the server timestamp.
                out.writeLong(entry.recordedAt.toEpochSecond())
                out.writeInt(entry.recordedAt.nano)
            }
            return bytes.toByteArray()
        }

        private fun DataOutputStream.uuid(id: UUID) {
            writeLong(id.mostSignificantBits)
            writeLong(id.leastSignificantBits)
        }

        private fun DataOutputStream.text(value: String?) {
            val bytes = value?.encodeToByteArray(throwOnInvalidSequence = true)
            writeInt(bytes?.size ?: -1)
            if (bytes != null) write(bytes)
        }

        private fun DataOutputStream.sources(values: Set<CollectionSource>) {
            writeInt(values.size)
            values.sortedBy { it.id }.forEach { text(it.id) }
        }
    }

    /** Supply the digest recomputed from revision content and the trusted public key for this ID and generation. */
    fun verify(
        entry: CollectionAcknowledgmentEntry,
        accessCodeId: UUID,
        apiKeyId: UUID,
        revisionDigest: String,
        key: PublicKey,
    ): Boolean {
        if (revisionDigest != this.revisionDigest || signature.length != 86) return false
        return try {
            val decoded = Base64.getUrlDecoder().decode(signature)
            if (encoder.encodeToString(decoded) != signature) return false
            val verifier = Signature.getInstance("Ed25519")
            verifier.initVerify(key)
            verifier.update(payload(entry, accessCodeId, apiKeyId, revisionDigest, signingKeyId, generation))
            verifier.verify(decoded)
        } catch (_: IllegalArgumentException) {
            false
        } catch (_: CharacterCodingException) {
            false
        } catch (_: GeneralSecurityException) {
            false
        }
    }
}
