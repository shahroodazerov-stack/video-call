package com.aether.core.webrtc.session

import com.aether.core.common.time.FakeClock
import com.aether.core.proto.wire.CallSignal
import com.aether.core.webrtc.ice.IceLinkState
import com.aether.core.webrtc.testing.FakeAudioRouting
import com.aether.core.webrtc.testing.FakeIdentity
import com.aether.core.webrtc.testing.FakeKeyDistributor
import com.aether.core.webrtc.testing.FakeNetworkSignals
import com.aether.core.webrtc.testing.FakePeerSessionFactory
import com.aether.core.webrtc.testing.FakeSignalingTransport
import com.google.protobuf.ByteString
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/** A [CallSessionController] on fakes, connected or not, for the tests of what it does. */
@OptIn(ExperimentalCoroutinesApi::class)
abstract class CallSessionFixture {
    protected val peerId = ByteArray(16) { 2 }
    protected val callId = ByteArray(16) { 9 }
    protected val transport = FakeSignalingTransport()
    protected val factory = FakePeerSessionFactory()
    protected val network = FakeNetworkSignals()
    protected val keys = FakeKeyDistributor()
    protected val audio = FakeAudioRouting()
    protected val clock = FakeClock()

    private val controllers = mutableListOf<CallSessionController>()

    /** Ends every controller even when an assertion fails, so their 1 s stats loops do not keep the scheduler busy. */
    protected fun callTest(body: suspend TestScope.() -> Unit): TestResult = runTest {
        try {
            body()
        } finally {
            controllers.forEach { it.fail() }
            runCurrent()
        }
    }

    protected fun TestScope.controller(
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

    protected fun signal(build: CallSignal.Builder.() -> Unit): CallSignal = CallSignal.newBuilder()
        .setCallId(ByteString.copyFrom(callId))
        .setFromUser(ByteString.copyFrom(peerId))
        .setFromDevice(3)
        .apply(build)
        .build()

    protected fun offer(sdp: String = "remote-offer", video: Boolean = false) =
        signal { setOffer(CallSignal.SdpOffer.newBuilder().setSdp(sdp).setVideo(video)) }

    protected fun answer(sdp: String = "remote-answer") = signal { setAnswer(CallSignal.SdpAnswer.newBuilder().setSdp(sdp)) }

    protected fun hangup(reason: CallSignal.HangupDetail.Reason) =
        signal { setHangup(CallSignal.HangupDetail.newBuilder().setReason(reason)) }

    protected fun sentCases() = transport.sent.map { it.payloadCase }

    protected fun TestScope.connectOutgoing(video: Boolean): CallSessionController {
        val c = controller(CallDirectionKind.OUTGOING, video)
        c.start()
        runCurrent()
        c.onSignal(answer())
        runCurrent()
        factory.last.events.tryEmit(PeerEvent.IceState(IceLinkState.CONNECTED))
        runCurrent()
        return c
    }
}
