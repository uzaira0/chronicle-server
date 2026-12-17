package com.openlattice.chronicle.util

import com.openlattice.chronicle.i18n.Messages
import jakarta.servlet.http.HttpServletRequest
import java.util.UUID
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException

// Chronicle issues quoted decimal revisions and SHA-256 digests. The self-host Caddy encode
// handler turns "113" into "113-gzip". Only that spelling maps back to the origin revision.
private val STRONG_REVISION = Regex("\"(0|[1-9][0-9]{0,18}|[a-f0-9]{64})(?:-gzip)?\"")

/** Only for If-Match. Conditional GET uses weak comparison. */
internal fun normalizeEntityTag(value: String): String? =
    STRONG_REVISION.matchEntire(value.trim(' ', '\t'))?.groupValues?.get(1)

/** A repeated header must not look like a single issued tag just because its first value matches. */
internal fun HttpServletRequest.ifMatchHeader(): String? =
    getHeaders(HttpHeaders.IF_MATCH).toList().takeIf { it.isNotEmpty() }?.joinToString(",")

internal class WildcardPreconditionRefused : ResponseStatusException(
    HttpStatus.BAD_REQUEST, Messages.get("error.study.settingsRevisionRequired"),
) {
    val problem = mapOf(
        "type" to "tag:chronicle.internal,2026:PRECONDITION_WILDCARD_REFUSED",
        "status" to statusCode.value(),
        "title" to HttpStatus.BAD_REQUEST.reasonPhrase,
        "detail" to requireNotNull(reason),
        "instance" to "urn:uuid:${UUID.randomUUID()}",
    )
}
