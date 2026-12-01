package com.openlattice.chronicle.util

import java.lang.management.ManagementFactory
import java.time.Clock
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset

/** Startup wall time advanced by process elapsed time. This corroborates a running-process reading only. */
internal fun processClockEstimate(): OffsetDateTime = ManagementFactory.getRuntimeMXBean().let { runtime ->
    Instant.ofEpochMilli(runtime.startTime).plusMillis(runtime.uptime).atOffset(ZoneOffset.UTC)
}

/** The application agrees to expire a marker only when its wall and elapsed clocks both reach it. */
internal fun expirationCutoff(clock: Clock = Clock.systemUTC()): OffsetDateTime =
    minOf(clock.instant(), processClockEstimate().toInstant()).atOffset(ZoneOffset.UTC)
