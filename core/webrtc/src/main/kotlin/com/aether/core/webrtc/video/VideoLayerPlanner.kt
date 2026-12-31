package com.aether.core.webrtc.video

import com.aether.core.webrtc.net.CallNetworkProfile
import kotlin.math.roundToInt

/**
 * Chooses capture format, simulcast / SVC layers and degradation preference per network profile (Phase 143).
 *
 * H.264 / VP8 use 3-layer simulcast: `q` 144p@10fps ~50 kbps, `h` 360p@24fps ~300 kbps, `f` 720p (4G) or 1080p
 * (Wi-Fi) @30fps ~1.5 Mbps. VP9 / AV1 use one `L3T3_KEY` SVC encoding spanning the same ladder. On 3G only the
 * 144p–240p rungs at 10–15 fps are active; 2G disables video entirely (§4 "audio-only forced").
 */
object VideoLayerPlanner {
    const val SVC_MODE_CAMERA = "L3T3_KEY"
    const val SVC_MODE_SCREEN = "L1T3"

    fun plan(
        codec: VideoCodecKind,
        content: VideoContentKind,
        profile: CallNetworkProfile,
        lowLight: Boolean = false,
        /** Short side of a screen capture, which unlike the camera's follows the phone. */
        captureShort: Int = CAPTURE_SHORT,
    ): VideoSendPlan = when (content) {
        VideoContentKind.SCREEN_SHARE -> screenShare(codec, profile, captureShort)
        VideoContentKind.CAMERA -> camera(codec, profile, lowLight)
    }

    private fun camera(codec: VideoCodecKind, profile: CallNetworkProfile, lowLight: Boolean): VideoSendPlan {
        if (!profile.allowsVideo) return VideoSendPlan.disabled(codec, VideoContentKind.CAMERA)
        val (captureW, captureH) = when (profile) {
            CallNetworkProfile.UNLIMITED_WIFI -> 1920 to 1080
            CallNetworkProfile.STANDARD_4G -> 1280 to 720
            else -> 640 to 360
        }
        val ladder = when (profile) {
            CallNetworkProfile.CONSTRAINED_3G -> listOf(
                Rung("q", 144, 10, 50_000, true),
                Rung("h", 240, 15, 150_000, true),
                Rung("f", 360, 15, 250_000, false),
            )
            CallNetworkProfile.STANDARD_4G -> listOf(
                Rung("q", 144, 10, 50_000, true),
                Rung("h", 360, 24, 300_000, true),
                Rung("f", 720, 30, 1_500_000, true),
            )
            else -> listOf(
                Rung("q", 144, 10, 50_000, true),
                Rung("h", 360, 24, 300_000, true),
                Rung("f", 1080, 30, 1_500_000, true),
            )
        }
        val layers = if (codec.supportsSvc) {
            val active = ladder.filter { it.active }
            val top = active.last()
            listOf(
                VideoLayer(
                    rid = null,
                    width = widthFor(top.height, captureW, captureH),
                    height = top.height,
                    scaleResolutionDownBy = scale(captureH, top.height),
                    maxFramerate = top.fps,
                    maxBitrateBps = active.sumOf { it.bitrate },
                    active = true,
                    scalabilityMode = SVC_MODE_CAMERA,
                ),
            )
        } else {
            ladder.map {
                val width = widthFor(it.height, captureW, captureH)
                VideoLayer(it.rid, width, it.height, scale(captureH, it.height), it.fps, it.bitrate, it.active)
            }
        }
        val degradation = if (lowLight) DegradationMode.MAINTAIN_FRAMERATE else DegradationMode.BALANCED
        return VideoSendPlan(codec, VideoContentKind.CAMERA, captureW, captureH, ladder.maxOf { it.fps }, layers, degradation)
    }

