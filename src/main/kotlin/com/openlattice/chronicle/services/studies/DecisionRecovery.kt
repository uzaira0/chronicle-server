package com.openlattice.chronicle.services.studies

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.SerializationFeature
import com.geekbeast.mappers.mappers.ObjectMappers
import com.openlattice.chronicle.collection.CollectionAcknowledgmentEntry
import com.openlattice.chronicle.configuration.JacksonSecurityConfig
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** The participant can carry the original revision without seeing unrelated study modules. */
internal class DecisionRecovery(private val key: SecretKey, private val active: CollectionAcknowledgmentSigningBundle) {
    private class Original(
        val entry: CollectionAcknowledgmentEntry,
        val receipt: CollectionAcknowledgmentReceipt,
        val content: String,
    )

    private fun cipher(mode: Int, nonce: ByteArray, accessCodeId: UUID, apiKeyId: UUID) =
        Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode, key, GCMParameterSpec(128, nonce))
            updateAAD("chronicle/decision-recovery/v1/$accessCodeId/$apiKeyId".toByteArray())
        }

    fun seal(
        entry: CollectionAcknowledgmentEntry,
        receipt: CollectionAcknowledgmentReceipt,
        revision: PublishedCollectionRevision,
        accessCodeId: UUID,
        apiKeyId: UUID,
    ): String {
        val original = Original(entry, receipt, revision.content)
        val nonce = ByteArray(12).also(random::nextBytes)
        val encrypted = cipher(Cipher.ENCRYPT_MODE, nonce, accessCodeId, apiKeyId).doFinal(mapper.writeValueAsBytes(original))
        val token = "v1." + Base64.getUrlEncoder().withoutPadding().encodeToString(nonce + encrypted)
        if (token.length > MAX_LENGTH) throw CollectionAcknowledgmentRejectedException("Decision exceeds the receipt limit")
        return token
    }

    /** Caller supplies live enrollment IDs after checking withdrawal and purge history. */
    fun open(token: String, accessCodeId: UUID, apiKeyId: UUID): RecordedAcknowledgment = try {
        require(token.startsWith("v1.") && token.length in 41..MAX_LENGTH)
        val bytes = Base64.getUrlDecoder().decode(token.substring(3))
        require(Base64.getUrlEncoder().withoutPadding().encodeToString(bytes) == token.substring(3))
        val plaintext = cipher(Cipher.DECRYPT_MODE, bytes.copyOf(12), accessCodeId, apiKeyId)
            .doFinal(bytes, 12, bytes.size - 12)
        val original = mapper.readValue(plaintext, Original::class.java)
        val revision = PublishedCollectionRevision(original.content)
        require(active.verify(original.receipt, original.entry, accessCodeId, apiKeyId, revision.digestFor(original.entry)))
        RecordedAcknowledgment(original.entry, original.receipt, revision)
    } catch (_: GeneralSecurityException) {
        reject()
    } catch (_: IOException) {
        reject()
    } catch (_: IllegalArgumentException) {
        reject()
    }

    private fun reject(): Nothing = throw CollectionAcknowledgmentRejectedException("Invalid decision receipt")

    companion object {
        private const val MAX_LENGTH = 8 * 1024 * 1024 - 1024
        private val random = SecureRandom()
        private val mapper = JacksonSecurityConfig.hardenObjectMapper(ObjectMappers.getJsonMapper().copy())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
            .disable(DeserializationFeature.ADJUST_DATES_TO_CONTEXT_TIME_ZONE)
    }
}
