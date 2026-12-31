package com.aether.core.webrtc.video

import com.aether.core.webrtc.net.CallNetworkProfile
import io.livekit.android.room.track.LocalVideoTrack
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import livekit.org.webrtc.RtpParameters
import livekit.org.webrtc.RtpSender
import livekit.org.webrtc.RtpTransceiver
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class LiveKitSenderTest {
    private val sender = mockk<RtpSender>()
    private val track = mockk<LocalVideoTrack>()
    private val plan = VideoLayerPlanner.roomScreenShare(VideoCodecKind.H264, CallNetworkProfile.STANDARD_4G)

    private fun publish() {
        val transceiver = mockk<RtpTransceiver> { every { sender } returns this@LiveKitSenderTest.sender }
        LocalVideoTrack::class.java.getDeclaredField("transceiver").apply { isAccessible = true }.set(track, transceiver)
    }

    @Test
    fun `a track that is not published or a screen that may not be sent is left alone`() {
        track.applyLayers(plan)
        publish()
        track.applyLayers(VideoSendPlan.disabled(VideoCodecKind.H264, VideoContentKind.SCREEN_SHARE))
        verify(exactly = 0) { sender.parameters }
    }

    @Test
    fun `a sender that went away meanwhile does no harm`() {
        publish()
        every { sender.parameters } throws IllegalStateException("disposed")
        track.applyLayers(plan)
        verify(exactly = 1) { sender.parameters }
    }

    private fun layer(rid: String, bps: Int) = RtpParameters.Encoding(rid, true, null).apply { maxBitrateBps = bps }

    @Test
    fun `the small layer shrinks, and the larger ones are off only while a slow link sends it alone`() {
        publish()
        val layers = listOf(layer("q", 160_000), layer("h", 450_000), layer("f", 1_700_000))
        val parameters = mockk<RtpParameters>()
        RtpParameters::class.java.getDeclaredField("encodings").apply { isAccessible = true }.set(parameters, layers)
        every { sender.parameters } returns parameters
        every { sender.setParameters(any()) } returns true
        track.shrinkLowLayer(smallest = true, alone = true, wasAlone = false)
        assertEquals(28_000, layers[0].maxBitrateBps)
        assertEquals(listOf(true, false, false), layers.map { it.active })
        track.shrinkLowLayer(smallest = true, alone = true, wasAlone = true)
        verify(exactly = 1) { sender.setParameters(any()) }
        track.shrinkLowLayer(smallest = false, alone = false, wasAlone = true)
        assertEquals(60_000, layers[0].maxBitrateBps)
        assertEquals(listOf(true, true, true), layers.map { it.active })
        // LiveKit switched one off itself.
        layers[2].active = false
        track.shrinkLowLayer(smallest = false, alone = false, wasAlone = false)
        assertEquals(listOf(true, true, false), layers.map { it.active })
    }
}
