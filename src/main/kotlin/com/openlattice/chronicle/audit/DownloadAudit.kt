/*
 * Copyright (C) 2024. Chronicle.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
package com.openlattice.chronicle.audit

import com.openlattice.chronicle.auditing.AuditEventType
import com.openlattice.chronicle.auditing.AuditableEvent
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.web.servlet.HandlerInterceptor
import org.springframework.web.servlet.ModelAndView
import java.time.OffsetDateTime
import java.util.UUID

private const val PENDING = "chronicle.pendingDownloadAudit"
private class PendingDownload(val audit: AuditService, val start: AuditableEvent)

/** Record access before disclosure. A crash leaves an attempt with no claimed outcome. */
internal fun AuditService.auditDownload(block: AuditEntryBuilder.() -> Unit) {
    val start = AuditEntryBuilder().apply(block).action(AuditEventType.DOWNLOAD_STARTED).build()
    recordIntentEvent(start)
    AuditRequestContext.getCurrentRequest()?.setAttribute(PENDING, PendingDownload(this, start))
}

/** For synchronous response bodies postHandle runs after conversion. A handled exception can
 * reach afterCompletion with both a null exception and committed HTTP 200 headers. */
internal object DownloadAuditInterceptor : HandlerInterceptor {
    override fun postHandle(
        request: HttpServletRequest, response: HttpServletResponse, handler: Any, modelAndView: ModelAndView?,
    ) {
        if (request.getAttribute(PENDING) !is PendingDownload) return
        // Direct Parquet output can still be buffered when the handler returns.
        response.flushBuffer()
        finish(request, response.status in 200..299)
    }

    override fun afterCompletion(
        request: HttpServletRequest, response: HttpServletResponse, handler: Any, ex: Exception?,
    ) = finish(request, false)

    private fun finish(request: HttpServletRequest, success: Boolean) {
        val pending = request.getAttribute(PENDING) as? PendingDownload ?: return
        request.removeAttribute(PENDING)
        val event = pending.start.copy(
            eventId = UUID.randomUUID(), timestamp = OffsetDateTime.now(), eventType = AuditEventType.DOWNLOAD,
            data = pending.start.data + mapOf("success" to success, "attemptId" to pending.start.eventId.toString()),
        )
        if (success) pending.audit.recordCommittedEvent(event) else pending.audit.recordIntentEvent(event)
    }
}
