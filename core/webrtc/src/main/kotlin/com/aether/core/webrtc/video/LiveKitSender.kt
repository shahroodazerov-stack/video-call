package com.aether.core.webrtc.video

import com.aether.core.common.log.SafeLogger
import io.livekit.android.room.track.LocalVideoTrack
import livekit.org.webrtc.RtpTransceiver

/**
 * Sends a published [LocalVideoTrack] with the layers of [plan]. LiveKit picks the smaller layers itself and offers no
 * way to choose them or to change a rate later. `consumer-rules.pro` keeps the field.
 */
internal fun LocalVideoTrack.applyLayers(plan: VideoSendPlan) {
    if (!plan.enabled) return
    try {
        val sender = (transceiverField.get(this) as RtpTransceiver?)?.sender ?: return
        // LiveKit may be switching a layer on its own thread at the same moment, which voids our change.
        repeat(ATTEMPTS) { if (sender.tuneLayers(plan)) return }
        SafeLogger.w(TAG) { "video layers not applied" }
    } catch (e: IllegalStateException) {
        // Unpublished meanwhile: the sender is gone.
        SafeLogger.w(TAG, e) { "video layers not applied" }
    }
}

private val transceiverField by lazy { LocalVideoTrack::class.java.getDeclaredField("transceiver").apply { isAccessible = true } }
private const val ATTEMPTS = 3
private const val TAG = "LiveKitSender"
