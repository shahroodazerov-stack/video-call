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
    fun `every call starts at the floor and a fast link is recognised within seconds`() {
        CallNetworkProfile.entries.forEach { assertEquals(VoiceLevel.FLOOR, VoiceTuner(it).plan.level) }
        assertEquals(VoiceLevel.FULL, VoiceTuner(CallNetworkProfile.UNLIMITED_WIFI).feed(3, metrics(700_000)).last().level)
        assertEquals(VoiceLevel.CLEAR, VoiceTuner(CallNetworkProfile.STANDARD_4G).feed(3, metrics(700_000)).last().level)
        assertEquals(VoiceLevel.FLOOR, VoiceTuner(CallNetworkProfile.STANDARD_4G).feed(200, metrics(27_000)).last().level)
    }

    @Test
    fun `an estimate below the cost goes straight to the level that fits`() {
        val tuner = VoiceTuner(CallNetworkProfile.UNLIMITED_WIFI)
        tuner.feed(3, metrics(700_000))
        assertEquals(listOf(VoiceLevel.FULL, VoiceLevel.LEAN), tuner.feed(2, metrics(40_000)).map { it.level })
        assertTrue(tuner.full)
        assertEquals(VoiceLevel.FLOOR, tuner.feed(2, metrics(10_000)).last().level)
    }

    @Test
    fun `voice leaves room for the picture`() {
        val tuner = VoiceTuner(CallNetworkProfile.STANDARD_4G)
        assertEquals(VoiceLevel.LEAN, tuner.feed(3, metrics(75_000), videoBps = 28_000).last().level)
        assertEquals(VoiceLevel.LEAN, tuner.feed(1_000, metrics(75_000), videoBps = 28_000).last().level, "no try beside a picture")
    }

    @Test
    fun `a calm link is tried after minutes, with repeated packets before the next level`() {
        val tuner = VoiceTuner(CallNetworkProfile.STANDARD_4G)
        assertTrue(tuner.feed(299, metrics()).all { it == VoicePlan(VoiceLevel.FLOOR) })
        assertTrue(tuner.feed(8, metrics()).all { it == VoicePlan(VoiceLevel.FLOOR, red = true) })
        assertEquals(VoicePlan(VoiceLevel.LEAN), tuner.feed(2, metrics()).last())
        assertEquals(VoiceLevel.CLEAR, tuner.feed(60, metrics()).last().level, "the next one soon after one that went well")
        assertEquals(VoiceLevel.CLEAR, tuner.feed(2_000, metrics()).last().level, "never above what the network is given")
    }

    @Test
    fun `a round trip that got much shorter is a reason to try soon`() {
        val tuner = VoiceTuner(CallNetworkProfile.STANDARD_4G)
        tuner.feed(60, metrics(rtt = 400.0))
        assertEquals(VoiceLevel.LEAN, tuner.feed(40, metrics(rtt = 100.0)).last().level)
    }

    @Test
    fun `a try that fails is undone before the next level and made less often`() {
        val tuner = VoiceTuner(CallNetworkProfile.CONSTRAINED_3G)
        val plans = (1..4_500).map { tuner.onMetrics(if (tuner.plan.red) metrics(rtt = 1_500.0) else metrics()) }
        val tries = plans.indices.filter { plans[it].red }
        assertEquals(3, tries.size, "$tries")
        val waits = tries.zipWithNext { a, b -> b - a }
        assertTrue(waits.first() >= 900 && waits.last() >= 1_800, "$tries")
        assertTrue(plans.all { it.level == VoiceLevel.FLOOR })
    }

    @Test
    fun `heavy losses without delay are repaired, those of a full link are not`() {
        val radio = VoiceTuner(CallNetworkProfile.SURVIVAL_2G)
        assertTrue(radio.feed(8, metrics(loss = 0.2)).last().red)
        assertFalse(radio.feed(60, metrics()).last().red)
        assertFalse(radio.feed(200, metrics(loss = 0.02)).last().red, "a few are simply sent again")

        val full = VoiceTuner(CallNetworkProfile.STANDARD_4G)
        full.feed(3, metrics(200_000))
        assertEquals(VoiceLevel.CLEAR, full.plan.level)
        val plan = full.feed(5, metrics(loss = 0.2, rtt = 2_000.0)).last()
        assertFalse(plan.red)
        assertEquals(VoiceLevel.FLOOR, plan.level)
    }

    @Test
    fun `repeating that makes a line is given up for a long time`() {
        val tuner = VoiceTuner(CallNetworkProfile.SURVIVAL_2G)
        assertTrue(tuner.feed(20, metrics(loss = 0.1)).last().red)
        assertFalse(tuner.onMetrics(metrics(loss = 0.1, rtt = 900.0)).red)
        assertTrue(tuner.feed(290, metrics(loss = 0.1)).none { it.red })
        assertTrue(tuner.feed(20, metrics(loss = 0.1)).last().red)
    }

    @Test
    fun `protecting the voice pins the floor`() {
        val tuner = VoiceTuner(CallNetworkProfile.UNLIMITED_WIFI)
        tuner.feed(3, metrics(1_000_000))
        tuner.onProtect(true)
        assertEquals(VoiceLevel.FLOOR, tuner.feed(100, metrics(1_000_000)).last().level)
        tuner.onProtect(false)
        assertEquals(VoiceLevel.FULL, tuner.feed(3, metrics(1_000_000)).last().level)
    }

    @Test
    fun `a better kind of network is measured afresh and a worse one is respected`() {
        val tuner = VoiceTuner(CallNetworkProfile.STANDARD_4G)
        tuner.feed(3, metrics(20_000))
        assertTrue(tuner.full.not())
        tuner.onProfile(CallNetworkProfile.UNLIMITED_WIFI)
        assertEquals(VoiceLevel.FULL, tuner.feed(3, metrics(1_000_000)).last().level)
        tuner.onProfile(CallNetworkProfile.CONSTRAINED_3G)
        assertEquals(VoiceLevel.LEAN, tuner.plan.level)
    }

    @Test
    fun `without an estimate a near link is tried at once, but not again after it failed`() {
        val tuner = VoiceTuner(CallNetworkProfile.STANDARD_4G, blind = true)
        assertEquals(VoiceLevel.CLEAR, tuner.feed(60, metrics(rtt = 60.0)).last().level)
        val far = VoiceTuner(CallNetworkProfile.STANDARD_4G, blind = true)
        assertEquals(VoiceLevel.FLOOR, far.feed(60, metrics(rtt = 400.0)).last().level)
        val slow = VoiceTuner(CallNetworkProfile.STANDARD_4G, blind = true)
        slow.feed(6, metrics(rtt = 60.0))
        slow.feed(5, metrics(rtt = 2_000.0, loss = 0.2))
        assertTrue(slow.full)
        assertEquals(VoiceLevel.FLOOR, slow.feed(60, metrics(rtt = 60.0)).last().level)
    }
}
