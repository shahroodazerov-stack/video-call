package com.aether.core.webrtc.testing

import com.aether.core.webrtc.audio.AudioRoute
import com.aether.core.webrtc.audio.AudioRouteState
import com.aether.core.webrtc.audio.AudioRouting
import com.aether.core.webrtc.e2ee.CallKeyDistributor
import com.aether.core.webrtc.e2ee.CallKeyEnvelope
import com.aether.core.webrtc.e2ee.IncomingCallKey
import com.aether.core.webrtc.ice.IceCandidateSpec
import com.aether.core.webrtc.ice.IceServerSpec
import com.aether.core.webrtc.net.CallNetworkProfile
import com.aether.core.webrtc.net.CallNetworkSignals
import com.aether.core.webrtc.net.NetworkHandover
import com.aether.core.webrtc.screenshare.ScreenShareRequest
import com.aether.core.webrtc.sdp.VoiceLevel
import com.aether.core.webrtc.sdp.VoicePlan
import com.aether.core.webrtc.session.CallVideoTracks
import com.aether.core.webrtc.session.LocalCallIdentity
import com.aether.core.webrtc.session.PeerEvent
import com.aether.core.webrtc.session.PeerSession
import com.aether.core.webrtc.session.PeerSessionConfig
import com.aether.core.webrtc.session.PeerSessionFactory
import com.aether.core.webrtc.stats.CallStatsSample
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

class FakePeerSession(val config: PeerSessionConfig, private val gathered: List<IceCandidateSpec> = emptyList()) : PeerSession {
    override val events = MutableSharedFlow<PeerEvent>(extraBufferCapacity = 64)
    override val videoTracks: StateFlow<CallVideoTracks> = MutableStateFlow(CallVideoTracks())
    val log = mutableListOf<String>()
    val remoteCandidates = mutableListOf<IceCandidateSpec>()
    val sentData = mutableListOf<ByteArray>()
    var micEnabled = true
    var cameraOn = false
    var videoSending = true
    var voice = VoicePlan(VoiceLevel.best(config.profile))
    var profile: CallNetworkProfile = config.profile
    var closed = false
    var statsProvider: () -> CallStatsSample? = { null }

    /** Like libwebrtc, which reports them while the description is being applied and does not wait for a listener. */
    private fun gather() = gathered.forEach { events.tryEmit(PeerEvent.LocalCandidate(it)) }

    override suspend fun createOffer(withVideo: Boolean, iceRestart: Boolean): String {
        log += "offer(video=$withVideo,restart=$iceRestart)"
        gather()
        return "offer-sdp video=$withVideo restart=$iceRestart"
    }

    override suspend fun createAnswer(withVideo: Boolean): String {
        log += "answer(video=$withVideo)"
        gather()
        return if (withVideo) "answer-sdp video-send" else "answer-sdp audio"
    }

    override suspend fun setRemoteOffer(sdp: String) {
        log += "remoteOffer($sdp)"
    }

    override suspend fun setRemoteAnswer(sdp: String) {
        log += "remoteAnswer($sdp)"
    }

    var remoteParticipant = config.remoteParticipantId
    override fun bindParticipant(participantId: String) {
        remoteParticipant = participantId
        log += "participant(${participantId.substringAfterLast(':')})"
    }

    override fun addRemoteCandidate(candidate: IceCandidateSpec) {
        remoteCandidates += candidate
    }

    override fun setMicrophoneEnabled(enabled: Boolean) {
        micEnabled = enabled
    }

    var playing = true
    override fun setPlaybackEnabled(enabled: Boolean) {
        playing = enabled
    }

    override suspend fun setCameraEnabled(enabled: Boolean): Boolean {
        cameraOn = enabled
        return true
    }

    override suspend fun switchCamera(): Boolean = cameraOn

    var slideshow = false
    override fun setVideoSendAllowed(allowed: Boolean, slideshow: Boolean) {
        videoSending = allowed
        this.slideshow = slideshow
    }

    override suspend fun applyVoice(plan: VoicePlan) {
        voice = plan
    }

    val uplinks = mutableListOf<Long>()
    override fun onUplink(bps: Long) {
        uplinks += bps
    }

    var iceServers = config.iceServers
    override fun updateIceServers(servers: List<IceServerSpec>) {
        iceServers = servers
    }

    override fun applyNetworkProfile(profile: CallNetworkProfile) {
        this.profile = profile
    }

    override fun remoteOffersVideo(sdp: String): Boolean = sdp.contains("video-send")

    var sharing = false
    var onShareStopped: (() -> Unit)? = null
    var shareSucceeds = true

    override suspend fun startScreenShare(request: ScreenShareRequest, onStopped: () -> Unit): Boolean {
        if (!shareSucceeds) return false
        sharing = true
        cameraOn = false
        onShareStopped = onStopped
        return true
    }

    override fun stopScreenShare() {
        sharing = false
    }

    override suspend fun stats(): CallStatsSample? = statsProvider()

    override fun sendData(bytes: ByteArray): Boolean {
        sentData += bytes
        return true
    }

    override fun close() {
        closed = true
    }
}

class FakePeerSessionFactory : PeerSessionFactory {
    val sessions = mutableListOf<FakePeerSession>()
    val last: FakePeerSession get() = sessions.last()

    /** Reported by every session as soon as it makes an offer or an answer. */
    var gathered: List<IceCandidateSpec> = emptyList()

    override fun create(config: PeerSessionConfig): PeerSession = FakePeerSession(config, gathered).also { sessions += it }
}

class FakeNetworkSignals(initial: CallNetworkProfile = CallNetworkProfile.STANDARD_4G) : CallNetworkSignals {
    override val profile = MutableStateFlow(initial)
    override val handovers = MutableSharedFlow<NetworkHandover>(extraBufferCapacity = 8)
    val callRtts = mutableListOf<Long>()
    override fun onCallRtt(millis: Long) {
        callRtts += millis
    }
    var linkLost = 0
    override fun onCallLinkLost() {
        linkLost++
    }
}

class FakeKeyDistributor : CallKeyDistributor {
    val sent = mutableListOf<Pair<List<String>, CallKeyEnvelope>>()
    override val incoming = MutableSharedFlow<IncomingCallKey>(extraBufferCapacity = 8)
    override suspend fun send(callId: ByteArray, recipients: List<String>, envelope: CallKeyEnvelope) {
        sent += recipients to envelope
    }
}

class FakeAudioRouting : AudioRouting {
    override val state = MutableStateFlow(AudioRouteState.EMPTY)
    val log = mutableListOf<String>()
    override fun start() {
        log += "start"
        state.value = AudioRouteState(null, persistentListOf(AudioRoute.EARPIECE, AudioRoute.SPEAKER))
    }
    override fun activate() {
        log += "activate"
    }
    override fun select(route: AudioRoute) {
        log += "select:$route"
        state.value = state.value.copy(selected = route)
    }
    override fun stop() {
        log += "stop"
    }
}

class FakeIdentity(override val userId: ByteArray = ByteArray(16) { 1 }, override val deviceId: Int = 1) : LocalCallIdentity
