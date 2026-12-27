package com.aether.core.network.nqe

import com.aether.core.network.testing.SchedulerClock
import java.io.IOException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class ActiveRttProberTest {
    private val link = LinkSnapshot(
        networkId = 1,
        available = true,
        validated = true,
        notMetered = true,
        transport = LinkTransport.WIFI,
        downstreamKbps = 10_000,
        upstreamKbps = 2_000,
    )

    @Test
    fun `a successful probe records its round trip`() = runTest {
        val nqe = NetworkQualityEstimator(SchedulerClock(testScheduler)).apply { onLinkChanged(link) }
        val prober = ActiveRttProber(nqe, { delay(120); true }, SchedulerClock(testScheduler))
        assertEquals(120L, prober.probeOnce())
        assertEquals(120.0, nqe.metrics.value.rttMillis)
        assertNull(nqe.metrics.value.lossRatio, "one outcome is not enough for a loss ratio")
    }

    @Test
    fun `failures, exceptions and timeouts count as loss`() = runTest {
        val nqe = NetworkQualityEstimator(SchedulerClock(testScheduler)).apply { onLinkChanged(link) }
        var mode = 0
        val probe = RttProbe {
            when (mode) {
                0 -> false
                1 -> throw IOException("reset")
                else -> {
                    delay(10_000)
                    true
                }
            }
        }
        val prober = ActiveRttProber(nqe, probe, SchedulerClock(testScheduler), timeoutMillis = 5_000)
        assertNull(prober.probeOnce())
        mode = 1
        assertNull(prober.probeOnce())
        mode = 2
        assertNull(prober.probeOnce())
        mode = 0
        repeat(5) { assertNull(prober.probeOnce()) }
        assertEquals(1.0, nqe.metrics.value.lossRatio)
        assertNull(nqe.metrics.value.rttMillis)
    }

    @Test
    fun `the loop probes only while no fresh sample exists`() = runTest {
        val nqe = NetworkQualityEstimator(SchedulerClock(testScheduler)).apply { onLinkChanged(link) }
        var probes = 0
        val prober = ActiveRttProber(nqe, { probes++; true }, SchedulerClock(testScheduler), intervalMillis = 1_000)
        val job = prober.start(backgroundScope)
        testScheduler.runCurrent()
        assertEquals(1, probes)
        testScheduler.advanceTimeBy(29_500)
        testScheduler.runCurrent()
        assertEquals(1, probes, "a fresh RTT sample suppresses probes")
        testScheduler.advanceTimeBy(1_600)
        testScheduler.runCurrent()
        assertEquals(2, probes)
        job.cancel()
    }

    @Test
    fun `nothing is probed while the app is in the background`() = runTest {
        val nqe = NetworkQualityEstimator(SchedulerClock(testScheduler)).apply { onLinkChanged(link) }
        var probes = 0
        val visible = MutableStateFlow(false)
        val job = ActiveRttProber(nqe, { probes++; false }, SchedulerClock(testScheduler), intervalMillis = 1_000)
            .start(this, visible)
        advanceTimeBy(10_000)
        assertEquals(0, probes)
        visible.value = true
        advanceTimeBy(1_500)
        assertEquals(2, probes)
        visible.value = false
        advanceTimeBy(10_000)
        assertEquals(2, probes)
        job.cancel()
    }
}
