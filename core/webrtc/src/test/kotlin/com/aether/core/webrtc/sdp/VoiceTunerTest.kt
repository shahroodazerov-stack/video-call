package com.aether.core.webrtc.sdp

import com.aether.core.webrtc.net.CallNetworkProfile
import com.aether.core.webrtc.stats.LinkMetrics
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class VoiceTunerTest {
    private fun metrics(bps: Long? = null, loss: Double = 0.0, rtt: Double? = 100.0) = LinkMetrics(
        timestampMs = 0,
        availableOutgoingBps = bps,
        uplinkLossFraction = loss,
        downlinkLossFraction = 0.0,
        sendBps = 0,
        receiveBps = 0,
        audioSendBps = 0,
        roundTripTimeMs = rtt,
        jitterMs = null,
    )

    private fun VoiceTuner.feed(seconds: Int, metrics: LinkMetrics, videoBps: Long = 0) = (1..seconds).map { onMetrics(metrics, videoBps) }

    @Test
    fun `every network starts with its own best voice`() {
        assertEquals(VoiceLevel.FLOOR, VoiceTuner(CallNetworkProfile.SURVIVAL_2G).plan.level)
        assertEquals(VoiceLevel.LEAN, VoiceTuner(CallNetworkProfile.CONSTRAINED_3G).plan.level)
        assertEquals(VoiceLevel.CLEAR, VoiceTuner(CallNetworkProfile.STANDARD_4G).plan.level)
        assertEquals(VoiceLevel.FULL, VoiceTuner(CallNetworkProfile.UNLIMITED_WIFI).plan.level)
    }

    @Test
    fun `an estimate below the cost goes straight to the level that fits`() {
        val tuner = VoiceTuner(CallNetworkProfile.UNLIMITED_WIFI)
        assertEquals(listOf(VoiceLevel.FULL, VoiceLevel.LEAN), tuner.feed(2, metrics(40_000)).map { it.level })
        assertEquals(VoiceLevel.FLOOR, tuner.feed(2, metrics(10_000)).last().level)
    }

    @Test
    fun `voice leaves room for the picture`() {
        val tuner = VoiceTuner(CallNetworkProfile.STANDARD_4G)
        assertEquals(VoiceLevel.LEAN, tuner.feed(2, metrics(65_000), videoBps = 28_000).last().level)
    }

    @Test
    fun `a calm link is tried one level up`() {
        val tuner = VoiceTuner(CallNetworkProfile.STANDARD_4G)
        tuner.feed(2, metrics(20_000))
        assertEquals(VoiceLevel.FLOOR, tuner.plan.level)
        assertEquals(VoiceLevel.LEAN, tuner.feed(20, metrics()).last().level)
        assertEquals(VoiceLevel.CLEAR, tuner.feed(20, metrics()).last().level)
        assertEquals(VoiceLevel.CLEAR, tuner.feed(100, metrics()).last().level, "never above what the network is given")
    }

    @Test
    fun `a try that fails is undone and made less often`() {
        val tuner = VoiceTuner(CallNetworkProfile.CONSTRAINED_3G)
        tuner.feed(2, metrics(20_000))
        val levels = (1..300).map {
            val full = tuner.plan.level == VoiceLevel.LEAN
            tuner.onMetrics(if (full) metrics(rtt = 1_500.0) else metrics()).level
        }
        val tries = (1 until levels.size).filter { levels[it] == VoiceLevel.LEAN && levels[it - 1] == VoiceLevel.FLOOR }
        val waits = tries.zipWithNext { a, b -> b - a }
        assertTrue(waits.size >= 2 && waits.zipWithNext().all { (a, b) -> b > a * 3 / 2 }, "$tries")
        assertTrue(levels.count { it == VoiceLevel.LEAN } < 12, "the voice hardly suffers from trying")
    }

    @Test
    fun `losses without delay are repaired, those of a full link are not`() {
        val radio = VoiceTuner(CallNetworkProfile.SURVIVAL_2G)
        assertTrue(radio.feed(5, metrics(loss = 0.2)).last().red)
        assertFalse(radio.feed(20, metrics()).last().red)

        val full = VoiceTuner(CallNetworkProfile.STANDARD_4G)
        full.feed(3, metrics())
        val plan = full.feed(5, metrics(loss = 0.2, rtt = 2_000.0)).last()
        assertFalse(plan.red)
        assertEquals(VoiceLevel.FLOOR, plan.level)
    }

    @Test
    fun `protecting the voice pins the floor`() {
        val tuner = VoiceTuner(CallNetworkProfile.UNLIMITED_WIFI)
        tuner.onProtect(true)
        assertEquals(VoiceLevel.FLOOR, tuner.feed(100, metrics(1_000_000)).last().level)
        tuner.onProtect(false)
        assertEquals(VoiceLevel.LEAN, tuner.feed(20, metrics(1_000_000)).last().level)
    }

    @Test
    fun `a better kind of network starts at its best`() {
        val tuner = VoiceTuner(CallNetworkProfile.SURVIVAL_2G)
        tuner.onProfile(CallNetworkProfile.UNLIMITED_WIFI)
        assertEquals(VoiceLevel.FULL, tuner.plan.level)
        tuner.onProfile(CallNetworkProfile.CONSTRAINED_3G)
        assertEquals(VoiceLevel.LEAN, tuner.plan.level)
    }
}