    /** Text-friendly sharing: full 1080p resolution at 10 fps, never trading sharpness for motion; 720p at 5 fps on 3G. */
    private fun screenShare(codec: VideoCodecKind, profile: CallNetworkProfile, captureShort: Int): VideoSendPlan {
        if (!profile.allowsVideo) return VideoSendPlan.disabled(codec, VideoContentKind.SCREEN_SHARE)
        val constrained = profile == CallNetworkProfile.CONSTRAINED_3G
        val rung = Rung(
            rid = "f",
            height = if (constrained) 720 else CAPTURE_SHORT,
            fps = if (constrained) SCREEN_FPS_3G else SCREEN_FPS,
            bitrate = screenBitrate(profile),
            active = true,
        )
        val layer = screenLayer(rung, captureShort)
            .copy(rid = null, scalabilityMode = if (codec.supportsSvc) SVC_MODE_SCREEN else null)
        return screenPlan(codec, listOf(layer))
    }

    /**
     * A shared screen on a link too weak for camera video: a slow slideshow beside the voice instead of nothing. The
     * picture keeps its size, because changing it costs a full new frame, which such a link needs many seconds for.
     */
    fun slideshow(plan: VideoSendPlan): VideoSendPlan = plan.copy(
        layers = plan.layers.map {
            it.copy(
                maxFramerate = it.maxFramerate.coerceAtMost(SLIDESHOW_FPS),
                maxBitrateBps = it.maxBitrateBps.coerceAtMost(SLIDESHOW_BPS),
            )
        },
    )

    /** [plan] with a small layer that leaves room for the voice on a link of 50 kbit/s. */
    fun smallestFirst(plan: VideoSendPlan): VideoSendPlan = plan.copy(layers = slideshow(plan).layers.take(1) + plan.layers.drop(1))

    /**
     * A screen shared into a room: the small layer reaches the members (and leaves a presenter) with weak internet, still
     * readable, while everyone else gets the full picture. LiveKit's own small layers are 90 and 180 pixels, which no
     * text survives. [captureShort] is the short side of the capture.
     */
    fun roomScreenShare(codec: VideoCodecKind, profile: CallNetworkProfile, captureShort: Int = CAPTURE_SHORT): VideoSendPlan {
        if (!profile.allowsVideo) return VideoSendPlan.disabled(codec, VideoContentKind.SCREEN_SHARE)
        val ladder = listOf(
            Rung("q", 540, 3, 100_000, true),
            Rung("h", 720, SCREEN_FPS_3G, 300_000, true),
            Rung("f", CAPTURE_SHORT, SCREEN_FPS, screenBitrate(profile), true),
        )
        return screenPlan(codec, ladder.map { screenLayer(it, captureShort) })
    }

    private fun screenBitrate(profile: CallNetworkProfile): Int = when (profile) {
        CallNetworkProfile.UNLIMITED_WIFI -> 2_500_000
        CallNetworkProfile.STANDARD_4G -> 1_200_000
        else -> 300_000
    }

    private fun screenLayer(rung: Rung, captureShort: Int) = VideoLayer(
        rid = rung.rid,
        width = widthFor(rung.height, 1920, CAPTURE_SHORT),
        height = rung.height,
        scaleResolutionDownBy = scale(captureShort, rung.height).coerceAtLeast(1.0),
        maxFramerate = rung.fps,
        maxBitrateBps = rung.bitrate,
        active = rung.active,
    )

    private fun screenPlan(codec: VideoCodecKind, layers: List<VideoLayer>) = VideoSendPlan(
        codec = codec,
        content = VideoContentKind.SCREEN_SHARE,
        captureWidth = 1920,
        captureHeight = CAPTURE_SHORT,
        captureFps = SCREEN_FPS,
        layers = layers,
        degradation = DegradationMode.MAINTAIN_RESOLUTION,
    )

    private data class Rung(val rid: String, val height: Int, val fps: Int, val bitrate: Int, val active: Boolean)

    private fun scale(captureHeight: Int, height: Int): Double = captureHeight.toDouble() / height

    private fun widthFor(height: Int, captureW: Int, captureH: Int): Int = ((height.toDouble() * captureW / captureH) / 2).roundToInt() * 2

    const val SCREEN_FPS = 10
    private const val SCREEN_FPS_3G = 5
    private const val CAPTURE_SHORT = 1080

    /** Below the 33 kbps under which camera video stops, so that voice always fits beside it. */
    const val SLIDESHOW_BPS = 30_000
    const val SLIDESHOW_FPS = 2
}
