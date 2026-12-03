package com.openlattice.chronicle.filters

import com.openlattice.chronicle.generated.ChronicleHeaders
import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.slf4j.LoggerFactory
import org.springframework.web.filter.OncePerRequestFilter

/**
 * Names the server's release in [ChronicleHeaders.SERVER_RELEASE_HEADER] on every response, set before any later
 * filter or controller can answer, so refusals (a 400 `UPLOAD_ROW_REJECTED`, a 401, a 429) carry it too.
 *
 * The value is `RELEASE_VERSION`, the release the deployment was bundled for: the self-host release writes it into
 * docker-compose.yml, which passes it to the backend. A phone sends the rows a server refused by name once more the
 * first time it sees a release it has not seen, so a release that is absent, blank or malformed sends no header
 * rather than an empty or unusable one.
 */
public class ServerReleaseHeaderFilter(configured: String?) : OncePerRequestFilter() {
    /** The release this server names, or null when it names none. */
    public val release: String? = releaseOrNull(configured)
    private val log = LoggerFactory.getLogger(ServerReleaseHeaderFilter::class.java)

    init {
        if (release == null && !configured.isNullOrBlank()) {
            log.warn("RELEASE_VERSION is not 1-$MAX_LENGTH printable ASCII characters without spaces; " +
                "responses name no server release")
        }
    }

    override fun doFilterInternal(request: HttpServletRequest, response: HttpServletResponse, chain: FilterChain) {
        release?.let { response.setHeader(ChronicleHeaders.SERVER_RELEASE_HEADER, it) }
        chain.doFilter(request, response)
    }

    public companion object {
        public const val MAX_LENGTH: Int = 64

        /** [value] when it is 1 to [MAX_LENGTH] characters from `!` to `~`, the rule the Android client applies. */
        public fun releaseOrNull(value: String?): String? =
            value?.takeIf { it.length in 1..MAX_LENGTH && it.all { character -> character in '!'..'~' } }
    }
}
