package com.aether.feature.calls.active

import androidx.compose.runtime.Immutable
import com.aether.core.webrtc.audio.AudioRoute
import com.aether.core.webrtc.audio.ns.NoiseSuppressionMode
import com.aether.core.webrtc.pip.CallBannerModel
import com.aether.core.webrtc.session.CallDirectionKind
import com.aether.core.webrtc.session.CallEndReason
import com.aether.core.webrtc.session.CallPhase
import com.aether.core.webrtc.session.CallTelemetry
import com.aether.core.webrtc.session.CallUiState
import com.aether.core.webrtc.session.CameraFacing
import com.aether.core.webrtc.session.ScreenShareProblem
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList

/** What the 1:1 call screen is showing; drives the backdrop, status line and which controls are offered. */
enum class CallStage {
    /** Incoming and ringing on this device: the answer / decline screen. */
    INCOMING,

    /** Outgoing, waiting for the callee's device. */
    CALLING,

    /** Outgoing, the callee's device is ringing. */
    RINGING,
    CONNECTING,
    LIVE,
    RECONNECTING,
    ON_HOLD,
    ENDED,
}

/** Signal health badge + telemetry sheet (codec, RTT, loss %, kbps). */
@Immutable
data class TelemetryUiModel(
    val bars: Int,
    val audioCodec: String?,
    val videoCodec: String?,
    val roundTripTimeMs: Int?,
    val packetLossPercent: Float,
    val sendKbps: Int,
    val receiveKbps: Int,
    val relayed: Boolean,
) {
    /** Badge figure: total live bitrate. */
    val totalKbps: Int get() = sendKbps + receiveKbps

    companion object {
        fun of(t: CallTelemetry) = TelemetryUiModel(
            bars = t.signalBars.coerceIn(0, MAX_BARS),
            audioCodec = t.audioCodec,
            videoCodec = t.videoCodec,
            roundTripTimeMs = t.roundTripTimeMs,
            packetLossPercent = t.packetLossPercent,
            sendKbps = t.sendKbps,
            receiveKbps = t.receiveKbps,
            relayed = t.relayed,
        )

        const val MAX_BARS = 4
    }
}

/** Everything the 1:1 call screen renders; derived from the engine's [CallUiState] by [CallScreenMapper]. */
@Immutable
data class CallScreenUiModel(
    val callId: String,
    /** Stable monogram seed (hex user id), never the editable display name. */
    val peerId: String,
    val peerName: String,
    val stage: CallStage,
    /** Elapsed `m:ss` / `h:mm:ss` while live. */
    val elapsed: String? = null,
    val videoCall: Boolean = false,
    val localVideoOn: Boolean = false,
    /** Remote video is flowing and should replace the mesh backdrop. */
    val remoteVideoVisible: Boolean = false,
    val frontCamera: Boolean = true,
    val micMuted: Boolean = false,
    val remoteMuted: Boolean = false,
    val audioRoute: AudioRoute? = null,
    val audioRoutes: ImmutableList<AudioRoute> = persistentListOf(),
    val audioRouteName: String? = null,
    val audioOnlySaver: Boolean = false,
    /** The Audio-First FSM paused video: show the calm "Weak signal · Voice prioritized" pill. */
    val weakSignal: Boolean = false,
    val telemetry: TelemetryUiModel? = null,
    /** Phase 150: the peer asks to turn on video (consent prompt). */
    val videoRequestFrom: String? = null,
    val outgoingVideoRequestPending: Boolean = false,
    val videoRequestDeclined: Boolean = false,
    val addFailed: Boolean = false,
    val screenSharing: Boolean = false,
    /** The remote video is the peer's screen: shown whole, never cropped. */
    val remoteScreenSharing: Boolean = false,
    val screenShareProblem: ScreenShareProblem? = null,
    val noiseMode: NoiseSuppressionMode = NoiseSuppressionMode.STANDARD,
    val endReason: CallEndReason? = null,
) {
    val controlsEnabled: Boolean get() = stage != CallStage.ENDED && stage != CallStage.INCOMING
    val incoming: Boolean get() = stage == CallStage.INCOMING
}

object CallScreenMapper {
    fun stageOf(state: CallUiState): CallStage = when (state.phase) {
        CallPhase.CALLING -> CallStage.CALLING
        CallPhase.RINGING_REMOTE -> CallStage.RINGING
        CallPhase.RINGING_LOCAL -> if (state.direction == CallDirectionKind.INCOMING) CallStage.INCOMING else CallStage.RINGING
        CallPhase.CONNECTING -> CallStage.CONNECTING
        CallPhase.CONNECTED -> if (state.remoteOnHold) CallStage.ON_HOLD else CallStage.LIVE
        CallPhase.RECONNECTING -> CallStage.RECONNECTING
        CallPhase.ON_HOLD -> CallStage.ON_HOLD
        CallPhase.ENDED -> CallStage.ENDED
    }

    fun map(state: CallUiState, nowMillis: Long, noiseMode: NoiseSuppressionMode = NoiseSuppressionMode.STANDARD): CallScreenUiModel {
        val stage = stageOf(state)
        val elapsed = if (stage == CallStage.LIVE || stage == CallStage.RECONNECTING || stage == CallStage.ON_HOLD) {
            state.connectedAtMillis?.let { CallBannerModel.elapsed(nowMillis - it) }
        } else {
            null
        }
        val videoFlowing = state.videoCall && !state.audioOnlySaver && !state.videoPausedByNetwork
        return CallScreenUiModel(
            callId = state.callId,
            peerId = state.peer.userId.joinToString("") { "%02x".format(it) },
            peerName = state.peer.displayName,
            stage = stage,
            elapsed = elapsed,
            videoCall = state.videoCall,
            localVideoOn = videoFlowing && state.localVideoEnabled,
            // Our weak uplink says nothing of what reaches us, and a paused screen can still be read.
            remoteVideoVisible = state.remoteVideoActive && (videoFlowing || state.showsRemoteScreen()),
            frontCamera = state.cameraFacing == CameraFacing.FRONT,
            micMuted = state.micMuted,
            remoteMuted = state.remoteMuted,
            audioRoute = state.audioRoute,
            audioRoutes = state.availableAudioRoutes.toImmutableList(),
            audioRouteName = state.audioRouteName,
            audioOnlySaver = state.audioOnlySaver,
            weakSignal = state.videoPausedByNetwork || state.networkPill != null,
            telemetry = state.telemetry?.let(TelemetryUiModel::of),
            videoRequestFrom = state.incomingVideoRequest?.fromName,
            outgoingVideoRequestPending = state.outgoingVideoRequestPending,
            videoRequestDeclined = state.videoRequestDeclined,
            addFailed = state.addFailed,
            screenSharing = state.screenSharing,
            remoteScreenSharing = state.remoteScreenSharing,
            screenShareProblem = state.screenShareProblem,
            noiseMode = noiseMode,
            endReason = state.endReason,
        )
    }

    private fun CallUiState.showsRemoteScreen() = remoteScreenSharing && videoCall && !audioOnlySaver
}
