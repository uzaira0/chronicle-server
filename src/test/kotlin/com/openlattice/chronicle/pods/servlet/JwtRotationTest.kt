package com.openlattice.chronicle.pods.servlet

import com.auth0.jwt.JWT
import com.auth0.jwt.algorithms.Algorithm
import com.geekbeast.mappers.mappers.ObjectMappers
import com.openlattice.chronicle.ScopedLogCapture
import com.openlattice.chronicle.configuration.ChronicleAuthConfiguration
import com.openlattice.chronicle.configuration.ChronicleAuthUser
import com.openlattice.chronicle.configuration.ChronicleJwtClientConfiguration
import com.openlattice.chronicle.configuration.RequestHardeningFilters
import com.openlattice.chronicle.users.ConfiguredUserListingService
import org.apache.logging.log4j.Level
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito
import org.springframework.security.oauth2.jwt.JwtException
import java.time.Instant
import java.util.Base64

class JwtRotationTest {
    // At least 64 bytes each, so both keys are HS512 keys (RFC 7518 section 3.2).
    private val current = "current-rotation-test-secret-0123456789012345678901234567890123456789"
    private val previous = "previous-rotation-test-secret-0123456789012345678901234567890123456789"

    private fun config(expires: Long = Instant.now().epochSecond + 600): ChronicleJwtClientConfiguration =
        ObjectMappers.getJsonMapper().readValue(
            """{"issuer":"https://rotation.test","audience":"dashboard","secret":"$current",
                "previousSecret":"$previous","previousSecretExpiresAt":$expires} """,
            ChronicleJwtClientConfiguration::class.java,
        )

    private fun pod(config: ChronicleJwtClientConfiguration, retiredAlgorithm: String = "") = ChronicleServerSecurityPod(
        ChronicleAuthConfiguration(configurations = setOf(config)),
        Mockito.mock(RequestHardeningFilters::class.java), false, "", retiredAlgorithm,
    )

    private fun decoder(config: ChronicleJwtClientConfiguration) = pod(config).jwtDecoder()

    private fun token(secret: String, kid: String? = null, audience: String = "dashboard"): String = JWT.create()
        .withKeyId(kid)
        .withSubject("researcher")
        .withIssuer("https://rotation.test")
        .withAudience(audience)
        .withExpiresAt(Instant.now().plusSeconds(3600))
        .sign(Algorithm.HMAC512(secret))

    @Test fun legacyTokensSurviveRoutineRotationOnlyUntilTheOverlapExpires() {
        assertEquals("researcher", decoder(config()).decode(token(previous)).subject)
        assertThrows(JwtException::class.java) { decoder(config(Instant.now().epochSecond - 1)).decode(token(previous)) }
        assertThrows(JwtException::class.java) { decoder(config(0)).decode(token(previous)) }
        assertEquals("researcher", decoder(config(0)).decode(token(current)).subject)
        assertThrows(JwtException::class.java) { decoder(config()).decode(token(previous, audience = "foreign")) }
        assertThrows(JwtException::class.java) { decoder(config()).decode(token(current, "unknown")) }
    }

    @Test fun issuerUsesStableKeyIdsAndTheVerifierSelectsThePreviousKey() {
        val config = config()
        val issued = issue(config)
        val kid = JWT.decode(issued).keyId
        assertNotNull(kid)
        assertEquals(kid, JWT.decode(issue(config)).keyId)
        assertEquals("researcher", decoder(config).decode(issued).subject)
        val oldToken = issue(config, previous)
        assertEquals("researcher", decoder(config).decode(oldToken).subject)
        assertThrows(JwtException::class.java) { decoder(config(0)).decode(oldToken) }
    }

    @Test fun base64ConfigurationUsesTheSameKeyBytesForSigningAndVerification() {
        val client = ChronicleJwtClientConfiguration(
            issuer = "https://rotation.test", audience = "dashboard", base64EncodedSecret = true,
            secret = Base64.getUrlEncoder().encodeToString(current.toByteArray()),
        )
        val issued = issue(client)
        assertEquals("HS512", JWT.decode(issued).algorithm)
        assertEquals("researcher", decoder(client).decode(issued).subject)
    }

    @Test fun previousKeyExpiresWithoutRestartingTheDecoder() {
        val expiry = Instant.now().epochSecond + 2
        val running = decoder(config(expiry))
        val old = token(previous)
        assertEquals("researcher", running.decode(old).subject)
        while (Instant.now().epochSecond < expiry) Thread.sleep(25)
        assertThrows(JwtException::class.java) { running.decode(old) }
    }

