package com.aether.core.webrtc.group

import com.aether.core.webrtc.net.CallNetworkProfile
import com.aether.core.webrtc.sdp.VoiceLevel
import com.aether.core.webrtc.stats.LinkMetrics
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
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
            alone(metrics())
        }
        repeat(20) { alone(metrics()) }
    }

    private fun GroupVoice.alone(metrics: LinkMetrics) = onDownlink(metrics, pictures = 0, others = 0, camera = false)

    private fun GroupVoice.watch(seconds: Int, pictures: Int = 1, camera: Boolean = true) =
        repeat(seconds) { onDownlink(metrics(), pictures, others = 1, camera = camera) }

    private fun need(level: VoiceLevel, smallOnly: Boolean = false) = byteArrayOf(level.ordinal.toByte(), if (smallOnly) 1 else 0)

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
    fun `everyone starts small`() {
        val voice = GroupVoice(CallNetworkProfile.STANDARD_4G)
        assertEquals(VoiceLevel.FLOOR, voice.level(emptyList(), 0))
        assertEquals(VoiceLevel.FLOOR, voice.wanted)
    }

    @Test
    fun `nonsense from another member changes nothing`() {
        val voice = fast(CallNetworkProfile.STANDARD_4G)
        voice.onNeed("bob", byteArrayOf(), 0)
        voice.onNeed("bob", byteArrayOf(99, 0), 0)
        voice.onNeed("bob", byteArrayOf(-1, 0), 0)
        voice.onNeed("bob", byteArrayOf(0), 0)
        assertEquals(VoiceLevel.CLEAR, voice.level(listOf("bob"), 0))
    }

    @Test
    fun `a full downlink asks the others for less`() {
        val voice = fast(CallNetworkProfile.STANDARD_4G)
        assertEquals(VoiceLevel.CLEAR, voice.wanted)
        repeat(5) { voice.alone(metrics(down = 0.3, rtt = 2_000.0)) }
        assertEquals(VoiceLevel.FLOOR, voice.wanted)
        assertEquals(VoiceLevel.CLEAR, voice.level(emptyList(), 0), "our own voice goes by our uplink")
    }

    @Test
    fun `the camera waits until the link is known to carry it`() {
        val voice = GroupVoice(CallNetworkProfile.STANDARD_4G)
        voice.watch(1)
        assertTrue(voice.askForSpeed)
        assertFalse(voice.cameraFits)
        voice.onSpeed(LinkPair.Answer(upBps = 16_000, downBps = 16_000))
        voice.watch(100)
        assertFalse(voice.cameraFits)
        voice.onSpeed(LinkPair.Answer(upBps = 50_000, downBps = 50_000))
        voice.watch(1)
        assertTrue(voice.cameraFits)
        voice.onNetwork()
        voice.watch(10)
        assertTrue(voice.cameraFits, "nobody answered: it stays as it is")
    }

    @Test
    fun `with nobody there, or nobody who answers, the camera starts all the same`() {
        val alone = GroupVoice(CallNetworkProfile.STANDARD_4G)
        alone.onDownlink(metrics(), pictures = 0, others = 0, camera = true)
        assertTrue(alone.cameraFits)
        alone.watch(1)
        assertTrue(alone.cameraFits, "it is not switched off when somebody joins")
        val old = GroupVoice(CallNetworkProfile.STANDARD_4G)
        old.watch(5)
        assertFalse(old.cameraFits)
        old.watch(1)
        assertTrue(old.cameraFits)
    }

    @Test
    fun `a voice call is not disturbed by speed checks`() {
        val voice = GroupVoice(CallNetworkProfile.STANDARD_4G)
        repeat(100) {
            voice.watch(1, pictures = 0, camera = false)
            assertFalse(voice.askForSpeed)
        }
    }

    @Test
    fun `beside a small picture the others speak small, beside a large one they need not`() {
        val voice = fast(CallNetworkProfile.STANDARD_4G)
        voice.onSpeed(LinkPair.Answer(upBps = 50_000, downBps = 50_000))
        voice.watch(5)
        assertEquals(VideoBudget.Step.ONE, voice.pictures)
        assertEquals(VoiceLevel.FLOOR, voice.wanted)
        voice.onNetwork()
        repeat(2) { voice.onSpeed(LinkPair.Answer(upBps = 5_000_000, downBps = 5_000_000)) }
        voice.watch(10)
        assertTrue(voice.roomy)
        assertEquals(VoiceLevel.CLEAR, voice.wanted)
    }

    @Test
    fun `whoever can only send the small picture says so`() {
        val voice = GroupVoice(CallNetworkProfile.STANDARD_4G)
        assertEquals(1, voice.message[1].toInt())
        voice.onNeed("bob", need(VoiceLevel.CLEAR, smallOnly = true), 0)
        voice.onNeed("cleo", need(VoiceLevel.CLEAR), 0)
        assertEquals(setOf("bob"), voice.sendingSmall(1_000))
        assertEquals(emptySet<String>(), voice.sendingSmall(60_000))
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
