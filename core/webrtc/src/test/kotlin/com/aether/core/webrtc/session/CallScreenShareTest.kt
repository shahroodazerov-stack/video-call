package com.aether.core.webrtc.session

import android.content.Intent
import com.aether.core.proto.wire.CallSignal
import com.aether.core.webrtc.ice.IceLinkState
import com.aether.core.webrtc.net.CallNetworkProfile
import com.aether.core.webrtc.screenshare.ScreenShareRequest
import com.aether.core.webrtc.stats.CallStatsSample
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Phase 155 in a 1:1 call: what is sent, what the peer is told, and what both users see. */
@OptIn(ExperimentalCoroutinesApi::class)
class CallScreenShareTest : CallSessionFixture() {
    @Test
    fun `screen share replaces the camera and offers video on a voice call`() = callTest {
        val c = connectOutgoing(video = false)
        val request = ScreenShareRequest(Intent(), withSystemAudio = true)
        c.startScreenShare(request)
        runCurrent()
        assertTrue(factory.last.sharing)
        assertTrue(c.state.value.screenSharing)
        assertTrue(transport.sent.last().offer.video, "voice call renegotiates to carry the screen")
        assertEquals(CallControlMessage.CameraOn(true), CallControlMessage.decode(factory.last.sentData.last()))

        factory.last.onShareStopped?.invoke()
        runCurrent()
        assertFalse(c.state.value.screenSharing, "revoked projection stops sharing")
        assertFalse(factory.last.sharing)
    }

    @Test
    fun `screen share is not started before the call connects or when capture fails`() = callTest {
        val c = controller(CallDirectionKind.OUTGOING, video = true)
        c.start()
        runCurrent()
        c.startScreenShare(ScreenShareRequest(Intent(), withSystemAudio = false))
        runCurrent()
        assertFalse(c.state.value.screenSharing)
        c.onSignal(answer())
        runCurrent()
        factory.last.events.tryEmit(PeerEvent.IceState(IceLinkState.CONNECTED))
        factory.last.shareSucceeds = false
        runCurrent()
        c.startScreenShare(ScreenShareRequest(Intent(), withSystemAudio = false))
        runCurrent()
        assertFalse(c.state.value.screenSharing)
    }

    private fun request() = ScreenShareRequest(Intent(), withSystemAudio = false)

    private fun sentMessages() = factory.last.sentData.mapNotNull(CallControlMessage::decode)

    private fun TestScope.receive(vararg messages: CallControlMessage) {
        messages.forEach { factory.last.events.tryEmit(PeerEvent.DataReceived(it.encode())) }
        runCurrent()
    }

    private fun TestScope.share(c: CallSessionController) {
        c.startScreenShare(request())
        runCurrent()
        assertTrue(c.state.value.screenSharing)
    }

    /** Reports [bitrate] as what the link carries, once a second. */
    private fun TestScope.linkCarries(bitrate: Long, seconds: Int) {
        val session = factory.last
        var second = 0L
        session.statsProvider = {
            second++
            CallStatsSample(
                timestampMs = 0,
                roundTripTimeMs = if (second > 1 && bitrate < 33_000) 1_500.0 else 42.0,
                availableOutgoingBitrateBps = bitrate,
                packetsSent = second * 50,
                audioBytesSent = second * 1_000,
            )
        }
        repeat(seconds) {
            clock.advanceBy(1_000)
            advanceTimeBy(1_000)
            runCurrent()
        }
    }

    @Test
    fun `a shared screen keeps going out although the camera is off`() = callTest {
        val c = connectOutgoing(video = true)
        share(c)
        linkCarries(2_000_000, seconds = 3)
        assertTrue(factory.last.videoSending)
        assertFalse(factory.last.slideshow)
        assertTrue(sentMessages().containsAll(listOf(CallControlMessage.Presenting(true), CallControlMessage.CameraOn(true))))
    }

    @Test
    fun `a weak link turns the shared screen into a slideshow instead of nothing`() = callTest {
        val c = connectOutgoing(video = true)
        share(c)
        linkCarries(25_000, seconds = 5)
        assertTrue(factory.last.videoSending)
        assertTrue(factory.last.slideshow)
        linkCarries(2_000_000, seconds = 15)
        assertTrue(factory.last.videoSending)
        assertFalse(factory.last.slideshow)

        network.profile.value = CallNetworkProfile.SURVIVAL_2G
        runCurrent()
        assertFalse(factory.last.videoSending, "2G carries the voice alone")
        assertTrue(c.state.value.screenSharing)
        network.profile.value = CallNetworkProfile.STANDARD_4G
        runCurrent()
        assertTrue(factory.last.videoSending, "and the screen comes back by itself")
    }

    @Test
    fun `holding the call pauses the shared screen`() = callTest {
        val c = connectOutgoing(video = true)
        share(c)
        c.setHeld(true)
        runCurrent()
        assertFalse(factory.last.videoSending)
        c.setHeld(false)
        runCurrent()
        assertTrue(factory.last.videoSending)
        assertTrue(c.state.value.screenSharing)
    }

