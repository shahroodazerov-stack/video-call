package com.aether.core.webrtc.session

import com.aether.core.webrtc.audio.AudioRoute
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf

enum class CallDirectionKind { INCOMING, OUTGOING }

enum class CallPhase {
    /** Outgoing: offer sent, waiting for the callee's device to ring. */
    CALLING,

    /** Outgoing: the callee's device is ringing. */
    RINGING_REMOTE,

    /** Incoming: our device is ringing. */
    RINGING_LOCAL,

    /** Answered; ICE/DTLS connecting. */
    CONNECTING,
    CONNECTED,

    /** Media interrupted (handover / ICE restart in progress). */
    RECONNECTING,
    ON_HOLD,
    ENDED,
}

enum class CallEndReason {
    HANGUP_LOCAL,
    HANGUP_REMOTE,
    DECLINED,
    BUSY,
    NO_ANSWER,
    FAILED,
    ANSWERED_ELSEWHERE,
    MISSED,
    CANCELLED,

    /** Goes on in a call room on this device. */
    MOVED,
}

enum class CameraFacing {
    FRONT,
    BACK,
    ;

    fun flipped(): CameraFacing = if (this == FRONT) BACK else FRONT
}

/** Remote party of a 1:1 call. [userId] is the 16-byte ULID of the account. */
data class CallPeer(val userId: ByteArray, val displayName: String) {
    override fun equals(other: Any?): Boolean =
        other is CallPeer && userId.contentEquals(other.userId) && displayName == other.displayName
    override fun hashCode(): Int = userId.contentHashCode() * 31 + displayName.hashCode()
}

/** Signal health badge data (tap to inspect codec, RTT, loss %, kbps). */
data class CallTelemetry(
    val audioCodec: String?,
    val videoCodec: String?,
    val roundTripTimeMs: Int?,
    val packetLossPercent: Float,
    val sendKbps: Int,
    val receiveKbps: Int,
    val relayed: Boolean,
    /** 0–4 signal bars. */
    val signalBars: Int,
)

enum class ScreenShareProblem {
    /** The network carries voice only (2G). */
    WEAK_NETWORK,

    /** Android did not allow the capture, or the room did not take it. */
    REFUSED,

    /** The peer of a voice call did not want to see it. */
    DECLINED,
}

/** Mid-call video escalation consent (Phase 150). */
data class VideoUpgradeRequest(val fromName: String) {
    val prompt: String get() = "$fromName wants to turn on video"
}

/**
 * Everything the 1:1 call screen renders. Immutable; collections are `kotlinx.collections.immutable`.
 * (`:feature:calls` should list `com.aether.core.webrtc.session.*` in the Compose stability configuration.)
 */
data class CallUiState(
    val callId: String,
    val peer: CallPeer,
    val direction: CallDirectionKind,
    val phase: CallPhase,
    /** Video is negotiated on this call (either side may still have its camera off). */
    val videoCall: Boolean,
    val localVideoEnabled: Boolean,
    val remoteVideoActive: Boolean,
    val micMuted: Boolean = false,
    val remoteMuted: Boolean = false,
    /** The peer put us on hold (it took another call). */
    val remoteOnHold: Boolean = false,
    val audioRoute: AudioRoute? = null,
    val availableAudioRoutes: ImmutableList<AudioRoute> = persistentListOf(),
    val audioRouteName: String? = null,
    val cameraFacing: CameraFacing = CameraFacing.FRONT,
    val audioOnlySaver: Boolean = false,
    /** Calm network pill, e.g. "Weak signal · Voice prioritized". */
    val networkPill: String? = null,
    val videoPausedByNetwork: Boolean = false,
    val telemetry: CallTelemetry? = null,
    val connectedAtMillis: Long? = null,
    val incomingVideoRequest: VideoUpgradeRequest? = null,
    val outgoingVideoRequestPending: Boolean = false,
    val videoRequestDeclined: Boolean = false,
    val lastHandoverBlipMs: Long? = null,
    /** We are presenting our screen (drives the floating red "Stop sharing" pill). */
    val screenSharing: Boolean = false,
    /** The peer's video is its screen, to be shown whole. */
    val remoteScreenSharing: Boolean = false,
    /** Why the screen is not shared although the user asked for it; gone after a few seconds. */
    val screenShareProblem: ScreenShareProblem? = null,
    /** Someone could not be added to the call. */
    val addFailed: Boolean = false,
    val endReason: CallEndReason? = null,
) {
    val isActive: Boolean get() = phase != CallPhase.ENDED
    val isRinging: Boolean get() = phase == CallPhase.RINGING_LOCAL
}

/** Identity of this device in call signaling (bound in `:app`). */
interface LocalCallIdentity {
    val userId: ByteArray
    val deviceId: Int
}

/** Resolves a peer's display name for notifications / Telecom (bound in `:app`, reads Room). */
fun interface CallPeerResolver {
    suspend fun displayName(userId: ByteArray): String

    /** How an incoming call from [userId] is treated before anything rings. */
    suspend fun screen(userId: ByteArray): CallScreening = CallScreening.RING
}

/** Incoming-call screening: ring normally, log as missed without ringing, or drop without a trace. */
enum class CallScreening {
    RING,

    /** "Silence unknown callers": the call shows in call history as missed, nothing rings. */
    SILENCE,

    /** The caller is blocked: no ring, no notification, no history entry. */
    DROP,
}
