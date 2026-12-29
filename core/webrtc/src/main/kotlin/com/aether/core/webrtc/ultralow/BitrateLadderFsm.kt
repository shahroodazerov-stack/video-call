package com.aether.core.webrtc.ultralow

import java.util.Locale

/** Five continuous calling gears spanning `1 Mbps -> 320 bit/s` without dropping the call. */
enum class CallGear(val level: Int, val minUplinkBps: Long, val label: String) {
    /** `320–700 b/s`: 100% on-device Persian/English Semantic Speech (ASR -> compressed text+prosody -> captions/TTS). */
    G1_SEMANTIC_BLACKOUT(level = 1, minUplinkBps = 320L, label = "Semantic Speech"),

    /** `700 b/s – 4 kbps`: live Codec2 450/700C or built-in LPC-10 voice (+ optional 1–2 fps face ticks). */
    G2_SUB2K_VOICE(level = 2, minUplinkBps = 700L, label = "Sub-2k Voice"),

    /** `4–15 kbps`: live Codec2 1300 / LPC-10 1600 + GPU Face-Mesh Talking Head OR Surroundings ROI micro-video. */
    G3_TALKING_HEAD_OR_ROI(level = 3, minUplinkBps = 4_000L, label = "Face-Mesh"),

    /** `15–150 kbps`: Opus 6–12 kbps + adaptive low-res pixel video / ROI micro-video. */
    G4_LOW_PIXEL_VIDEO(level = 4, minUplinkBps = 15_000L, label = "Low-Rate Video"),

    /** `> 150 kbps`: HD Video + Opus 16–32 kbps. */
    G5_HD_VIDEO(level = 5, minUplinkBps = 150_000L, label = "HD Video"),
    ;

    companion object {
        fun fromLevel(level: Int): CallGear = entries.firstOrNull { it.level == level } ?: G2_SUB2K_VOICE
    }
}

/** User-selectable visual layer during low-bandwidth calling. */
enum class VisualCallMode {
    FACE_MESH,
    SURROUNDINGS_ROI,
    AUDIO_ONLY,
}

/** Interactive full-duplex vs stall-proof half-duplex progressive burst playout. */
enum class CallPlayoutMode {
    FULL_DUPLEX,
    AUTO_BURST_WALKIE,
}

/** Network telemetry sample driving [BitrateLadderFsm]. */
data class LadderLinkSample(
    val effectiveUplinkBps: Long,
    val rttMs: Int = 180,
    val lossPermille: Int = 0,
    val stallMs: Long = 0L,
    val nowMs: Long = 0L,
)

/** Current decision emitted by [BitrateLadderFsm]. */
data class BitrateLadderState(
    val gear: CallGear,
    val visualMode: VisualCallMode,
    val playoutMode: CallPlayoutMode,
    val useStealthChannel: Boolean,
    val allowFaceTicksAtG2: Boolean,
    val constantCadenceActive: Boolean,
    val dtxEnabled: Boolean,
    val targetFaceMeshFps: Float,
    val effectiveUplinkBps: Long,
    val sinceMs: Long,
) {
    /** Calm, transparent mode pill shown in the call UI (e.g. `"Face-Mesh · 2.4 kbps"` or `"Semantic Speech · 320 b/s"`). */
    val modePill: String
        get() {
            val rateStr = formatRate(effectiveUplinkBps)
            val prefix = when {
                gear == CallGear.G1_SEMANTIC_BLACKOUT -> "Semantic Speech"
                gear == CallGear.G2_SUB2K_VOICE && playoutMode == CallPlayoutMode.AUTO_BURST_WALKIE -> "Walkie Voice"
                gear == CallGear.G2_SUB2K_VOICE -> "Sub-2k Voice"
                visualMode == VisualCallMode.AUDIO_ONLY -> "Stealth Voice"
                gear == CallGear.G3_TALKING_HEAD_OR_ROI && visualMode == VisualCallMode.SURROUNDINGS_ROI -> "Surroundings"
                gear == CallGear.G3_TALKING_HEAD_OR_ROI -> "Face-Mesh"
                gear == CallGear.G4_LOW_PIXEL_VIDEO -> "Low-Rate Video"
                else -> "HD Video"
            }
            return "$prefix · $rateStr"
        }

    companion object {
        fun formatRate(bps: Long): String = when {
            bps < 1_000L -> "${bps.coerceAtLeast(0L)} b/s"
            bps < 100_000L -> String.format(Locale.US, "%.1f kbps", bps / 1_000.0)
            else -> "${bps / 1_000L} kbps"
        }
    }
}

/**
 * Deterministic, hysteresis-protected 5-gear Bitrate Ladder state machine (`1 Mbps -> 320 bit/s`).
 *
 * - Downshifts rapidly (`1.5 s` hold) when bandwidth collapses so the call never drops or freezes.
 * - Upshifts cautiously (`4.0 s` hold + `1.30x` margin) to prevent gear thrashing.
 * - In Stealth Mode, keeps traffic strictly inside `MuxKind::CallMedia` (zero UDP/WebRTC leaks).
 * - Enforces full DTX silence savings below `4 kbps` and activates opt-in constant-cadence cover
 *   padding only when `>= 4 kbps`.
 */