    @Test
    fun `the camera comes back after the screen only when it was on before`() = callTest {
        val c = connectOutgoing(video = true)
        share(c)
        assertFalse(c.state.value.localVideoEnabled)
        assertTrue(c.wantsCamera)
        c.stopScreenShare()
        runCurrent()
        assertTrue(factory.last.cameraOn)
        assertTrue(c.state.value.localVideoEnabled)
        assertTrue(factory.last.videoSending)
        assertEquals(CallControlMessage.CameraOn(true), sentMessages().last())

        c.setVideoEnabled(false)
        runCurrent()
        share(c)
        c.stopScreenShare()
        runCurrent()
        assertFalse(factory.last.cameraOn)
        assertEquals(CallControlMessage.CameraOn(false), sentMessages().last())
    }

    @Test
    fun `turning the camera on ends the presentation`() = callTest {
        val c = connectOutgoing(video = true)
        c.setVideoEnabled(false)
        runCurrent()
        share(c)
        c.setVideoEnabled(true)
        runCurrent()
        assertFalse(factory.last.sharing)
        assertFalse(c.state.value.screenSharing)
        assertTrue(factory.last.cameraOn)
        assertTrue(CallControlMessage.Presenting(false) in sentMessages())
    }

    @Test
    fun `a screen that cannot be shared says why for a moment`() = callTest {
        val c = connectOutgoing(video = true)
        factory.last.shareSucceeds = false
        c.startScreenShare(request())
        runCurrent()
        assertEquals(ScreenShareProblem.REFUSED, c.state.value.screenShareProblem)
        assertTrue(c.state.value.localVideoEnabled, "the camera goes on")
        advanceTimeBy(6_001)
        assertNull(c.state.value.screenShareProblem)

        factory.last.shareSucceeds = true
        network.profile.value = CallNetworkProfile.SURVIVAL_2G
        runCurrent()
        c.startScreenShare(request())
        runCurrent()
        assertEquals(ScreenShareProblem.WEAK_NETWORK, c.state.value.screenShareProblem)
        assertFalse(factory.last.sharing)
    }

    @Test
    fun `a screen turned down on a voice call stops and leaves a voice call`() = callTest {
        val c = connectOutgoing(video = false)
        share(c)
        c.onSignal(answer("answer-sdp audio"))
        runCurrent()
        assertFalse(factory.last.sharing)
        assertFalse(c.state.value.screenSharing)
        assertEquals(ScreenShareProblem.DECLINED, c.state.value.screenShareProblem)
        assertFalse(c.state.value.videoCall)
        assertFalse(factory.last.cameraOn)
    }

    @Test
    fun `a screen accepted on a voice call shows no camera of the viewer`() = callTest {
        val c = connectOutgoing(video = false)
        share(c)
        c.onSignal(answer("answer-sdp video-send"))
        runCurrent()
        assertTrue(c.state.value.screenSharing)
        assertTrue(c.state.value.videoCall)
        assertFalse(c.state.value.remoteVideoActive)
        c.stopScreenShare()
        runCurrent()
        assertFalse(c.state.value.videoCall, "nothing is shown any more, so this is a voice call again")
    }

    @Test
    fun `a screen taken back before the answer leaves a voice call`() = callTest {
        val c = connectOutgoing(video = false)
        share(c)
        c.stopScreenShare()
        runCurrent()
        c.onSignal(answer("answer-sdp audio"))
        runCurrent()
        assertFalse(c.state.value.videoCall)
        assertFalse(c.state.value.outgoingVideoRequestPending)
        assertNull(c.state.value.screenShareProblem)
    }

    @Test
    fun `looking at the peer's screen on a voice call takes no camera`() = callTest {
        val c = connectOutgoing(video = false)
        receive(CallControlMessage.Presenting(true), CallControlMessage.CameraOn(true))
        c.onSignal(offer("screen-offer", video = true))
        runCurrent()
        assertTrue(c.state.value.remoteScreenSharing)
        assertNotNull(c.state.value.incomingVideoRequest)
        c.acceptVideoUpgrade()
        runCurrent()
        assertFalse(factory.last.cameraOn)
        assertFalse(c.state.value.localVideoEnabled)
        assertTrue("answer(video=true)" in factory.last.log)
        assertTrue(c.state.value.remoteVideoActive, "the screen shows at once")
        receive(CallControlMessage.Presenting(false), CallControlMessage.CameraOn(false))
        assertFalse(c.state.value.remoteScreenSharing)
        assertFalse(c.state.value.remoteVideoActive)
    }

    @Test
    fun `a request for a screen that is taken back goes away`() = callTest {
        val c = connectOutgoing(video = false)
        receive(CallControlMessage.Presenting(true), CallControlMessage.CameraOn(true))
        c.onSignal(offer("screen-offer", video = true))
        runCurrent()
        receive(CallControlMessage.Presenting(false), CallControlMessage.CameraOn(false))
        assertNull(c.state.value.incomingVideoRequest)
        assertFalse(c.state.value.videoCall)
        assertEquals(CallSignal.PayloadCase.ANSWER, transport.sent.last().payloadCase, "the peer still waits for an answer")
    }

    @Test
    fun `a reconnected peer hears that the screen is still shared`() = callTest {
        val c = connectOutgoing(video = true)
        share(c)
        factory.last.sentData.clear()
        factory.last.events.tryEmit(PeerEvent.DataChannelOpen)
        runCurrent()
        assertTrue(sentMessages().containsAll(listOf(CallControlMessage.Presenting(true), CallControlMessage.CameraOn(true))))
    }
}
