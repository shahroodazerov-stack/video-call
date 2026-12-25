package com.aether.core.webrtc.telecom

import com.aether.core.webrtc.audio.AudioRoute

/** System audio endpoint reported by Telecom (earpiece, speaker, wired headset, Bluetooth, streaming/watch). */
enum class TelecomAudioEndpoint { EARPIECE, SPEAKER, WIRED_HEADSET, BLUETOOTH, STREAMING, UNKNOWN }

internal val AudioRoute.endpoint: TelecomAudioEndpoint
    get() = when (this) {
        AudioRoute.EARPIECE -> TelecomAudioEndpoint.EARPIECE
        AudioRoute.SPEAKER -> TelecomAudioEndpoint.SPEAKER
        AudioRoute.WIRED_HEADSET -> TelecomAudioEndpoint.WIRED_HEADSET
        AudioRoute.BLUETOOTH -> TelecomAudioEndpoint.BLUETOOTH
    }

/**
 * User/system actions that reach Aether through Android Telecom: the system in-call UI, Bluetooth/car-kit/headset
 * buttons, wearables, and GSM call-waiting. Implemented by [com.aether.core.webrtc.session.CallManager].
 */
interface TelecomCallEvents {
    fun onAnswer(callId: String, withVideo: Boolean)
    fun onReject(callId: String)
    fun onDisconnect(callId: String)

    /** Another (e.g. cellular) call took the foreground; [held] = `false` when it ended. */
    fun onHold(callId: String, held: Boolean)
    fun onMuteRequested(callId: String, muted: Boolean)
    fun onAudioEndpoint(callId: String, endpoint: TelecomAudioEndpoint)

    /** Telecom allows this self-managed call to show its own incoming UI (notification + full-screen intent). */
    fun onShowIncomingCallUi(callId: String)

    /** Volume-down / power while ringing: stop the ringtone but keep ringing. */
    fun onSilence(callId: String)

    /** Telecom refused the call (e.g. an emergency call is active, or too many calls). */
    fun onTelecomFailure(callId: String, incoming: Boolean)
}
