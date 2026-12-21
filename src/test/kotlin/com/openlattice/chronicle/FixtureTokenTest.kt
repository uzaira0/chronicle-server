package com.openlattice.chronicle

import com.auth0.jwt.interfaces.DecodedJWT
import com.hazelcast.core.HazelcastInstance
import com.hazelcast.map.IMap
import com.openlattice.chronicle.authorization.JwtBlocklist
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Date

class FixtureTokenTest {
    private val state = mock<IMap<String, Long>>()
    private val blocklist = JwtBlocklist(mock<HazelcastInstance>().also {
        whenever(it.getMap<String, Long>(any())).thenReturn(state)
    })
    private val deadline = Instant.parse("2026-12-21T08:24:25Z")

    private fun reusable(at: Instant, issued: Instant, expires: Instant): Boolean {
        val jwt = mock<DecodedJWT>()
        whenever(jwt.id).thenReturn("fixture-id")
        whenever(jwt.token).thenReturn("fixture-token")
        whenever(jwt.issuedAt).thenReturn(Date.from(issued))
        whenever(jwt.expiresAt).thenReturn(Date.from(expires))
        return blocklist.canReuseFixtureToken("fixture", jwt, Clock.fixed(at, ZoneOffset.UTC))
    }

    @Test fun refreshesFiveSecondsBeforeEitherDeadline() {
        val boundary = deadline.minusSeconds(5)
        for ((issued, expires) in listOf(
            deadline.minusSeconds(60) to deadline,
            deadline.minusSeconds(900) to deadline.plusSeconds(60),
        )) {
            assertTrue(reusable(boundary.minusNanos(1), issued, expires))
            assertFalse(reusable(boundary, issued, expires))
            assertFalse(reusable(deadline.minusMillis(120), issued, expires))
            assertFalse(reusable(deadline, issued, expires))
        }
    }

    @Test fun revocationPreventsReuseEvenWithTimeRemaining() {
        whenever(state["fixture-id"]).thenReturn(deadline.epochSecond)
        assertFalse(reusable(deadline.minusSeconds(30), deadline.minusSeconds(60), deadline))
    }
}
