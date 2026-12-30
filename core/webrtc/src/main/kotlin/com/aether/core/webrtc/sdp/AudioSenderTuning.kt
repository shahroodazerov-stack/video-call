package com.aether.core.webrtc.sdp

import livekit.org.webrtc.Priority
import livekit.org.webrtc.RtpSender

/**
 * Caps the voice this sender encodes. The cap is Opus alone: the redundant copies of RED come on top by themselves, and
 * a cap that made room for them would only double the voice too.
 */
fun RtpSender.applyVoice(opus: OpusParameters): Boolean {
    val parameters = parameters
    parameters.encodings.forEach { encoding ->
        encoding.maxBitrateBps = opus.maxAverageBitrate
        encoding.networkPriority = Priority.HIGH
        // Audio wins bandwidth contention against video (audio-first policy).
        encoding.bitratePriority = AUDIO_BITRATE_PRIORITY
        encoding.active = true
    }
    return setParameters(parameters)
}

const val AUDIO_BITRATE_PRIORITY = 4.0
