package com.openlattice.chronicle.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Duration
import java.util.concurrent.Semaphore

class ConsentCopyWaitTest {
    private var now = 0L
    private val pauses = mutableListOf<Duration>()
    private fun waiting(waiters: Semaphore = Semaphore(16)) = ConsentCopyWait(
        limit = Duration.ofSeconds(20), interval = Duration.ofMillis(200), waiters = waiters,
        nanoTime = { now }, pause = { pauses += it; now += it.toNanos() },
    )

    @Test
    fun `a durable copy answers at the next check`() {
        var calls = 0
        assertEquals("issued", waiting().await { if (++calls < 4) throw ConsentCopyPending() else "issued" })
        assertEquals(4, calls)
        assertEquals(Duration.ofMillis(600), Duration.ofNanos(now))
    }

    @Test
    fun `a copy still pending at the limit ends with the same 503`() {
        var calls = 0
        assertThrows(ConsentCopyPending::class.java) { waiting().await<String> { calls++; throw ConsentCopyPending() } }
        assertEquals(Duration.ofSeconds(20), Duration.ofNanos(now))
        assertEquals(101, calls)
    }

    @Test
    fun `no waiter left answers 503 at once and other failures are not retried`() {
        val full = Semaphore(0)
        var calls = 0
        assertThrows(ConsentCopyPending::class.java) { waiting(full).await<String> { calls++; throw ConsentCopyPending() } }
        assertEquals(1, calls)
        assertTrue(pauses.isEmpty())
        val refused = IllegalStateException("refused")
        assertSame(refused, assertThrows(IllegalStateException::class.java) { waiting().await<String> { throw refused } })
        val waiters = Semaphore(1)
        assertEquals("issued", waiting(waiters).await { if (pauses.isEmpty()) throw ConsentCopyPending() else "issued" })
        assertEquals(1, waiters.availablePermits())
    }
}
