package com.aether.core.webrtc.session

import android.content.Intent
import com.aether.core.common.time.FakeClock
import com.aether.core.proto.wire.CallSignal
import com.aether.core.webrtc.audio.AudioRoute
import com.aether.core.webrtc.degradation.DegradationState
import com.aether.core.webrtc.e2ee.CallKeyEnvelope
import com.aether.core.webrtc.e2ee.IncomingCallKey
import com.aether.core.webrtc.ice.IceCandidateSpec
import com.aether.core.webrtc.ice.IceLinkState
import com.aether.core.webrtc.net.CallNetworkProfile
import com.aether.core.webrtc.net.NetworkHandover
import com.aether.core.webrtc.screenshare.ScreenShareRequest
import com.aether.core.webrtc.stats.CallStatsSample
import com.aether.core.webrtc.testing.FakeAudioRouting
import com.aether.core.webrtc.testing.FakeIdentity
import com.aether.core.webrtc.testing.FakeKeyDistributor
import com.aether.core.webrtc.testing.FakeNetworkSignals
import com.aether.core.webrtc.testing.FakePeerSessionFactory
import com.aether.core.webrtc.testing.FakeSignalingTransport
import com.google.protobuf.ByteString
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CallSessionControllerTest {
    private val peerId = ByteArray(16) { 2 }
    private val callId = ByteArray(16) { 9 }
    private val transport = FakeSignalingTransport()
    private val factory = FakePeerSessionFactory()
    private val network = FakeNetworkSignals()
    private val keys = FakeKeyDistributor()
    private val audio = FakeAudioRouting()
    private val clock = FakeClock()

    private val controllers = mutableListOf<CallSessionController>()

    /** Ends every controller even when an assertion fails, so their 1 s stats loops do not keep the scheduler busy. */
    private fun callTest(body: suspend TestScope.() -> Unit): TestResult = runTest {
        try {
            body()
        } finally {
            controllers.forEach { it.fail() }
            runCurrent()
        }
    }

    private fun TestScope.controller(
        direction: CallDirectionKind,
        video: Boolean,
        timeouts: CallTimeouts = CallTimeouts(),
        relayOnly: Boolean = false,
        remoteDevice: Int = 3,
    ): CallSessionController = CallSessionController(
        callId = callId,
        direction = direction,
        peer = CallPeer(peerId, "Alex"),
        initialVideo = video,
        deps = CallSessionDeps(
            transport = transport,
            peerSessionFactory = factory,
            iceServers = { emptyList() },
            network = network,
            keyDistributor = keys,
            audioRouting = audio,
            identity = FakeIdentity(),
            clock = clock,
            dispatcher = StandardTestDispatcher(testScheduler),
            timeouts = timeouts,
            relayOnly = { relayOnly },
        ),
        initialRemoteDevice = remoteDevice,
    ).also { controllers += it }

    private fun signal(build: CallSignal.Builder.() -> Unit): CallSignal = CallSignal.newBuilder()
        .setCallId(ByteString.copyFrom(callId))
        .setFromUser(ByteString.copyFrom(peerId))
        .setFromDevice(3)
        .apply(build)
        .build()

    private fun offer(sdp: String = "remote-offer", video: Boolean = false) =
        signal { setOffer(CallSignal.SdpOffer.newBuilder().setSdp(sdp).setVideo(video)) }

    private fun answer(sdp: String = "remote-answer") = signal { setAnswer(CallSignal.SdpAnswer.newBuilder().setSdp(sdp)) }

    private fun hangup(reason: CallSignal.HangupDetail.Reason) =
        signal { setHangup(CallSignal.HangupDetail.newBuilder().setReason(reason)) }

    private fun sentCases() = transport.sent.map { it.payloadCase }

    private fun TestScope.connectOutgoing(video: Boolean): CallSessionController {
        val c = controller(CallDirectionKind.OUTGOING, video)
        c.start()
        runCurrent()
        c.onSignal(answer())
        runCurrent()
        factory.last.events.tryEmit(PeerEvent.IceState(IceLinkState.CONNECTED))
        runCurrent()
        return c
    }

    @Test
    fun `protect IP address forces relay-only ICE on the peer connection`() = callTest {
        controller(CallDirectionKind.OUTGOING, video = false).start()
        runCurrent()
        assertFalse(factory.last.config.relayOnly, "direct candidates allowed by default")

        controller(CallDirectionKind.OUTGOING, video = false, relayOnly = true).start()
        runCurrent()
        assertTrue(factory.last.config.relayOnly, "privacy preference must reach the RTCConfiguration")
    }

    @Test
    fun `mute pressed before the media session opens keeps the microphone off`() = callTest {
        val outgoing = controller(CallDirectionKind.OUTGOING, video = false)
        outgoing.setMuted(true)
        outgoing.start()
        runCurrent()
        assertFalse(factory.last.micEnabled, "caller muted while dialling")

        val incoming = controller(CallDirectionKind.INCOMING, video = false)
        incoming.ring(offer())
        incoming.setMuted(true)
        incoming.answer(withVideo = false)
        runCurrent()
        assertFalse(factory.last.micEnabled, "callee muted while ringing")
    }

    @Test
    fun `outgoing call offers, rings, connects and hangs up`() = callTest {
        val c = controller(CallDirectionKind.OUTGOING, video = true)
        assertEquals(CallPhase.CALLING, c.state.value.phase)
        c.start()
        runCurrent()
        val offer = transport.sent.single()
        assertEquals(CallSignal.PayloadCase.OFFER, offer.payloadCase)
        assertTrue(offer.offer.video)
        assertEquals(3, offer.toDevice)
        assertTrue(factory.last.cameraOn)
        assertEquals(1, keys.sent.size, "media key distributed over the Signal channel")
        assertFalse(factory.last.config.polite, "caller is the impolite peer")

        c.onSignal(signal { setRinging(CallSignal.RingingNotice.getDefaultInstance()) })
        runCurrent()
        assertEquals(CallPhase.RINGING_REMOTE, c.state.value.phase)

        c.onSignal(answer())
        runCurrent()
        assertEquals(CallPhase.CONNECTING, c.state.value.phase)
        assertTrue("remoteAnswer(remote-answer)" in factory.last.log)
        assertTrue("activate" in audio.log)

        factory.last.events.tryEmit(PeerEvent.IceState(IceLinkState.CONNECTED))
        runCurrent()
        assertEquals(CallPhase.CONNECTED, c.state.value.phase)
        assertEquals(clock.nowMillis(), c.state.value.connectedAtMillis)
        assertEquals(AudioRoute.SPEAKER, c.state.value.audioRoute, "video calls default to speaker")

        c.hangUp()
        runCurrent()
        assertEquals(CallSignal.HangupDetail.Reason.NORMAL, transport.sent.last().hangup.reason)
        assertEquals(CallPhase.ENDED, c.state.value.phase)
        assertEquals(CallEndReason.HANGUP_LOCAL, c.state.value.endReason)
        assertTrue(factory.last.closed)
        assertTrue("stop" in audio.log)
    }

    @Test
    fun `incoming call buffers early candidates and answers audio only`() = callTest {
        val c = controller(CallDirectionKind.INCOMING, video = true)
        c.ring(offer(video = true))
        runCurrent()
        assertEquals(listOf(CallSignal.PayloadCase.RINGING), sentCases())
        assertEquals(CallPhase.RINGING_LOCAL, c.state.value.phase)
        val ice = CallSignal.IceCandidates.newBuilder().addCandidates(CallSignal.IceCandidate.newBuilder().setCandidate("c1"))
        c.onSignal(signal { setIce(ice) })
        runCurrent()
        assertTrue(factory.sessions.isEmpty(), "no media before answering")

        c.answer(withVideo = false)
        runCurrent()
        val session = factory.last
        assertTrue(session.config.polite)
        assertEquals(listOf(IceCandidateSpec("c1", null, 0)), session.remoteCandidates)
        assertEquals(listOf("remoteOffer(remote-offer)", "answer(video=false)"), session.log)
        assertEquals(CallSignal.PayloadCase.ANSWER, transport.sent.last().payloadCase)
        assertFalse(c.state.value.videoCall)
        assertEquals(AudioRoute.EARPIECE, c.state.value.audioRoute)

        c.onSignal(hangup(CallSignal.HangupDetail.Reason.NORMAL))
        runCurrent()
        assertEquals(CallEndReason.HANGUP_REMOTE, c.state.value.endReason)
    }

    @Test
    fun `decline sends DECLINED`() = callTest {
        val c = controller(CallDirectionKind.INCOMING, video = false)
        c.ring(offer())
        runCurrent()
        c.decline()
        runCurrent()
        assertEquals(CallSignal.HangupDetail.Reason.DECLINED, transport.sent.last().hangup.reason)
        assertEquals(CallEndReason.DECLINED, c.state.value.endReason)
    }

    @Test
    fun `unanswered outgoing call times out`() = callTest {
        val c = controller(CallDirectionKind.OUTGOING, video = false, timeouts = CallTimeouts(noAnswerMs = 10_000))
        c.start()
        runCurrent()
        advanceTimeBy(10_001)
        assertEquals(CallSignal.HangupDetail.Reason.TIMEOUT, transport.sent.last().hangup.reason)
        assertEquals(CallEndReason.NO_ANSWER, c.state.value.endReason)
    }

    @Test
    fun `unanswered incoming call is missed and stops when answered elsewhere`() = callTest {
        val missed = controller(CallDirectionKind.INCOMING, video = false, timeouts = CallTimeouts(ringMs = 5_000))
        missed.ring(offer())
        runCurrent()
        advanceTimeBy(5_001)
        assertEquals(CallEndReason.MISSED, missed.state.value.endReason)

        val elsewhere = controller(CallDirectionKind.INCOMING, video = false)
        elsewhere.ring(offer())
        runCurrent()
        elsewhere.onSignal(hangup(CallSignal.HangupDetail.Reason.ANSWERED_ELSEWHERE))
        runCurrent()
        assertEquals(CallEndReason.ANSWERED_ELSEWHERE, elsewhere.state.value.endReason)
    }

    @Test
    fun `answered-elsewhere does not end the device that answered`() = callTest {
        val c = controller(CallDirectionKind.INCOMING, video = false)
        c.ring(offer())
        runCurrent()
        c.answer(false)
        runCurrent()
        c.onSignal(hangup(CallSignal.HangupDetail.Reason.ANSWERED_ELSEWHERE))
        runCurrent()
        assertEquals(CallPhase.CONNECTING, c.state.value.phase)
    }

    @Test
    fun `a decline on another device of this account stops only a ringing one`() = callTest {
        val declined = hangup(CallSignal.HangupDetail.Reason.DECLINED).toBuilder()
            .setFromUser(ByteString.copyFrom(FakeIdentity().userId))
            .build()
        val answered = controller(CallDirectionKind.INCOMING, video = false)
        answered.ring(offer())
        runCurrent()
        answered.answer(false)
        runCurrent()
        answered.onSignal(declined)
        runCurrent()
        assertEquals(CallPhase.CONNECTING, answered.state.value.phase)

        val ringing = controller(CallDirectionKind.INCOMING, video = false)
        ringing.ring(offer())
        runCurrent()
        ringing.onSignal(declined)
        runCurrent()
        assertEquals(CallEndReason.DECLINED, ringing.state.value.endReason)
    }

    @Test
    fun `mute toggles the track and tells the peer`() = callTest {
        val c = connectOutgoing(video = false)
        c.toggleMute()
        runCurrent()
        assertTrue(c.state.value.micMuted)
        assertFalse(factory.last.micEnabled)
        assertEquals(CallControlMessage.Muted(true), CallControlMessage.decode(factory.last.sentData.last()))
        factory.last.events.tryEmit(PeerEvent.DataReceived(CallControlMessage.Muted(true).encode()))
        runCurrent()
        assertTrue(c.state.value.remoteMuted)
    }

    @Test
    fun `local candidates are trickled in batches`() = callTest {
        val c = connectOutgoing(video = false)
        repeat(3) { factory.last.events.tryEmit(PeerEvent.LocalCandidate(IceCandidateSpec("cand$it", "0", 0))) }
        runCurrent()
        advanceTimeBy(60)
        val ice = transport.sent.filter { it.hasIce() }
        assertEquals(1, ice.size)
        assertEquals(3, ice.single().ice.candidatesCount)
        c.hangUp()
        runCurrent()
    }

    @Test
    fun `weak link pauses video, pins opus at 6 kbps and shows the pill`() = callTest {
        val c = connectOutgoing(video = true)
        var second = 0L
        factory.last.statsProvider = {
            second++
            CallStatsSample(
                timestampMs = 0,
                roundTripTimeMs = 42.0,
                availableOutgoingBitrateBps = 40_000,
                packetsSent = second * 50,
                audioBytesSent = second * 1_000,
            )
        }
        repeat(5) {
            clock.advanceBy(1_000)
            advanceTimeBy(1_000)
            runCurrent()
        }
        assertFalse(factory.last.videoSending)
        assertEquals(6_000, factory.last.lastOpus?.maxAverageBitrate)
        assertEquals(DegradationState.PILL_WEAK_SIGNAL, c.state.value.networkPill)
        assertTrue(c.state.value.videoPausedByNetwork)
        assertNotNull(c.state.value.telemetry)
        assertEquals(setOf(42L), network.callRtts.toSet())
        repeat(9) {
            clock.advanceBy(1_000)
            advanceTimeBy(1_000)
            runCurrent()
        }
        assertTrue(factory.last.videoSending)
        assertTrue(c.state.value.networkPill == null)
        c.hangUp()
        runCurrent()
    }

    @Test
    fun `network handover triggers an ice restart offer`() = callTest {
        val c = connectOutgoing(video = false)
        network.handovers.tryEmit(NetworkHandover(0, "wifi", "cellular"))
        runCurrent()
        advanceTimeBy(400)
        val restart = transport.sent.last()
        assertEquals(CallSignal.PayloadCase.ICE_RESTART, restart.payloadCase)
        assertTrue("offer(video=false,restart=true)" in factory.last.log)
        c.onSignal(answer("restart-answer"))
        runCurrent()
        factory.last.events.tryEmit(PeerEvent.IceState(IceLinkState.CONNECTED))
        runCurrent()
        assertNotNull(c.state.value.lastHandoverBlipMs)
        c.hangUp()
        runCurrent()
    }

    @Test
    fun `2G profile switches audio and forbids video`() = callTest {
        val c = connectOutgoing(video = true)
        network.profile.value = CallNetworkProfile.SURVIVAL_2G
        runCurrent()
        assertEquals(CallNetworkProfile.SURVIVAL_2G, factory.last.profile)
        assertFalse(factory.last.videoSending)
        assertEquals(DegradationState.PILL_NETWORK, c.state.value.networkPill)
        c.hangUp()
        runCurrent()
    }

    @Test
    fun `a video call answered on a slow network stays one and gets its camera later`() = callTest {
        network.profile.value = CallNetworkProfile.SURVIVAL_2G
        val c = controller(CallDirectionKind.INCOMING, video = true)
        c.ring(offer(video = true))
        runCurrent()
        c.answer(withVideo = true)
        runCurrent()
        assertTrue(c.state.value.videoCall)
        assertTrue("answer(video=true)" in factory.last.log)
        assertFalse(factory.last.cameraOn)

        network.profile.value = CallNetworkProfile.STANDARD_4G
        runCurrent()
        assertTrue(factory.last.cameraOn)
        c.hangUp()
        runCurrent()
    }

    @Test
    fun `a call set up on 2G tells the peer once the network is better`() = callTest {
        network.profile.value = CallNetworkProfile.SURVIVAL_2G
        val c = connectOutgoing(video = true)
        val before = transport.sent.size
        network.profile.value = CallNetworkProfile.STANDARD_4G
        advanceTimeBy(2_001)
        assertEquals(before + 1, transport.sent.size)
        assertEquals(CallSignal.PayloadCase.ICE_RESTART, transport.sent.last().payloadCase)
        assertEquals("offer(video=true,restart=false)", factory.last.log.last { it.startsWith("offer(") })
        c.onSignal(answer("better"))
        advanceTimeBy(10_000)
        assertEquals(before + 1, transport.sent.size)
        c.hangUp()
        runCurrent()
    }

    @Test
    fun `an ice restart with the camera off leaves room to turn it on again`() = callTest {
        val c = connectOutgoing(video = true)
        c.setVideoEnabled(false)
        c.onSignal(signal { setIceRestart(CallSignal.IceRestartOffer.newBuilder().setSdp("restart-offer")) })
        runCurrent()
        assertEquals("answer(video=true)", factory.last.log.last { it.startsWith("answer(") })
        c.hangUp()
        runCurrent()
    }

    @Test
    fun `a headset connected during the call takes the sound off the speaker`() = callTest {
        val c = connectOutgoing(video = true)
        assertEquals(AudioRoute.SPEAKER, c.state.value.audioRoute)
        audio.state.value = audio.state.value.copy(
            available = persistentListOf(AudioRoute.BLUETOOTH, AudioRoute.EARPIECE, AudioRoute.SPEAKER),
        )
        runCurrent()
        assertEquals(AudioRoute.BLUETOOTH, c.state.value.audioRoute)
        c.hangUp()
        runCurrent()
    }

    @Test
    fun `remote ice restart is answered`() = callTest {
        val c = connectOutgoing(video = false)
        c.onSignal(signal { setIceRestart(CallSignal.IceRestartOffer.newBuilder().setSdp("restart-offer")) })
        runCurrent()
        assertTrue("remoteOffer(restart-offer)" in factory.last.log)
        assertEquals(CallSignal.PayloadCase.ANSWER, transport.sent.last().payloadCase)
        c.hangUp()
        runCurrent()
    }

    private fun restartOffers() = transport.sent.filter { it.payloadCase == CallSignal.PayloadCase.ICE_RESTART }

    @Test
    fun `candidates gathered while the offer or answer is made reach the peer`() = callTest {
        factory.gathered = listOf(IceCandidateSpec("early", "0", 0))
        val caller = controller(CallDirectionKind.OUTGOING, video = false)
        caller.start()
        runCurrent()
        advanceTimeBy(60)
        assertEquals(listOf("early"), transport.sent.filter { it.hasIce() }.flatMap { it.ice.candidatesList }.map { it.candidate })
        caller.hangUp()
        runCurrent()

        transport.sent.clear()
        val callee = controller(CallDirectionKind.INCOMING, video = false)
        callee.ring(offer())
        callee.answer(withVideo = false)
        runCurrent()
        advanceTimeBy(60)
        assertEquals(listOf("early"), transport.sent.filter { it.hasIce() }.flatMap { it.ice.candidatesList }.map { it.candidate })
        callee.hangUp()
        runCurrent()
    }

    @Test
    fun `an answered call that never connects starts over and in the end gives up`() = callTest {
        val c = controller(CallDirectionKind.OUTGOING, video = false)
        c.start()
        runCurrent()
        c.onSignal(answer())
        runCurrent()
        advanceTimeBy(14_000)
        assertTrue(restartOffers().isEmpty())
        advanceTimeBy(1_100)
        assertEquals(1, restartOffers().size)
        c.onSignal(answer("restart-answer"))
        advanceTimeBy(45_000)
        assertEquals(CallEndReason.FAILED, c.state.value.endReason)
    }

    @Test
    fun `the callee leaves starting over to the caller but does not wait forever`() = callTest {
        val c = controller(CallDirectionKind.INCOMING, video = false)
        c.ring(offer())
        c.answer(withVideo = false)
        runCurrent()
        advanceTimeBy(59_000)
        assertTrue(restartOffers().isEmpty())
        assertEquals(CallPhase.CONNECTING, c.state.value.phase)
        advanceTimeBy(1_100)
        assertEquals(CallEndReason.FAILED, c.state.value.endReason)
    }

    @Test
    fun `a call that connects is not started over`() = callTest {
        val c = connectOutgoing(video = false)
        advanceTimeBy(90_000)
        assertTrue(restartOffers().isEmpty())
        assertEquals(CallPhase.CONNECTED, c.state.value.phase)
        c.hangUp()
        runCurrent()
    }

    @Test
    fun `an unanswered ice restart offer is sent again until it is answered`() = callTest {
        val c = connectOutgoing(video = false)
        network.handovers.tryEmit(NetworkHandover(0, "wifi", "cellular"))
        advanceTimeBy(400)
        assertEquals(1, restartOffers().size)
        advanceTimeBy(4_000)
        assertEquals(2, restartOffers().size)
        assertEquals(restartOffers()[0].iceRestart.sdp, restartOffers()[1].iceRestart.sdp)
        assertEquals(1, factory.last.log.count { it == "offer(video=false,restart=true)" })
        c.onSignal(answer("restart-answer"))
        runCurrent()
        advanceTimeBy(60_000)
        assertEquals(2, restartOffers().size)
        c.hangUp()
        runCurrent()
    }

    @Test
    fun `ice is restarted again while the connection stays lost`() = callTest {
        val c = connectOutgoing(video = false)
        factory.last.events.tryEmit(PeerEvent.IceState(IceLinkState.FAILED))
        runCurrent()
        assertEquals(1, network.linkLost)
        c.onSignal(answer("restart-answer"))
        advanceTimeBy(8_100)
        assertEquals(2, network.linkLost)
        assertEquals(2, factory.last.log.count { it == "offer(video=false,restart=true)" })
        c.onSignal(answer("restart-answer-2"))
        factory.last.events.tryEmit(PeerEvent.IceState(IceLinkState.CONNECTED))
        advanceTimeBy(60_000)
        assertEquals(2, factory.last.log.count { it == "offer(video=false,restart=true)" })
        assertEquals(CallPhase.CONNECTED, c.state.value.phase)
        c.hangUp()
        runCurrent()
    }

    @Test
    fun `a network change while the other phone rings restarts ice once it is answered`() = callTest {
        val c = controller(CallDirectionKind.OUTGOING, video = false)
        c.start()
        runCurrent()
        network.handovers.tryEmit(NetworkHandover(0, "wifi", "cellular"))
        advanceTimeBy(400)
        assertTrue(restartOffers().isEmpty())
        c.onSignal(answer())
        runCurrent()
        assertEquals(1, restartOffers().size)
        assertTrue("remoteAnswer(remote-answer)" in factory.last.log)
        c.hangUp()
        runCurrent()
    }

    @Test
    fun `prolonged ice loss ends the call as failed`() = callTest {
        val c = connectOutgoing(video = false)
        factory.last.events.tryEmit(PeerEvent.IceState(IceLinkState.DISCONNECTED))
        runCurrent()
        assertEquals(CallPhase.RECONNECTING, c.state.value.phase)
        advanceTimeBy(60_001)
        assertEquals(CallEndReason.FAILED, c.state.value.endReason)
    }

    @Test
    fun `hold pauses media and resumes`() = callTest {
        val c = connectOutgoing(video = false)
        c.setHeld(true)
        runCurrent()
        assertEquals(CallPhase.ON_HOLD, c.state.value.phase)
        assertFalse(factory.last.micEnabled)
        assertFalse(factory.last.playing)
        c.toggleMute()
        c.toggleMute()
        runCurrent()
        assertFalse(factory.last.micEnabled, "unmuting must not open the microphone of a held call")
        c.setHeld(false)
        runCurrent()
        assertEquals(CallPhase.CONNECTED, c.state.value.phase)
        assertTrue(factory.last.micEnabled)
        assertTrue(factory.last.playing)
        c.hangUp()
        runCurrent()
    }

    @Test
    fun `a connection lost on hold still ends the call once resumed`() = callTest {
        val c = connectOutgoing(video = false)
        c.setHeld(true)
        runCurrent()
        factory.last.events.tryEmit(PeerEvent.IceState(IceLinkState.FAILED))
        runCurrent()
        assertEquals(CallPhase.ON_HOLD, c.state.value.phase)
        c.setHeld(false)
        runCurrent()
        assertEquals(CallPhase.RECONNECTING, c.state.value.phase)
        advanceTimeBy(CallTimeouts().reconnectMs + 1)
        runCurrent()
        assertEquals(CallEndReason.FAILED, c.state.value.endReason)
    }

    @Test
    fun `holding an unanswered call leaves it ringing`() = callTest {
        val c = controller(CallDirectionKind.OUTGOING, video = false)
        c.start()
        c.setHeld(true)
        runCurrent()
        assertEquals(CallPhase.CALLING, c.state.value.phase)
    }

    @Test
    fun `the peer's hold and camera survive a reconnect`() = callTest {
        val c = connectOutgoing(video = true)
        val events = factory.last.events
        events.tryEmit(PeerEvent.DataReceived(CallControlMessage.Held(true).encode()))
        events.tryEmit(PeerEvent.DataReceived(CallControlMessage.CameraOn(false).encode()))
        events.tryEmit(PeerEvent.IceState(IceLinkState.DISCONNECTED))
        events.tryEmit(PeerEvent.IceState(IceLinkState.CONNECTED))
        runCurrent()
        assertEquals(CallPhase.CONNECTED, c.state.value.phase)
        assertTrue(c.state.value.remoteOnHold)
        assertFalse(c.state.value.remoteVideoActive, "a camera the peer turned off stays off")
    }

    @Test
    fun `remote keys for this call are installed`() = callTest {
        val c = connectOutgoing(video = false)
        val envelope = CallKeyEnvelope(callId, 2, ByteArray(32) { 5 })
        keys.incoming.tryEmit(IncomingCallKey("peer:3", envelope))
        runCurrent()
        assertEquals(2, factory.last.config.keyRing.current("peer:3")?.keyIndex)
        assertNull(factory.last.config.keyRing.current("other"))
        c.hangUp()
        runCurrent()
    }

    @Test
    fun `remote video upgrade waits for consent and can be accepted`() = callTest {
        val c = connectOutgoing(video = false)
        c.onSignal(offer("upgrade-offer", video = true))
        runCurrent()
        assertEquals(VideoUpgradeRequest("Alex"), c.state.value.incomingVideoRequest)
        assertFalse("remoteOffer(upgrade-offer)" in factory.last.log, "nothing applied before consent")
        c.acceptVideoUpgrade()
        runCurrent()
        assertTrue("answer(video=true)" in factory.last.log)
        assertTrue(factory.last.cameraOn)
        assertTrue(c.state.value.videoCall)
        assertNull(c.state.value.incomingVideoRequest)
        c.hangUp()
        runCurrent()
    }

    @Test
    fun `turning a voice call into video moves the sound to the speaker`() = callTest {
        val c = connectOutgoing(video = false)
        assertEquals(AudioRoute.EARPIECE, c.state.value.audioRoute)
        c.onSignal(offer("upgrade-offer", video = true))
        runCurrent()
        c.acceptVideoUpgrade()
        runCurrent()
        assertEquals(AudioRoute.SPEAKER, c.state.value.audioRoute)
        c.hangUp()
        runCurrent()
    }

    @Test
    fun `unplugging the headset of a video call goes to the speaker`() = callTest {
        val c = connectOutgoing(video = true)
        audio.state.value = audio.state.value.copy(
            available = persistentListOf(AudioRoute.BLUETOOTH, AudioRoute.EARPIECE, AudioRoute.SPEAKER),
        )
        runCurrent()
        // What AudioSwitch reports when the headset goes away: it falls back to the earpiece.
        audio.state.value = audio.state.value.copy(
            selected = AudioRoute.EARPIECE,
            available = persistentListOf(AudioRoute.EARPIECE, AudioRoute.SPEAKER),
        )
        runCurrent()
        assertEquals(AudioRoute.SPEAKER, c.state.value.audioRoute)
        c.hangUp()
        runCurrent()
    }

    @Test
    fun `declined upgrade answers without our video`() = callTest {
        val c = connectOutgoing(video = false)
        c.onSignal(offer("upgrade-offer", video = true))
        runCurrent()
        c.declineVideoUpgrade()
        runCurrent()
        assertTrue("answer(video=false)" in factory.last.log)
        assertFalse(factory.last.cameraOn)
        assertFalse(c.state.value.videoCall)
        c.hangUp()
        runCurrent()
    }

    @Test
    fun `requesting video renegotiates and learns the peer's answer`() = callTest {
        val c = connectOutgoing(video = false)
        c.setVideoEnabled(true)
        runCurrent()
        val offer = transport.sent.last()
        assertTrue(offer.offer.video)
        assertTrue(c.state.value.outgoingVideoRequestPending)
        c.onSignal(answer("answer-sdp audio"))
        runCurrent()
        assertTrue(c.state.value.videoRequestDeclined)
        assertFalse(c.state.value.remoteVideoActive)
        assertTrue(c.state.value.videoCall, "our camera keeps sending one-way after the peer declined")

        c.requestVideoUpgrade()
        runCurrent()
        c.onSignal(answer("answer-sdp video-send"))
        runCurrent()
        assertFalse(c.state.value.videoRequestDeclined)
        assertTrue(c.state.value.remoteVideoActive)
        c.hangUp()
        runCurrent()
    }

    @Test
    fun `voice renegotiation offer from the peer is answered`() = callTest {
        val c = controller(CallDirectionKind.OUTGOING, video = false)
        c.start()
        runCurrent()
        c.onSignal(answer())
        runCurrent()
        val before = factory.last.log.size
        c.onSignal(offer("late", video = false))
        runCurrent()
        assertEquals(CallSignal.PayloadCase.ANSWER, transport.sent.last().payloadCase)
        assertEquals(before + 2, factory.last.log.size)
        c.hangUp()
        runCurrent()
    }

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

    private fun ringing(device: Int) = signal {
        fromDevice = device
        setRinging(CallSignal.RingingNotice.getDefaultInstance())
    }

    private fun peerKey(index: Int, device: Int = 3) =
        IncomingCallKey("peer:$device", CallKeyEnvelope(callId, index, ByteArray(32) { index.toByte() }))

    @Test
    fun `a key that arrives while the phone still rings opens the media once answered`() = callTest {
        val c = controller(CallDirectionKind.INCOMING, video = false)
        c.ring(offer())
        runCurrent()
        keys.incoming.tryEmit(peerKey(index = 1))
        runCurrent()
        assertTrue(factory.sessions.isEmpty())

        c.answer(withVideo = false)
        runCurrent()
        assertEquals(1, factory.last.config.keyRing.current("peer:3")?.keyIndex)
    }

    @Test
    fun `ringing on several devices, only the one that answers is bound`() = callTest {
        val c = controller(CallDirectionKind.OUTGOING, video = false, remoteDevice = 0)
        c.start()
        runCurrent()
        c.onSignal(ringing(device = 5))
        c.onSignal(ringing(device = 6))
        factory.last.events.tryEmit(PeerEvent.LocalCandidate(IceCandidateSpec("late", null, 0)))
        advanceTimeBy(5_000)
        assertEquals(0, transport.sent.last { it.hasIce() }.toDevice, "every ringing device still needs the candidates")

        c.onSignal(signal { fromDevice = 6; setAnswer(CallSignal.SdpAnswer.newBuilder().setSdp("six")) })
        runCurrent()
        assertTrue(factory.last.remoteParticipant.endsWith(":6"), "frames are decrypted with the key of device 6")
        assertTrue(factory.last.log.indexOf("participant(6)") < factory.last.log.indexOf("remoteAnswer(six)"))

        c.onSignal(signal { fromDevice = 5; setAnswer(CallSignal.SdpAnswer.newBuilder().setSdp("five")) })
        runCurrent()
        assertFalse("remoteAnswer(five)" in factory.last.log, "a second device that picked up late changes nothing")
        c.hangUp()
        runCurrent()
        assertEquals(6, transport.sent.last { it.hasHangup() }.toDevice)
    }

    @Test
    fun `cancelling an unanswered call reaches every device of the callee`() = callTest {
        val c = controller(CallDirectionKind.OUTGOING, video = false, remoteDevice = 0)
        c.start()
        runCurrent()
        c.onSignal(ringing(device = 5))
        runCurrent()
        c.hangUp()
        runCurrent()
        assertEquals(0, transport.sent.last { it.hasHangup() }.toDevice)
    }

    @Test
    fun `hanging up offline releases the microphone at once`() = callTest {
        val c = connectOutgoing(video = false)
        transport.onSend = { awaitCancellation() }
        c.hangUp()
        runCurrent()
        assertEquals(CallPhase.ENDED, c.state.value.phase)
        assertTrue(factory.last.closed)
        assertTrue("stop" in audio.log)
    }

    @Test
    fun `a call placed offline still gives up`() = callTest {
        transport.onSend = { awaitCancellation() }
        val c = controller(CallDirectionKind.OUTGOING, video = false, timeouts = CallTimeouts(noAnswerMs = 10_000))
        c.start()
        runCurrent()
        advanceTimeBy(10_001)
        assertEquals(CallEndReason.NO_ANSWER, c.state.value.endReason)
    }

    @Test
    fun `when both sides renegotiate at once the caller's offer wins`() = callTest {
        val caller = connectOutgoing(video = false)
        caller.requestVideoUpgrade()
        runCurrent()
        caller.onSignal(offer("glare", video = false))
        runCurrent()
        assertFalse("remoteOffer(glare)" in factory.last.log)

        val callee = controller(CallDirectionKind.INCOMING, video = false)
        callee.ring(offer())
        runCurrent()
        callee.answer(withVideo = false)
        runCurrent()
        callee.requestVideoUpgrade()
        runCurrent()
        callee.onSignal(offer("glare", video = false))
        runCurrent()
        assertTrue("remoteOffer(glare)" in factory.last.log)
        assertFalse(callee.state.value.outgoingVideoRequestPending)
    }
}
