package com.openlattice.chronicle.util

import jakarta.servlet.http.HttpServletRequest
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken

/**
 * The only way a client IP address may be logged or stored.
 *
 * Participants' IP addresses are never recorded: the app, enrollment, form links and the reviewer
 * bootstrap all reach the server without a dashboard token, and every such request gets nothing.
 * Staff IPs are recorded by default unless the operator sets [RECORD_STAFF_IP_ENV]=false, as a keyed
 * fingerprint that cannot be reversed without the deployment secret. A rate-limit refusal names its
 * client by [rateLimitReference], keyed by a random key that lives only in this process's memory.
 * ClientIpPrivacyGuardTest fails the build on any other path.
 */
public object ClientIpRecord {
    /** Written wherever an IP is not recorded. */
    public const val WITHHELD: String = "ip:[withheld]"

    /** Operator switch for staff IP references; on by default. */
    public const val RECORD_STAFF_IP_ENV: String = "CHRONICLE_RECORD_STAFF_IP"

    @JvmStatic
    @Volatile
    internal var recordStaffIp: Boolean = !System.getenv(RECORD_STAFF_IP_ENV).equals("false", ignoreCase = true)

    /** Prefix of [rateLimitReference]. [isReference] rejects it, so a per-run reference is never persisted. */
    public const val RUN_REFERENCE_PREFIX: String = "ip-run"

    private val reference = Regex("^ip:[0-9a-f]{12}$")

    /**
     * Random for each server process, held only in memory and never written or derived from the deployment secret.
     * Once the process exits nobody can test an address against a logged [rateLimitReference].
     */
    private val runKey: ByteArray = LogSanitizer.fingerprintKey(null)

    /**
     * Names the client of a rate-limited request in the 429 log line, for every caller including participants: the same
     * address gives the same reference for the life of this server process, so one burst reads as one client, but a
     * reference cannot be linked to the address after the process exits, to the same address in another run, or to a
     * [staffReference]. Only RateLimitFilter calls it (lint/privacy, ClientIpPrivacyGuardTest); never persist it.
     */
    @JvmStatic
    public fun rateLimitReference(clientIp: String): String =
        LogSanitizer.keyedFingerprint(runKey, clientIp, RUN_REFERENCE_PREFIX)

    /** Keyed reference for a dashboard request when recording is on; otherwise null. */
    @JvmStatic
    public fun staffReference(request: HttpServletRequest?): String? =
        if (recordStaffIp && request != null && isStaffRequest()) staffSurfaceReference(request) else null

    /** [staffReference], or [WITHHELD] for a log line. */
    @JvmStatic
    public fun logReference(request: HttpServletRequest?): String = staffReference(request) ?: WITHHELD

    /**
     * Keyed reference regardless of authentication, for the few endpoints only staff or an attacker
     * ever reach: dashboard login, token refresh, and honey-token hits. The guard test limits its
     * callers to those files. [WITHHELD] unless staff IP recording is on.
     */
    @JvmStatic
    public fun staffSurfaceReference(request: HttpServletRequest): String =
        if (recordStaffIp) {
            LogSanitizer.stableFingerprint(ClientIpResolver.resolve(request), prefix = "ip")
        } else {
            WITHHELD
        }

    /** True only for a keyed reference; anything else must not be persisted. */
    @JvmStatic
    public fun isReference(value: String?): Boolean = value != null && reference.matches(value)

    private fun isStaffRequest(): Boolean =
        SecurityContextHolder.getContext().authentication is JwtAuthenticationToken
}
