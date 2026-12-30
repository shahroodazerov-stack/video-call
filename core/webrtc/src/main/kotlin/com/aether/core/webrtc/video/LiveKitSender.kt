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
        val sender = sender() ?: return
        // LiveKit may be switching a layer on its own thread at the same moment, which voids our change.
        repeat(ATTEMPTS) { if (sender.tuneLayers(plan)) return }
        SafeLogger.w(TAG) { "video layers not applied" }
    } catch (e: IllegalStateException) {
        // Unpublished meanwhile: the sender is gone.
        SafeLogger.w(TAG, e) { "video layers not applied" }
    }
}

/**
 * Makes the smallest simulcast layer of the camera small enough for a slow link: LiveKit's own takes 160 kbps, for each
 * member that is seen. The other layers stay as they are, and LiveKit goes on switching them on and off.
 */
internal fun LocalVideoTrack.shrinkLowLayer() {
    try {
        val sender = sender() ?: return
        repeat(ATTEMPTS) {
            val parameters = sender.parameters
            val low = parameters.encodings.takeIf { it.size > 1 }?.firstOrNull { it.rid == LOW_RID } ?: return
            if (low.maxBitrateBps == LOW_BPS) return
            low.maxBitrateBps = LOW_BPS
            low.maxFramerate = LOW_FPS
            if (sender.setParameters(parameters)) return
        }
    } catch (e: IllegalStateException) {
        SafeLogger.w(TAG, e) { "low video layer not applied" }
    }
}

private fun LocalVideoTrack.sender() = (transceiverField.get(this) as RtpTransceiver?)?.sender

private const val LOW_RID = "q"
private const val LOW_BPS = 60_000
private const val LOW_FPS = 10
private val transceiverField by lazy { LocalVideoTrack::class.java.getDeclaredField("transceiver").apply { isAccessible = true } }
private const val ATTEMPTS = 3
private const val TAG = "LiveKitSender"
