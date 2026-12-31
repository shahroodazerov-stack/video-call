package com.aether.core.webrtc.pip

import androidx.annotation.StringRes
import com.aether.core.webrtc.R
import com.aether.core.webrtc.notification.CallIntents
import com.aether.core.webrtc.session.CallPhase
import com.aether.core.webrtc.session.CallUiState

/** One PiP `RemoteAction`, platform-free so the policy is unit-testable. */
data class PipActionSpec(val action: String, @StringRes val title: Int, val iconRes: Int)

/**
 * What the system PiP window of a call should show (Phase 152). `null` from [of] means PiP is not offered (no video,
 * or the call is not in progress) and the call screen should finish to the in-app banner instead.
 */
data class CallPipSpec(
    val callId: String,
    val aspectNumerator: Int,
    val aspectDenominator: Int,
    val actions: List<PipActionSpec>,
    /** Android 12+: enter PiP automatically on Home/gesture navigation. */
    val autoEnter: Boolean,
) {
    companion object {
        /** Android's PiP aspect ratio bounds: 1:2.39 … 2.39:1. */
        const val MAX_RATIO = 2.39
        private const val DEFAULT_W = 9
        private const val DEFAULT_H = 16

        fun of(
            state: CallUiState?,
            remoteWidth: Int = 0,
            remoteHeight: Int = 0,
            icons: PipIcons = PipIcons.DEFAULT,
        ): CallPipSpec? {
            if (state == null || !state.videoCall) return null
            val live = state.phase == CallPhase.CONNECTED || state.phase == CallPhase.RECONNECTING ||
                state.phase == CallPhase.CONNECTING
            if (!live) return null
            val (w, h) = clampRatio(remoteWidth, remoteHeight)
            val controls = actions(state.micMuted, icons)
            return CallPipSpec(state.callId, w, h, controls, autoEnter = state.phase == CallPhase.CONNECTED)
        }

        /** A group call floats once it is connected and somebody's picture is on it; its tiles fill a portrait window. */
        fun ofGroup(
            roomId: String,
            connected: Boolean,
            video: Boolean,
            micMuted: Boolean,
            icons: PipIcons = PipIcons.DEFAULT,
        ): CallPipSpec? {
            if (!connected || !video) return null
            return CallPipSpec(roomId, DEFAULT_W, DEFAULT_H, actions(micMuted, icons), autoEnter = true)
        }

        private fun actions(micMuted: Boolean, icons: PipIcons): List<PipActionSpec> {
            val mute = if (micMuted) {
                PipActionSpec(CallIntents.ACTION_TOGGLE_MUTE, R.string.webrtc_unmute, icons.micOff)
            } else {
                PipActionSpec(CallIntents.ACTION_TOGGLE_MUTE, R.string.webrtc_mute, icons.mic)
            }
            return listOf(mute, PipActionSpec(CallIntents.ACTION_HANG_UP, R.string.webrtc_hang_up, icons.hangUp))
        }

        /** Keeps the remote video's ratio when legal, otherwise clamps it; portrait 9:16 when unknown. */
        fun clampRatio(width: Int, height: Int): Pair<Int, Int> {
            if (width <= 0 || height <= 0) return DEFAULT_W to DEFAULT_H
            val ratio = width.toDouble() / height
            return when {
                ratio > MAX_RATIO -> MAX_RATIO_NUM to RATIO_SCALE
                ratio < 1 / MAX_RATIO -> RATIO_SCALE to MAX_RATIO_NUM
                else -> width to height
            }
        }

        private const val RATIO_SCALE = 100
        private const val MAX_RATIO_NUM = 239
    }
}

/** Drawable resources for the PiP actions (defaults are the engine's own call icons). */
data class PipIcons(val mic: Int, val micOff: Int, val hangUp: Int) {
    companion object {
        val DEFAULT = PipIcons(
            mic = R.drawable.ic_call_mic,
            micOff = R.drawable.ic_call_mic_off,
            hangUp = R.drawable.ic_call_end,
        )
    }
}
