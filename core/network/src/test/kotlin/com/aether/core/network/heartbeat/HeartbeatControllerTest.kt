package com.aether.core.network.heartbeat

import com.aether.core.network.nqe.LinkTransport
import com.aether.core.network.nqe.NetworkProfile
import com.aether.core.network.testing.SchedulerClock
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class HeartbeatControllerTest {
    @Test
    fun `base intervals per transport profile and doze`() {
        assertEquals(25_000, HeartbeatPolicy.baseInterval(NetworkProfile.UNLIMITED_WIFI, LinkTransport.WIFI, dozing = false))
        assertEquals(25_000, HeartbeatPolicy.baseInterval(NetworkProfile.STANDARD_4G, LinkTransport.WIFI, dozing = false))
        assertEquals(55_000, HeartbeatPolicy.baseInterval(NetworkProfile.STANDARD_4G, LinkTransport.CELLULAR, dozing = false))
        assertEquals(55_000, HeartbeatPolicy.baseInterval(NetworkProfile.CONSTRAINED_3G, LinkTransport.CELLULAR, dozing = false))
        assertEquals(110_000, HeartbeatPolicy.baseInterval(NetworkProfile.SURVIVAL_2G, LinkTransport.CELLULAR, dozing = false))
        assertEquals(110_000, HeartbeatPolicy.baseInterval(NetworkProfile.UNLIMITED_WIFI, LinkTransport.WIFI, dozing = true))
    }

    @Test
    fun keepAliveUsesMeasuredDelayOnlyOnScarcePaths() {
        assertEquals(25_000L, HeartbeatPolicy.relayInterval(25_000L, false, 30_000L))
        assertEquals(80_000L, HeartbeatPolicy.relayInterval(25_000L, true, 20_000L))
        assertEquals(110_000L, HeartbeatPolicy.relayInterval(25_000L, true, Long.MAX_VALUE))
        assertEquals(110_000L, HeartbeatPolicy.relayInterval(110_000L, true, 0L))
    }

    private class Env(var base: Long, var pongDelay: Long = 100, var answers: Boolean = true) : HeartbeatEnvironment {
        val pings = mutableListOf<Long>()
        var now: () -> Long = { 0 }
        override fun baseInterval() = base
        override val networkId = 1L
        override suspend fun ping(): Boolean {
            pings += now()
            delay(pongDelay)
            return answers
        }
    }

    @Test
    fun `pings only when idle and stretches with the profile`() = runTest {
        val env = Env(base = 25_000)
        env.now = { testScheduler.currentTime }
        var dead = false
        val rtts = mutableListOf<Long>()
        val clock = SchedulerClock(testScheduler)
        val hb = HeartbeatController(env, NatTimeoutProber(), clock, onDead = { dead = true }, onRtt = { rtts += it })
        val job = hb.start(this)
        runCurrent()
        // Traffic every 10 s keeps the connection busy: no pings at all.
        repeat(6) {
            advanceTimeBy(10_000)
            hb.onActivity()
        }
        assertTrue(env.pings.isEmpty())
        advanceTimeBy(25_101)
        assertEquals(1, env.pings.size)
        assertEquals(listOf(100L), rtts)
        env.base = 110_000
        advanceTimeBy(100_000)
        assertEquals(1, env.pings.size)
        advanceTimeBy(10_200)
        assertEquals(2, env.pings.size)
        assertFalse(dead)
        job.cancel()
    }

    @Test
    fun idleReceiverWaitsForOneProbeAndBoundsSilence() = runTest {
        var probes = 0
        var dead = false
        val env = object : HeartbeatEnvironment {
            override val networkId = 1L
            override fun baseInterval() = HeartbeatPolicy.WIFI_MILLIS
            override fun pongBudget(interval: Long) = HeartbeatPolicy.idleProbeBudget(interval, true)
            override suspend fun ping(): Boolean {
                probes++
                delay(if (probes == 1) 64_000L else 200_000L)
                return true
            }
        }
        assertEquals(HeartbeatPolicy.pongTimeout(25_000), HeartbeatPolicy.idleProbeBudget(25_000, false))
        val hb = HeartbeatController(env, NatTimeoutProber(), SchedulerClock(testScheduler), onDead = { dead = true })
        hb.start(this)
        advanceTimeBy(90_000)
        assertFalse(dead)
        assertEquals(1, probes)
        advanceTimeBy(134_001)
        assertEquals(2, probes)
        assertTrue(dead)
    }

    @Test
    fun constrainedHttp3HasOneProbeAndADeadlineEvenWithContinualProgress() = runTest {
        val budget = HeartbeatPolicy.streamBudget(120_000L, "h3", true, true)
        assertEquals(220_000L, budget)
        assertEquals(budget, HeartbeatPolicy.streamBudget(120_000L, "aether-relay/1", true, true))
        assertEquals(budget, HeartbeatPolicy.streamBudget(120_000L, "WEBSOCKET", true, true))
        assertEquals(20_000L, HeartbeatPolicy.streamBudget(20_000L, "WEBSOCKET", false, true))
        assertEquals(120_000L, HeartbeatPolicy.streamBudget(120_000L, "h2", true, true))
        assertEquals(120_000L, HeartbeatPolicy.streamBudget(120_000L, "h3", true, false))
        assertEquals(20_000L, HeartbeatPolicy.streamBudget(20_000L, "h3", false, true))
        assertEquals(budget, HeartbeatPolicy.streamBudget(110_000L, "aether-relay-rs/2", false, true))
        assertEquals(20_000L, HeartbeatPolicy.streamBudget(20_000L, "aether-relay-rs/2", false, false))
        for (progress in listOf(false, true)) {
            var probes = 0
            var dead = false
            val env = object : HeartbeatEnvironment {
                override val networkId = 1L
                override fun baseInterval() = 25_000L
                override fun pongBudget(interval: Long) = budget
                override fun allowFinalWindow() = true
                override fun inboundProgress(window: Long) = progress
                override suspend fun ping(): Boolean {
                    probes++
                    delay(400_000)
                    return true
                }
            }
            val hb = HeartbeatController(env, NatTimeoutProber(), SchedulerClock(testScheduler), onDead = { dead = true })
            hb.start(this)
            advanceTimeBy(245_001)
            assertEquals(!progress, dead)
            advanceTimeBy(110_000)
            assertTrue(dead)
            assertEquals(1, probes)
        }
    }

    @Test
    fun onlyVisibleConstrainedDedicatedStreamsGetExtendedProgressBudget() {
        for (protocol in listOf("h3", "aether-relay/1", "aether-relay-rs/2")) {
            assertTrue(HeartbeatPolicy.extendOnProgress(protocol, constrained = true, visible = true))
            assertFalse(HeartbeatPolicy.extendOnProgress(protocol, constrained = false, visible = true))
            assertFalse(HeartbeatPolicy.extendOnProgress(protocol, constrained = true, visible = false))
        }
        assertFalse(HeartbeatPolicy.extendOnProgress("WEBSOCKET", constrained = true, visible = true))
    }

    @Test
    fun progressingDedicatedStreamGetsOneMoreFullWindowWithoutAnotherProbe() = runTest {
        var probes = 0
        var dead = false
        val env = object : HeartbeatEnvironment {
            override val networkId = 1L
            override fun baseInterval() = 25_000L
            override fun pongBudget(interval: Long) = 220_000L
            override fun extendedProgressBudget() = true
            override fun inboundProgress(window: Long) = true
            override suspend fun ping(): Boolean {
                probes++
                delay(500_000)
                return true
            }
        }
        val hb = HeartbeatController(env, NatTimeoutProber(), SchedulerClock(testScheduler), onDead = { dead = true })
        hb.start(this)
        advanceTimeBy(355_001)
        assertEquals(false, dead)
        advanceTimeBy(110_000)
        assertTrue(dead)
        assertEquals(1, probes)
    }

    @Test
    fun scarceProgressCanSaveTheSameProbeButCannotRenewForever() = runTest {
        for (secondFrame in listOf(false, true)) {
            var probes = 0
            var observations = 0
            var dead = false
            val env = object : HeartbeatEnvironment {
                override val networkId = 1L
                override fun baseInterval() = 25_000L
                override fun pongBudget(interval: Long) = 120_000L
                override fun allowFinalWindow() = true
                override fun inboundProgress(window: Long) = ++observations == 1 || secondFrame
                override suspend fun ping(): Boolean {
                    probes++
                    delay(400_000)
                    return true
                }
            }
            val hb = HeartbeatController(env, NatTimeoutProber(), SchedulerClock(testScheduler), onDead = { dead = true })
            hb.start(this)
            advanceTimeBy(265_001)
            assertEquals(!secondFrame, dead)
            advanceTimeBy(90_000)
            assertTrue(dead)
            assertEquals(1, probes)
            assertEquals(2, observations)
        }
    }

    @Test
    fun inboundProgressBuysOneWindowOnTheSameProbe() = runTest {
        var dead = false
        var attempts = 0
        val env = object : HeartbeatEnvironment {
            override val networkId = 1L
            override fun baseInterval() = 25_000L
            override fun inboundProgress(window: Long) = true
            override suspend fun ping(): Boolean {
                attempts++
                delay(60_000)
                return true
            }
        }
        val hb = HeartbeatController(env, NatTimeoutProber(), SchedulerClock(testScheduler), onDead = { dead = true })
        hb.start(this)
        advanceTimeBy(35_000)
        assertFalse(dead)
        advanceTimeBy(10_000)
        assertTrue(dead)
        assertEquals(1, attempts)
    }

    @Test
    fun inboundFrameAllowsOneBudgetUpdateWhileAnExistingProbeIsSlow() = runTest {
        var dead = false
        var probes = 0
        var estimates = 0
        val env = object : HeartbeatEnvironment {
            override val networkId = 1L
            override fun baseInterval() = 25_000L
            override fun pongBudget(interval: Long) = if (++estimates == 1) 8_000L else 120_000L
            override fun inboundProgress(window: Long) = true
            override suspend fun ping(): Boolean {
                probes++
                delay(65_000)
                return true
            }
        }
        val hb = HeartbeatController(env, NatTimeoutProber(), SchedulerClock(testScheduler), onDead = { dead = true })
        val job = hb.start(this)
        advanceTimeBy(90_001)
        assertFalse(dead)
        assertEquals(1, probes)
        assertEquals(2, estimates)
        job.cancel()
    }

    @Test
    fun constrainedProbeRemainsBoundedWithoutProgress() = runTest {
        var dead = false
        val env = object : HeartbeatEnvironment {
            override val networkId = 1L
            override fun baseInterval() = 25_000L
            override fun pongBudget(interval: Long) = 120_000L
            override suspend fun ping(): Boolean {
                delay(200_000)
                return true
            }
        }
        val hb = HeartbeatController(env, NatTimeoutProber(), SchedulerClock(testScheduler), onDead = { dead = true })
        hb.start(this)
        advanceTimeBy(144_999)
        assertFalse(dead)
        advanceTimeBy(2)
        assertTrue(dead)
    }

    @Test
    fun `missing pong declares the connection dead`() = runTest {
        val env = Env(base = 55_000, pongDelay = 60_000)
        var dead = false
        val hb = HeartbeatController(env, NatTimeoutProber(), SchedulerClock(testScheduler), onDead = { dead = true })
        hb.start(this)
        advanceTimeBy(55_000 + HeartbeatPolicy.pongTimeout(55_000) + 1)
        assertTrue(dead)
    }

    @Test
    fun `nat prober shortens after idle deaths and grows back cautiously`() {
        val prober = NatTimeoutProber(growAfter = 3)
        assertEquals(55_000, prober.interval(1, 55_000))
        prober.onIdleDeath(networkId = 1, base = 55_000, idleMillis = 40_000)
        assertEquals(32_000, prober.interval(1, 55_000))
        assertEquals(55_000, prober.interval(2, 55_000), "other networks are unaffected")
        repeat(3) { prober.onHealthyIdle(1, 55_000, 32_000) }
        assertEquals(35_200, prober.interval(1, 55_000))
        repeat(30) { prober.onHealthyIdle(1, 55_000, 40_000) }
        assertEquals(36_000, prober.interval(1, 55_000), "never above 90% of the idle gap that killed the NAT mapping")
        prober.onIdleDeath(1, 55_000, 5_000)
        assertEquals(36_000, prober.interval(1, 55_000), "deaths shorter than the minimum interval are not NAT timeouts")
        prober.onIdleDeath(1, 55_000, 16_000)
        assertEquals(HeartbeatPolicy.MIN_MILLIS, prober.interval(1, 55_000))
    }

    @Test
    fun `connection loss while idle on a live network teaches the prober`() = runTest {
        val env = Env(base = 55_000)
        val prober = NatTimeoutProber()
        val hb = HeartbeatController(env, prober, SchedulerClock(testScheduler), onDead = {})
        hb.onActivity()
        advanceTimeBy(30_000)
        hb.onConnectionLost(networkStillUp = true)
        assertEquals(24_000, hb.interval())
        hb.onConnectionLost(networkStillUp = false)
        assertEquals(24_000, hb.interval())
    }
}
