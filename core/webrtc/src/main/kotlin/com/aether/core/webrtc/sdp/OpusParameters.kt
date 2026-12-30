package com.aether.core.webrtc.sdp

import com.aether.core.webrtc.net.CallNetworkProfile

/**
 * Opus encoder settings negotiated through the `a=fmtp` line (RFC 7587) plus packetisation time.
 *
 * @property maxAverageBitrate `maxaveragebitrate` in bits per second.
 * @property ptimeMs preferred packet duration (`a=ptime`). Every packet carries about 90 bytes that are not voice (IP, UDP,
 * RTP, SRTP and frame encryption), so the packet length decides the cost of a slow call more than the bitrate does.
 * @property maxPlaybackRate `maxplaybackrate` hint (8 kHz forces SILK narrowband at 6 kbps).
 */
data class OpusParameters(
    val maxAverageBitrate: Int,
    val ptimeMs: Int,
    val maxPtimeMs: Int,
    val maxPlaybackRate: Int,
    val useInbandFec: Boolean = true,
    val useDtx: Boolean = true,
    val cbr: Boolean = false,
    val stereo: Boolean = false,
) {
    init {
        require(maxAverageBitrate in MIN_BITRATE..MAX_BITRATE) { "Opus bitrate out of range: $maxAverageBitrate" }
        require(ptimeMs in VALID_PTIMES) { "unsupported ptime $ptimeMs" }
        require(maxPtimeMs >= ptimeMs) { "maxptime < ptime" }
    }

    companion object {
        const val MIN_BITRATE = 6_000
        const val MAX_BITRATE = 510_000
        private val VALID_PTIMES = setOf(10, 20, 40, 60, 80, 100, 120)
    }
}

/**
 * The steps of voice quality. [wireBps] is what one direction costs on the link while someone talks, measured with
 * `tools/weaklink`: all headers and the reports of the other direction included.
 */
enum class VoiceLevel(val opus: OpusParameters, val wireBps: Long) {
    FLOOR(OpusParameters(maxAverageBitrate = 6_000, ptimeMs = 120, maxPtimeMs = 120, maxPlaybackRate = 8_000), 17_000),
    LEAN(OpusParameters(maxAverageBitrate = 12_000, ptimeMs = 60, maxPtimeMs = 120, maxPlaybackRate = 16_000), 32_000),
    CLEAR(OpusParameters(maxAverageBitrate = 24_000, ptimeMs = 40, maxPtimeMs = 120, maxPlaybackRate = 24_000), 51_000),
    FULL(OpusParameters(maxAverageBitrate = 32_000, ptimeMs = 20, maxPtimeMs = 120, maxPlaybackRate = 48_000), 75_000),
    ;

    companion object {
        /** The best voice a kind of network is given. */
        fun best(profile: CallNetworkProfile): VoiceLevel = when (profile) {
            CallNetworkProfile.OFFLINE, CallNetworkProfile.SURVIVAL_2G -> FLOOR
            CallNetworkProfile.CONSTRAINED_3G -> LEAN
            CallNetworkProfile.STANDARD_4G -> CLEAR
            CallNetworkProfile.UNLIMITED_WIFI -> FULL
        }
    }
}

/**
 * How this device sends its voice now.
 *
 * @property red whether every packet repeats the one before it (RFC 2198), which hides most losses of a link that loses
 * packets, and would only make things worse on a link that is full.
 */
data class VoicePlan(val level: VoiceLevel, val red: Boolean = false) {
    val opus: OpusParameters get() = level.opus
}
