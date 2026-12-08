package com.openlattice.chronicle.configuration

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Base64

@JsonIgnoreProperties(ignoreUnknown = true)
public data class ChronicleJwtClientConfiguration(
    val audience: String,
    val base64EncodedSecret: Boolean = false,
    val issuer: String,
    val jwkSetUri: String? = null,
    val secret: String = "",
    // The server both issues and verifies these tokens, so a shared HMAC key is the whole scheme: no
    // public-key signature for a quantum computer to forge. HS512 by default (SHA-512 output).
    val signingAlgorithm: String = "HS512",
    val testingTokenIssuer: Boolean = true,
    val previousSecret: String = "",
    val previousSecretExpiresAt: Long = 0,
) {
    public fun secretBytes(value: String = secret): ByteArray = if (base64EncodedSecret) {
        Base64.getUrlDecoder().decode(value)
    } else {
        value.toByteArray(StandardCharsets.UTF_8)
    }

    public fun keyId(value: String = secret): String = MessageDigest.getInstance("SHA-256")
        .digest(secretBytes(value)).take(16).joinToString("") { "%02x".format(it) }

    /**
     * The HMAC this key signs and verifies with: [signingAlgorithm], or, when the key is shorter than that
     * algorithm's output, the strongest HMAC the key is long enough for. RFC 7518 section 3.2 requires an
     * HS-n key of at least n bits and Nimbus refuses a shorter one, so a 44-character JWT_SECRET from a
     * release up to 2026.12.7 keeps signing HS256 (still a 256-bit key) and the deployment moves to HS512
     * at its next `./chronicle rotate-secret jwt`, which writes a 128-character key. During that rotation's
     * overlap the previous key keeps its own algorithm. A key under 256 bits keeps the configured name and
     * fails at the decoder, as before.
     */
    public fun macAlgorithm(value: String = secret): String {
        val configured = signingAlgorithm.trim().uppercase()
        val configuredBits = configured.removePrefix("HS").toIntOrNull() ?: return configured
        val keyBits = secretBytes(value).size * Byte.SIZE_BITS
        return HMAC_BITS.firstOrNull { it <= configuredBits && it <= keyBits }?.let { "HS$it" } ?: configured
    }

    private companion object {
        val HMAC_BITS = listOf(512, 384, 256)
    }
}
