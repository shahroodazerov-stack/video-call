package com.aether.core.network.retry

import com.aether.core.common.time.FakeClock
import kotlin.random.Random
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class BackoffAndBreakerTest {
    @Test
    fun `decorrelated jitter stays within 500ms and 60s, grows and resets`() {
        val backoff = DecorrelatedJitterBackoff(random = Random(7))
        val delays = List(40) { backoff.next() }
        assertTrue(delays.all { it in 500..60_000 })
        assertTrue(delays.take(3).all { it <= 13_500 }, "growth is bounded by 3x per step")
        assertTrue(delays.drop(10).any { it > 20_000 }, "long outages back off towards the cap")
        assertEquals(40, backoff.attempts)
        backoff.reset()
        assertEquals(0, backoff.attempts)
        assertTrue(backoff.next() <= 1_500)
    }

    @Test
    fun `jitter decorrelates clients`() {
        val a = DecorrelatedJitterBackoff(random = Random(1))
        val b = DecorrelatedJitterBackoff(random = Random(2))
        val sa = List(8) { a.next() }
        val sb = List(8) { b.next() }
        assertTrue(sa != sb)
    }

    @Test
    fun `breaker opens after the threshold, half-opens for one trial and doubles on failure`() {
        val clock = FakeClock()
        val breaker = CircuitBreaker(clock, failureThreshold = 3, openMillis = 1_000, maxOpenMillis = 3_000)
        repeat(2) {
            assertTrue(breaker.tryAcquire())
            breaker.onFailure()
        }
        assertEquals(CircuitBreaker.State.CLOSED, breaker.state())
        breaker.onFailure()
        assertEquals(CircuitBreaker.State.OPEN, breaker.state())
        assertFalse(breaker.tryAcquire())
        assertEquals(1_000, breaker.remainingOpenMillis())

        clock.advanceBy(1_000)
        assertEquals(CircuitBreaker.State.HALF_OPEN, breaker.state())
        assertTrue(breaker.tryAcquire())
        assertFalse(breaker.tryAcquire(), "only one trial in half-open")
        breaker.onFailure()
        assertEquals(2_000, breaker.remainingOpenMillis())
        clock.advanceBy(2_000)
        assertTrue(breaker.tryAcquire())
        breaker.onFailure()
        assertEquals(3_000, breaker.remainingOpenMillis(), "capped")

        clock.advanceBy(3_000)
        assertTrue(breaker.tryAcquire())
        breaker.onSuccess()
        assertEquals(CircuitBreaker.State.CLOSED, breaker.state())
        breaker.trip(60_000)
        assertEquals(3_000, breaker.remainingOpenMillis(), "server hints are clamped to the max")
    }

    @Test
    fun `a released half-open trial does not wedge the breaker`() {
        val clock = FakeClock()
        val breaker = CircuitBreaker(clock, failureThreshold = 1, openMillis = 1_000)
        breaker.onFailure()
        clock.advanceBy(1_000)
        assertTrue(breaker.tryAcquire())
        breaker.release()
        assertEquals(CircuitBreaker.State.HALF_OPEN, breaker.state())
        assertTrue(breaker.tryAcquire(), "the trial is available again")
    }
}
