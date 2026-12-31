package com.aether.core.webrtc.video

import io.livekit.android.room.participant.VideoTrackPublishDefaults
import io.livekit.android.room.track.VideoEncoding
import livekit.org.webrtc.RtpParameters
import livekit.org.webrtc.RtpSender

fun DegradationMode.toRtc(): RtpParameters.DegradationPreference = when (this) {
    DegradationMode.MAINTAIN_FRAMERATE -> RtpParameters.DegradationPreference.MAINTAIN_FRAMERATE
    DegradationMode.MAINTAIN_RESOLUTION -> RtpParameters.DegradationPreference.MAINTAIN_RESOLUTION
    DegradationMode.BALANCED -> RtpParameters.DegradationPreference.BALANCED
    DegradationMode.DISABLED -> RtpParameters.DegradationPreference.DISABLED
}

/** Encodings for `RtpTransceiverInit` when adding a simulcast/SVC video transceiver. */
fun VideoSendPlan.toInitEncodings(): List<RtpParameters.Encoding> = layers.map { layer ->
    RtpParameters.Encoding(layer.rid, layer.active, layer.scaleResolutionDownBy).also { it.applyLayer(layer) }
}

private fun RtpParameters.Encoding.applyLayer(layer: VideoLayer) {
    active = layer.active
    maxBitrateBps = layer.maxBitrateBps
    maxFramerate = layer.maxFramerate
    scaleResolutionDownBy = layer.scaleResolutionDownBy
    scalabilityMode = layer.scalabilityMode
}

/**
 * Applies [plan] to a live sender: encodings are matched by `rid` (simulcast) or position (SVC / single layer).
 * When the sender has a single encoding but the plan is simulcast (P2P), the plan's top layer is used.
 */
fun RtpSender.applyVideoPlan(plan: VideoSendPlan): Boolean {
    val parameters = parameters
    parameters.degradationPreference = plan.degradation.toRtc()
    val encodings = parameters.encodings
    if (encodings.size == 1 && plan.layers.size != 1) {
        val top = plan.topLayer()
        if (top == null) encodings[0].active = false else encodings[0].applyLayer(top.copy(rid = encodings[0].rid))
    } else {
        encodings.forEachIndexed { index, encoding ->
            val layer = plan.layers.firstOrNull { it.rid != null && it.rid == encoding.rid } ?: plan.layers.getOrNull(index)
            if (layer == null) encoding.active = false else encoding.applyLayer(layer)
        }
    }
    return setParameters(parameters)
}

/**
 * Gives the layers of a track LiveKit has published the sizes and rates of [plan]. Which of them are sent stays as it is:
 * the server switches off the ones nobody watches. Returns false when LiveKit changed the sender at the same moment.
 */
fun RtpSender.tuneLayers(plan: VideoSendPlan): Boolean {
    val parameters = parameters
    parameters.encodings.forEach { encoding ->
        val layer = plan.layers.firstOrNull { it.rid == encoding.rid } ?: plan.topLayer() ?: return true
        encoding.maxBitrateBps = layer.maxBitrateBps
        encoding.maxFramerate = layer.maxFramerate
        encoding.scaleResolutionDownBy = layer.scaleResolutionDownBy
    }
    return setParameters(parameters)
}

/** LiveKit publish defaults derived from the same plan (group calls, Phase 153). */
fun VideoSendPlan.toLiveKitDefaults(): VideoTrackPublishDefaults {
    val top = topLayer()
    return VideoTrackPublishDefaults(
        videoEncoding = VideoEncoding(maxBitrate = top?.maxBitrateBps ?: 0, maxFps = top?.maxFramerate ?: captureFps),
        simulcast = isSimulcast,
        videoCodec = codec.mime,
        scalabilityMode = layers.firstOrNull()?.scalabilityMode,
        degradationPreference = degradation.toRtc(),
    )
}
