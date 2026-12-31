package com.aether.core.webrtc.degradation

import com.aether.core.webrtc.net.CallNetworkProfile
import com.aether.core.webrtc.stats.LinkMetrics
import com.aether.core.webrtc.stats.LinkMetricsTracker
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class AudioFirstDegradationFsmTest {
    private fun metrics(t: Long, bps: Long, loss: Double = 0.0, rtt: Double? = null) = LinkMetrics(
        timestampMs = t,
        availableOutgoingBps = bps,
        uplinkLossFraction = loss,
        downlinkLossFraction = 0.0,
        sendBps = 0,
        receiveBps = 0,
        audioSendBps = 0,
        roundTripTimeMs = rtt,
        jitterMs = null,
    )

    /** Feeds one sample per second; returns the phase after each sample. */
    private fun run(fsm: AudioFirstDegradationFsm, bpsPerSecond: List<Long>, startSecond: Int = 0): List<DegradationPhase> =
        bpsPerSecond.mapIndexed { i, bps -> fsm.onMetrics(metrics((startSecond + i) * 1_000L, bps)).phase }

    @Test
    fun `stays in video on a healthy 4G link`() {
        val fsm = AudioFirstDegradationFsm()
        val phases = run(fsm, List(60) { 2_000_000L })
        assertTrue(phases.all { it == DegradationPhase.VIDEO })
        assertNull(fsm.state.pill)
    }

    @Test
    fun `pauses video after exactly 3 s below 33 kbps`() {
        val fsm = AudioFirstDegradationFsm()
        val phases = run(fsm, listOf(500_000L, 25_000, 25_000, 25_000, 25_000))
        assertEquals(
            listOf(
                DegradationPhase.VIDEO,
                DegradationPhase.DEGRADING,
                DegradationPhase.DEGRADING,
                DegradationPhase.DEGRADING,
                DegradationPhase.AUDIO_FIRST,
            ),
            phases,
        )
        val state = fsm.state
        assertFalse(state.videoAllowed)
        assertTrue(state.protectAudio)
        assertEquals("Weak signal · Voice prioritized", state.pill)
        assertEquals(AudioOnlyReason.WEAK_SIGNAL, state.reason)
        assertEquals(4_000L, state.sinceMs)
    }

    @Test
    fun `a low estimate alone does not cost the picture while packets still arrive in time`() {
        val fsm = AudioFirstDegradationFsm()
        repeat(60) { fsm.onMetrics(metrics(it * 1_000L, 25_000, rtt = 200.0)) }
        assertEquals(DegradationPhase.VIDEO, fsm.state.phase)
        repeat(5) { fsm.onMetrics(metrics(60_000L + it * 1_000L, 25_000, rtt = 1_500.0)) }
        assertEquals(DegradationPhase.AUDIO_FIRST, fsm.state.phase, "they wait in line")
        val hopeless = AudioFirstDegradationFsm()
        repeat(5) { hopeless.onMetrics(metrics(it * 1_000L, 8_000, rtt = 200.0)) }
        assertEquals(DegradationPhase.AUDIO_FIRST, hopeless.state.phase)
    }

    @Test
    fun `a single good sample during the hold cancels degradation`() {
        val fsm = AudioFirstDegradationFsm()
        val phases = run(fsm, listOf(25_000L, 25_000, 200_000, 25_000, 25_000, 25_000))
        assertEquals(DegradationPhase.VIDEO, phases[2])
        assertEquals(DegradationPhase.DEGRADING, phases[5])
    }

    @Test
    fun `restores video only after 5 s above 60 kbps`() {
        val fsm = AudioFirstDegradationFsm()
        run(fsm, List(5) { 25_000L })
        assertEquals(DegradationPhase.AUDIO_FIRST, fsm.state.phase)
        val phases = run(fsm, List(7) { 400_000L }, startSecond = 5)
        assertEquals(DegradationPhase.RECOVERING, phases[0])
        assertEquals(DegradationPhase.RECOVERING, phases[4])
        assertEquals(DegradationPhase.VIDEO, phases[5])
        assertTrue(fsm.state.videoAllowed)
        assertNull(fsm.state.pill)
    }

    @Test
    fun `a link that only carries voice is tried with video again, less often each time`() {
        val fsm = AudioFirstDegradationFsm()
        // The estimate never rises by itself: every trial fails.
        val phases = run(fsm, List(200) { 25_000L })
        val trials = (1 until phases.size).filter { phases[it] == DegradationPhase.VIDEO }
        assertEquals(listOf(13, 59, 165), trials)
    }

    @Test
    fun `a trial on a recovered link keeps the video`() {
        val fsm = AudioFirstDegradationFsm()
        run(fsm, List(14) { 25_000L })
        // The estimate climbs from what voice left it at, which takes longer than a weak link is given in a running call.
        val phases = run(fsm, List(40) { 25_000L + it * 5_000L }, startSecond = 14)
        assertTrue(phases.none { it == DegradationPhase.AUDIO_FIRST })
        assertEquals(DegradationPhase.VIDEO, phases.last())
    }

    @Test
    fun `hysteresis band between 33 and 60 kbps never flaps`() {
        val fsm = AudioFirstDegradationFsm()
        run(fsm, List(5) { 25_000L })
        val phases = run(fsm, List(30) { if (it % 2 == 0) 45_000L else 55_000L }, startSecond = 5)
        val expected = List(8) { DegradationPhase.AUDIO_FIRST } + List(22) { DegradationPhase.VIDEO }
        assertEquals(expected, phases, "audio-first until the one trial, which the band is good enough for")
        val video = AudioFirstDegradationFsm()
        val videoPhases = run(video, List(30) { if (it % 2 == 0) 40_000L else 58_000L })
        assertTrue(videoPhases.all { it == DegradationPhase.VIDEO }, "stays video inside the band")
    }

    @Test
    fun `dip during recovery resets the 5 s timer`() {
        val fsm = AudioFirstDegradationFsm()
        run(fsm, List(5) { 25_000L })
        val trace = listOf(200_000L, 200_000, 200_000, 50_000, 200_000, 200_000, 200_000, 200_000, 200_000, 200_000)
        val phases = run(fsm, trace, 5)
        assertEquals(DegradationPhase.AUDIO_FIRST, phases[3])
        assertEquals(DegradationPhase.RECOVERING, phases[8])
        assertEquals(DegradationPhase.VIDEO, phases[9])
    }

    @Test
    fun `loss discounts the bandwidth estimate`() {
        val fsm = AudioFirstDegradationFsm()
        repeat(5) { fsm.onMetrics(metrics(it * 1_000L, 40_000, loss = 0.30)) }
        assertEquals(DegradationPhase.AUDIO_FIRST, fsm.state.phase)
        assertEquals(28_000L, fsm.state.effectiveUplinkBps)
    }

    @Test
    fun `simulated 2G with 25 percent loss degrades within 3 s and protects 6 kbps audio`() {
        val trace = LinkTrace()
        val tracker = LinkMetricsTracker()
        val fsm = AudioFirstDegradationFsm()
        val phases = (0..4).map {
            fsm.onMetrics(tracker.update(trace.next(it, bandwidthBps = 32_000, lossFraction = 0.25, rttMs = 800.0))).phase
        }
        assertEquals(DegradationPhase.DEGRADING, phases[1], "loss is known from the second sample on")
        assertEquals(DegradationPhase.AUDIO_FIRST, phases[4])
        assertTrue(fsm.state.protectAudio)
        val loss = tracker.update(trace.next(5, 32_000, 0.25)).uplinkLossFraction
        assertTrue(loss in 0.05..0.5, "measured loss $loss")
    }

    @Test
    fun `wifi to 2G to wifi walk recovers`() {
        val trace = LinkTrace(seed = 11)
        val tracker = LinkMetricsTracker()
        val fsm = AudioFirstDegradationFsm()
        val schedule = List(10) { 3_000_000L to 0.0 } + List(10) { 32_000L to 0.25 } + List(12) { 3_000_000L to 0.01 }
        val phases = schedule.mapIndexed { s, (bw, loss) -> fsm.onMetrics(tracker.update(trace.next(s, bw, loss))).phase }
        assertTrue(phases.take(10).all { it == DegradationPhase.VIDEO })
        assertEquals(DegradationPhase.AUDIO_FIRST, phases[13])
        assertTrue(phases.subList(20, 25).all { it == DegradationPhase.RECOVERING })
        assertEquals(DegradationPhase.VIDEO, phases[25])
        assertEquals(DegradationPhase.VIDEO, phases.last())
    }

    @Test
    fun `2G profile forces audio-first immediately and lifting it starts afresh`() {
        val fsm = AudioFirstDegradationFsm()
        run(fsm, List(3) { 2_000_000L })
        val forced = fsm.onProfile(CallNetworkProfile.SURVIVAL_2G, 3_000)
        assertEquals(DegradationPhase.AUDIO_FIRST, forced.phase)
        assertEquals(AudioOnlyReason.NETWORK_PROFILE, forced.reason)
        assertEquals("2G network · Audio only", forced.pill)
        val lifted = fsm.onProfile(CallNetworkProfile.STANDARD_4G, 4_000)
        assertEquals(DegradationPhase.VIDEO, lifted.phase)
    }

    @Test
    fun `user saver pauses video without pinning opus to the survival floor`() {
        val fsm = AudioFirstDegradationFsm()
        val saver = fsm.onUserSaver(true, 0)
        assertFalse(saver.videoAllowed)
        assertFalse(saver.protectAudio)
        assertEquals(AudioOnlyReason.USER_SAVER, saver.reason)
        assertTrue(fsm.onUserSaver(false, 1_000).videoAllowed)
    }

    @Test
    fun `missing bandwidth estimate holds the current phase`() {
        val fsm = AudioFirstDegradationFsm()
        run(fsm, List(2) { 25_000L })
        repeat(10) { fsm.onMetrics(metrics(5_000L + it * 1_000L, 0).copy(availableOutgoingBps = null)) }
        assertEquals(DegradationPhase.DEGRADING, fsm.state.phase)
    }

    @Test
    fun `identical traces produce identical transitions`() {
        fun replay(): List<DegradationState> {
            val trace = LinkTrace(seed = 3)
            val tracker = LinkMetricsTracker()
            val fsm = AudioFirstDegradationFsm()
            return (0 until 40).map { s ->
                val bad = s in 10..25
                fsm.onMetrics(tracker.update(trace.next(s, if (bad) 25_000L else 1_000_000L, if (bad) 0.25 else 0.0)))
            }
        }
        assertEquals(replay(), replay())
    }

    @Test
    fun `thresholds must leave a hysteresis gap`() {
        assertThrows<IllegalArgumentException> { DegradationThresholds(lowWatermarkBps = 150_000, highWatermarkBps = 80_000) }
    }
}
