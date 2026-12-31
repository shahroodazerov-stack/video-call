package com.aether.core.webrtc.session

import com.aether.core.common.time.Clock
import com.aether.core.webrtc.audio.AudioRouting
import com.aether.core.webrtc.e2ee.CallKeyDistributor
import com.aether.core.webrtc.ice.IceServerSpec
import com.aether.core.webrtc.net.CallNetworkSignals
import com.aether.core.webrtc.signaling.CallSignalingTransport
import kotlinx.coroutines.CoroutineDispatcher

data class CallTimeouts(
    /** Outgoing call gives up after this long without an answer. */
    val noAnswerMs: Long = 45_000,
    /** Incoming call stops ringing (missed) after this long. */
    val ringMs: Long = 50_000,
    /**
     * An answered call that cannot be connected at first is ended as FAILED after this long. Once it was connected it has
     * no such limit: it waits for the network until someone hangs up.
     */
    val connectMs: Long = 120_000,
)

/** Collaborators of a [CallSessionController]; assembled by [CallManager]. */
class CallSessionDeps(
    val transport: CallSignalingTransport,
    val peerSessionFactory: PeerSessionFactory,
    val iceServers: suspend (callId: ByteArray) -> List<IceServerSpec>,
    val network: CallNetworkSignals,
    val keyDistributor: CallKeyDistributor,
    val audioRouting: AudioRouting,
    val identity: LocalCallIdentity,
    val clock: Clock,
    /** Must be single-threaded (e.g. `limitedParallelism(1)`): the controller's state is confined to it. */
    val dispatcher: CoroutineDispatcher,
    val timeouts: CallTimeouts = CallTimeouts(),
    /** Relay-only ICE ("protect IP address"), read once per peer connection. */
    val relayOnly: suspend () -> Boolean = { false },
)