class BitrateLadderFsm(
    initialGear: CallGear = CallGear.G3_TALKING_HEAD_OR_ROI,
    private val stealthMode: Boolean = true,
    private val downshiftHoldMs: Long = 1_500L,
    private val upshiftHoldMs: Long = 4_000L,
    private val upshiftMargin: Double = 1.30,
    initialNowMs: Long = 0L,
) {
    private var currentGear: CallGear = initialGear
    private var visualMode: VisualCallMode = VisualCallMode.FACE_MESH
    private var constantCadenceRequested: Boolean = false
    private var pendingGear: CallGear? = null
    private var pendingSinceMs: Long = initialNowMs
    private var stateSinceMs: Long = initialNowMs
    private var lastSample: LadderLinkSample = LadderLinkSample(initialGear.minUplinkBps, nowMs = initialNowMs)

    fun setVisualMode(mode: VisualCallMode): BitrateLadderState {
        visualMode = mode
        return snapshot(lastSample)
    }

    fun setConstantCadenceRequested(enabled: Boolean): BitrateLadderState {
        constantCadenceRequested = enabled
        return snapshot(lastSample)
    }

    fun onSample(sample: LadderLinkSample): BitrateLadderState {
        lastSample = sample
        val target = desiredGear(sample)
        if (target == currentGear) {
            pendingGear = null
        } else if (target.level < currentGear.level) {
            // Fast downshift on collapse or severe stall
            if (pendingGear != target) {
                pendingGear = target
                pendingSinceMs = sample.nowMs
            }
            val hold = if (sample.stallMs >= 3_000L || sample.effectiveUplinkBps < 700L) 0L else downshiftHoldMs
            if (sample.nowMs - pendingSinceMs >= hold) {
                currentGear = target
                pendingGear = null
                stateSinceMs = sample.nowMs
            }
        } else {
            // Cautious upshift with headroom margin
            val requiredBps = (target.minUplinkBps * upshiftMargin).toLong()
            if (sample.effectiveUplinkBps >= requiredBps && sample.lossPermille < 150 && sample.stallMs < 1_000L) {
                if (pendingGear != target) {
                    pendingGear = target
                    pendingSinceMs = sample.nowMs
                }
                if (sample.nowMs - pendingSinceMs >= upshiftHoldMs) {
                    currentGear = target
                    pendingGear = null
                    stateSinceMs = sample.nowMs
                }
            } else {
                pendingGear = null
            }
        }
        return snapshot(sample)
    }

    fun state(): BitrateLadderState = snapshot(lastSample)

    private fun desiredGear(sample: LadderLinkSample): CallGear {
        // Under severe loss or multi-second stalls, cap effective rate down conservatively.
        val effective = when {
            sample.lossPermille >= 400 -> (sample.effectiveUplinkBps * 4) / 10
            sample.lossPermille >= 250 -> (sample.effectiveUplinkBps * 6) / 10
            else -> sample.effectiveUplinkBps
        }
        val raw = when {
            effective < 700L -> CallGear.G1_SEMANTIC_BLACKOUT
            effective < 4_000L -> CallGear.G2_SUB2K_VOICE
            effective < 15_000L -> CallGear.G3_TALKING_HEAD_OR_ROI
            effective < 150_000L -> CallGear.G4_LOW_PIXEL_VIDEO
            else -> CallGear.G5_HD_VIDEO
        }
        // In stealth mode, G5 stays on stealth-tunneled G4/G3 ceiling unless open WebRTC is allowed.
        return if (stealthMode && raw == CallGear.G5_HD_VIDEO) CallGear.G4_LOW_PIXEL_VIDEO else raw
    }

    private fun snapshot(sample: LadderLinkSample): BitrateLadderState {
        val playout = if (
            currentGear == CallGear.G1_SEMANTIC_BLACKOUT ||
            sample.stallMs >= 2_500L ||
            sample.rttMs >= 1_800 ||
            sample.effectiveUplinkBps < 1_200L
        ) {
            CallPlayoutMode.AUTO_BURST_WALKIE
        } else {
            CallPlayoutMode.FULL_DUPLEX
        }

        val allowFaceTicksAtG2 = currentGear == CallGear.G2_SUB2K_VOICE &&
            visualMode == VisualCallMode.FACE_MESH &&
            sample.effectiveUplinkBps >= 1_600L

        val targetFaceFps = when {
            visualMode != VisualCallMode.FACE_MESH -> 0f
            currentGear == CallGear.G4_LOW_PIXEL_VIDEO -> 15f
            currentGear == CallGear.G3_TALKING_HEAD_OR_ROI -> if (sample.effectiveUplinkBps >= 8_000L) 12f else 8f
            allowFaceTicksAtG2 -> 2f
            else -> 0f
        }

        val constantCover = constantCadenceRequested && sample.effectiveUplinkBps >= 4_000L
        val useStealth = stealthMode || currentGear.level <= CallGear.G3_TALKING_HEAD_OR_ROI.level

        return BitrateLadderState(
            gear = currentGear,
            visualMode = visualMode,
            playoutMode = playout,
            useStealthChannel = useStealth,
            allowFaceTicksAtG2 = allowFaceTicksAtG2,
            constantCadenceActive = constantCover,
            dtxEnabled = !constantCover,
            targetFaceMeshFps = targetFaceFps,
            effectiveUplinkBps = sample.effectiveUplinkBps,
            sinceMs = stateSinceMs,
        )
    }
}
