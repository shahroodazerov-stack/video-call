package com.aether.core.webrtc.group

import com.aether.core.webrtc.net.CallNetworkProfile
import com.aether.core.webrtc.sdp.VoiceLevel
import com.aether.core.webrtc.stats.LinkMetrics
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class GroupVoiceTest {
    private fun metrics(up: Double = 0.0, down: Double = 0.0, rtt: Double = 100.0, bps: Long? = null) = LinkMetrics(
        timestampMs = 0,
        availableOutgoingBps = bps,
        uplinkLossFraction = up,
        downlinkLossFraction = down,
        sendBps = 0,
        receiveBps = 0,
        audioSendBps = 0,
        roundTripTimeMs = rtt,
        jitterMs = null,
    )

    private fun fast(profile: CallNetworkProfile) = GroupVoice(profile).apply {
        repeat(3) {
            onUplink(metrics(bps = 300_000), videoBps = 0)
            onDownlink(metrics())
        }
    }

    private fun need(level: VoiceLevel) = byteArrayOf(level.ordinal.toByte())

    @Test
    fun `the slowest listener decides, while it is there and says so`() {
        val voice = fast(CallNetworkProfile.UNLIMITED_WIFI)
        assertEquals(VoiceLevel.CLEAR, voice.level(listOf("bob", "cleo"), 0))
        voice.onNeed("bob", need(VoiceLevel.FLOOR), 0)
        voice.onNeed("cleo", need(VoiceLevel.LEAN), 0)
        assertEquals(VoiceLevel.FLOOR, voice.level(listOf("bob", "cleo"), 1_000))
        assertEquals(VoiceLevel.LEAN, voice.level(listOf("cleo"), 2_000))
        assertEquals(VoiceLevel.CLEAR, voice.level(listOf("cleo"), 60_000))
    }

    @Test
    fun `everyone starts small, without giving up the pictures of the others`() {
        val voice = GroupVoice(CallNetworkProfile.STANDARD_4G)
        assertEquals(VoiceLevel.FLOOR, voice.level(emptyList(), 0))
        assertEquals(VoiceLevel.FLOOR, voice.wanted)
        assertEquals(CallNetworkProfile.STANDARD_4G, voice.limit(CallNetworkProfile.STANDARD_4G))
    }

    @Test
    fun `nonsense from another member changes nothing`() {
        val voice = fast(CallNetworkProfile.STANDARD_4G)
        voice.onNeed("bob", byteArrayOf(), 0)
        voice.onNeed("bob", byteArrayOf(99), 0)
        voice.onNeed("bob", byteArrayOf(-1), 0)
        voice.onNeed("bob", byteArrayOf(0, 0), 0)
        assertEquals(VoiceLevel.CLEAR, voice.level(listOf("bob"), 0))
    }

    @Test
    fun `a full downlink asks the others for less and takes less video`() {
        val voice = fast(CallNetworkProfile.STANDARD_4G)
        repeat(5) { voice.onDownlink(metrics(down = 0.3, rtt = 2_000.0)) }
        assertEquals(VoiceLevel.FLOOR, voice.wanted)
        assertEquals(CallNetworkProfile.SURVIVAL_2G, voice.limit(CallNetworkProfile.STANDARD_4G))
        assertEquals(VoiceLevel.CLEAR, voice.level(emptyList(), 0), "our own voice goes by our uplink")
    }

    @Test
    fun `a slow uplink lowers our own voice only`() {
        val voice = fast(CallNetworkProfile.STANDARD_4G)
        repeat(2) { voice.onUplink(metrics(bps = 20_000), videoBps = 0) }
        assertEquals(VoiceLevel.FLOOR, voice.level(emptyList(), 0))
        assertEquals(VoiceLevel.CLEAR, voice.wanted)
    }

    @Test
    fun `push to talk stays at its own level`() {
        assertEquals(VoiceLevel.FLOOR, GroupVoice(CallNetworkProfile.UNLIMITED_WIFI, VoiceLevel.FLOOR).level(emptyList(), 0))
    }
}
