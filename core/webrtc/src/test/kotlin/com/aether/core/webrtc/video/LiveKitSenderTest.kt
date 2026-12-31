package com.aether.core.webrtc.video

import com.aether.core.webrtc.net.CallNetworkProfile
import io.livekit.android.room.track.LocalVideoTrack
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import livekit.org.webrtc.RtpSender
import livekit.org.webrtc.RtpTransceiver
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
}
