package com.aether.core.webrtc.pip

import androidx.annotation.StringRes
import com.aether.core.common.time.Clock
import com.aether.core.webrtc.R
import com.aether.core.webrtc.group.GroupCallManager
import com.aether.core.webrtc.group.GroupCallPhase
import com.aether.core.webrtc.group.GroupCallState
import com.aether.core.webrtc.session.CallManager
import com.aether.core.webrtc.session.CallPhase
import com.aether.core.webrtc.session.CallUiState
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf

/** The pulsing emerald "Tap to return to call" bar shown above chats while a call runs in the background. */
data class CallBannerModel(
    val callId: String,
    val peerName: String,
    /** The elapsed `m:ss` / `h:mm:ss` of a connected call; empty while [statusRes] says what the call is doing. */
    val status: String,
    val muted: Boolean,
    val video: Boolean,
    /** The pulse animates while the call is live; it stops (solid bar) while reconnecting or on hold. */
    val pulsing: Boolean,
    /** "Calling…", "Ringing…", "Reconnecting…" or "On hold". */
    @StringRes val statusRes: Int? = null,
) {
    companion object {
        fun of(state: CallUiState, nowMillis: Long): CallBannerModel? {
            val statusRes = when (state.phase) {
                CallPhase.CALLING -> R.string.webrtc_status_calling
                CallPhase.RINGING_REMOTE -> R.string.webrtc_status_ringing
                CallPhase.CONNECTING -> R.string.webrtc_status_connecting
                CallPhase.RECONNECTING -> R.string.webrtc_status_reconnecting
                CallPhase.ON_HOLD -> R.string.webrtc_status_on_hold
                CallPhase.CONNECTED -> null
                // Ringing calls use the full-screen incoming UI, not the banner.
                CallPhase.RINGING_LOCAL, CallPhase.ENDED -> return null
            }
            val status = if (statusRes == null) elapsed(nowMillis - (state.connectedAtMillis ?: nowMillis)) else ""
            return CallBannerModel(
                callId = state.callId,
                peerName = state.peer.displayName,
                status = status,
                muted = state.micMuted,
                video = state.videoCall,
                pulsing = state.phase == CallPhase.CONNECTED,
                statusRes = statusRes,
            )
        }

        fun of(state: GroupCallState, nowMillis: Long): CallBannerModel? {
            val statusRes = when (state.phase) {
                GroupCallPhase.CONNECTING -> R.string.webrtc_status_connecting
                GroupCallPhase.RECONNECTING -> R.string.webrtc_status_reconnecting
                GroupCallPhase.CONNECTED -> null
                GroupCallPhase.ENDED -> return null
            }
            val status = if (statusRes == null) elapsed(nowMillis - (state.connectedAtMillis ?: nowMillis)) else ""
            return CallBannerModel(
                callId = state.roomId,
                peerName = state.title,
                status = status,
                muted = state.micMuted,
                video = state.cameraOn,
                pulsing = state.phase == GroupCallPhase.CONNECTED,
                statusRes = statusRes,
            )
        }

        fun elapsed(millis: Long): String {
            val total = (millis / MILLIS).coerceAtLeast(0)
            val h = total / SECONDS_PER_HOUR
            val m = total % SECONDS_PER_HOUR / SECONDS_PER_MINUTE
            val s = total % SECONDS_PER_MINUTE
            return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
        }

        private const val MILLIS = 1_000L
        private const val SECONDS_PER_MINUTE = 60L
        private const val SECONDS_PER_HOUR = 3_600L
    }
}

/**
 * Drives the in-app ongoing-call banner (Phase 152): visible while a call is active and the call screen is not in the
 * foreground (the call Activity reports [setCallScreenVisible]; PiP counts as not visible inside the app). The
 * elapsed timer ticks once a second only while the banner is shown.
 */
@Singleton
class OngoingCallBanner internal constructor(
    callState: Flow<CallUiState?>,
    private val clock: Clock,
    groupState: Flow<GroupCallState?> = flowOf(null),
) {
    @Inject
    constructor(manager: CallManager, clock: Clock, groupCalls: GroupCallManager) : this(manager.callState, clock, groupCalls.state)

    private val callScreenVisible = MutableStateFlow(false)
    val isCallScreenVisible: StateFlow<Boolean> = callScreenVisible.asStateFlow()

    fun setCallScreenVisible(visible: Boolean) {
        callScreenVisible.value = visible
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val banner: Flow<CallBannerModel?> = combine(callState, groupState, callScreenVisible) { call, group, visible ->
        { now: Long -> if (visible) null else call?.let { CallBannerModel.of(it, now) } ?: group?.let { CallBannerModel.of(it, now) } }
    }
        .flatMapLatest { modelAt ->
            flow {
                while (true) {
                    val model = modelAt(clock.nowMillis())
                    emit(model)
                    // Only a connected call shows a running time.
                    if (model?.pulsing != true) break
                    delay(TICK_MS)
                }
            }
        }
        .distinctUntilChanged()

    private companion object {
        const val TICK_MS = 1_000L
    }
}