    @Test fun configuredHmacAlgorithmOwnsSigningVerificationAndOverlap() {
        for (name in listOf("HS256", "HS384")) {
            val client = config().copy(signingAlgorithm = name, secret = current.repeat(2), previousSecret = previous.repeat(2))
            val active = decoder(client)
            // token() signs HS512; a decoder configured for another HMAC refuses it.
            assertThrows(JwtException::class.java) { active.decode(token(client.secret)) }
            val issued = issue(client)
            assertEquals(name, JWT.decode(issued).algorithm)
            assertEquals("researcher", active.decode(issued).subject)
            val old = issue(client, client.previousSecret)
            assertEquals("researcher", active.decode(old).subject)
            assertThrows(JwtException::class.java) { decoder(client.copy(previousSecretExpiresAt = 0)).decode(old) }
        }
    }

    private fun issue(client: ChronicleJwtClientConfiguration, secret: String = client.secret): String {
        val auth = ChronicleAuthConfiguration(configurations = setOf(client.copy(secret = secret)), users = setOf(
            ChronicleAuthUser(id = "researcher", email = "researcher@rotation.test"),
        ))
        return requireNotNull(ConfiguredUserListingService(auth, 10).issueDashboardToken("researcher"))
    }

    private fun signed(client: ChronicleJwtClientConfiguration, algorithm: Algorithm): String = JWT.create()
        .withKeyId(client.keyId()).withSubject("researcher").withIssuer("https://rotation.test")
        .withAudience("dashboard").withExpiresAt(Instant.now().plusSeconds(600)).sign(algorithm)

    @Test fun dashboardTokensAreHs512WithA64ByteKeyAndTheHeaderCannotChooseAWeakerHmac() {
        val client = ChronicleJwtClientConfiguration(issuer = "https://rotation.test", audience = "dashboard", secret = current)
        val issued = issue(client)
        assertEquals("HS512", JWT.decode(issued).algorithm)
        assertEquals("researcher", decoder(client).decode(issued).subject)
        assertThrows(JwtException::class.java) { decoder(client).decode(signed(client, Algorithm.HMAC256(current))) }
    }

    /**
     * Setup up to 2026.12.7 wrote a 44-character JWT_SECRET with HS256. HS512 needs a 64-byte key, so that key
     * keeps signing HS256 (no forced secret change on upgrade, no lost sessions), and the next routine
     * `./chronicle rotate-secret jwt` (128 hex characters) moves signing to HS512 while the old key's sessions
     * last out the overlap under HS256.
     */
    @Test fun aShortLegacyKeyKeepsHs256UntilRotationWritesAnHs512Key() {
        val legacy = Base64.getEncoder().encodeToString(ByteArray(32) { it.toByte() })
        val before = ChronicleJwtClientConfiguration(issuer = "https://rotation.test", audience = "dashboard", secret = legacy)
        assertEquals("HS256", before.macAlgorithm())
        val session = issue(before)
        assertEquals("HS256", JWT.decode(session).algorithm)
        assertEquals("researcher", decoder(before).decode(session).subject)
        assertThrows(JwtException::class.java) { decoder(before).decode(signed(before, Algorithm.HMAC512(legacy))) }

        val rotated = before.copy(secret = "ab".repeat(64), previousSecret = legacy,
            previousSecretExpiresAt = Instant.now().epochSecond + 600)
        assertEquals("HS512", JWT.decode(issue(rotated)).algorithm)
        assertEquals("researcher", decoder(rotated).decode(issue(rotated)).subject)
        assertEquals("researcher", decoder(rotated).decode(session).subject)
        assertThrows(JwtException::class.java) { decoder(rotated.copy(previousSecretExpiresAt = 0)).decode(session) }
    }

    /** A deployment from 2026.12.7 or earlier that set JWT_ALGORITHM=RS256 stays up on HMAC and logs why. */
    @Test fun aDeploymentThatStillAsksForRs256StaysUpOnHmacAndWarns() {
        val warnings = ScopedLogCapture(ChronicleServerSecurityPod::class.java, Level.WARN).use { capture ->
            val decoder = pod(config(), retiredAlgorithm = "RS256").jwtDecoder()
            assertEquals("researcher", decoder.decode(token(current)).subject)
            capture.messages.toList()
        }
        assertTrue(warnings.toString(), warnings.any { "RS256 signing was removed" in it && "sign in again" in it })
        for (accepted in listOf("", "HS256", " hs512 ")) {
            val quiet = ScopedLogCapture(ChronicleServerSecurityPod::class.java, Level.WARN).use { capture ->
                pod(config(), retiredAlgorithm = accepted)
                capture.messages.toList()
            }
            assertTrue(quiet.toString(), quiet.none { "RS256" in it })
        }
    }
}
