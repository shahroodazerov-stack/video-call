package com.aether.core.webrtc.session

import com.aether.core.webrtc.e2ee.CallMediaKeyRing
import com.aether.core.webrtc.ice.IceCandidateSpec
import com.aether.core.webrtc.ice.IceLinkState
import com.aether.core.webrtc.ice.IceServerSpec
import com.aether.core.webrtc.net.CallNetworkProfile
import com.aether.core.webrtc.screenshare.ScreenShareRequest
import com.aether.core.webrtc.sdp.VoicePlan
import com.aether.core.webrtc.stats.CallStatsSample
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import livekit.org.webrtc.VideoTrack

sealed interface PeerEvent {
    data class LocalCandidate(val candidate: IceCandidateSpec) : PeerEvent
    data class IceState(val state: IceLinkState) : PeerEvent
    class DataReceived(val bytes: ByteArray) : PeerEvent
    data object DataChannelOpen : PeerEvent
}

/** Native tracks for renderers (`SurfaceViewRenderer` / `TextureViewRenderer` with the factory's EGL context). */
data class CallVideoTracks(val local: VideoTrack? = null, val remote: VideoTrack? = null)

data class PeerSessionConfig(
    val iceServers: List<IceServerSpec>,
    val profile: CallNetworkProfile,
    /** The callee is the polite peer in perfect negotiation (rolls back on offer glare). */
    val polite: Boolean,
    val localParticipantId: String,
    /** The peer device, or device 0 while a caller does not know yet which one will answer. */
    val remoteParticipantId: String,
    val keyRing: CallMediaKeyRing,
    val relayOnly: Boolean = false,
)

/**
 * One 1:1 media session (a PeerConnection). Abstracted so the call state machine is testable without native code.
 * All SDP returned/accepted here is already munged (Opus 6–32 kbps, ptime) for the current network profile.
 */
interface PeerSession {
    val events: Flow<PeerEvent>
    val videoTracks: StateFlow<CallVideoTracks>

    suspend fun createOffer(withVideo: Boolean, iceRestart: Boolean = false): String
    suspend fun createAnswer(withVideo: Boolean): String
    suspend fun setRemoteOffer(sdp: String)
    suspend fun setRemoteAnswer(sdp: String)

    /**
     * Names the device whose media this connection receives. A caller rings every device of the callee, so it learns
     * the participant only from the answer and must set it before [setRemoteAnswer]: that call creates the receivers,
     * and each one decrypts with the keys of the participant known at that moment.
     */
    fun bindParticipant(participantId: String)
    fun addRemoteCandidate(candidate: IceCandidateSpec)

    fun setMicrophoneEnabled(enabled: Boolean)

    /** Plays or silences the peer's voice (a call on hold is silent both ways). */
    fun setPlaybackEnabled(enabled: Boolean)

    /** Starts/stops the camera; returns `false` when no camera could be opened. */
    suspend fun setCameraEnabled(enabled: Boolean): Boolean
    suspend fun switchCamera(): Boolean

    /**
     * Pauses/resumes video *encoding* without tearing down the track (degradation FSM). [slideshow] keeps the rate of
     * what is sent under what a very weak link carries beside the voice.
     */
    fun setVideoSendAllowed(allowed: Boolean, slideshow: Boolean = false)

    /** Changes how our voice is sent, at once and without a word to the other side. */
    suspend fun applyVoice(plan: VoicePlan)

    /** The bandwidth estimate, once a second: the picture follows it with its size. */
    fun onUplink(bps: Long)

    /** Replaces the STUN and TURN servers: the first ones may have expired, or not been there when the call began. */
    fun updateIceServers(servers: List<IceServerSpec>)
    fun applyNetworkProfile(profile: CallNetworkProfile)

    /** Whether the remote description currently negotiates a video m-line with media flowing to us. */
    fun remoteOffersVideo(sdp: String): Boolean

    /**
     * Phase 155: replaces the camera with a capture of the screen (1080p @ 10 fps, resolution-preserving) and, when
     * requested on Android 10+, mixes system audio into the microphone. [onStopped] fires if the system revokes the
     * projection. Returns `false` when capture could not start.
     */
    suspend fun startScreenShare(request: ScreenShareRequest, onStopped: () -> Unit): Boolean
    fun stopScreenShare()

    suspend fun stats(): CallStatsSample?
    fun sendData(bytes: ByteArray): Boolean
    fun close()
}

fun interface PeerSessionFactory {
    fun create(config: PeerSessionConfig): PeerSession
}
