package com.openlattice.chronicle.util

import com.openlattice.chronicle.i18n.Messages
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException
import java.lang.management.ManagementFactory
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset

// The selfhost clock contract permits this much skew.
private val SERVER_CLOCK_TOLERANCE = Duration.ofSeconds(30)

/** Startup wall time advanced by process elapsed time. This corroborates a running-process reading only. */
internal fun processClockEstimate(): OffsetDateTime = ManagementFactory.getRuntimeMXBean().let { runtime ->
    Instant.ofEpochMilli(runtime.startTime).plusMillis(runtime.uptime).atOffset(ZoneOffset.UTC)
}

/** The application agrees to expire a marker only when its wall and elapsed clocks both reach it. */
internal fun expirationCutoff(clock: Clock = Clock.systemUTC()): OffsetDateTime =
    minOf(clock.instant(), processClockEstimate().toInstant()).atOffset(ZoneOffset.UTC)

/** A mixed clock reference is unsuitable for irreversible classification of the phone's queued captures. */
internal fun requireServerClockAgreement(databaseTime: OffsetDateTime, processTime: OffsetDateTime = processClockEstimate()) {
    if (serverClocksDisagree(databaseTime, processTime)) {
        throw ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, Messages.get("error.study.deadlineClockUnavailable"))
    }
}

internal fun serverClocksDisagree(databaseTime: OffsetDateTime, processTime: OffsetDateTime): Boolean =
    Duration.between(databaseTime, processTime).abs() > SERVER_CLOCK_TOLERANCE

internal fun requireCaptureClockEvidence(disputed: Boolean) {
    if (disputed) {
        throw ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, Messages.get("error.study.captureClockReviewRequired"))
    }
}
