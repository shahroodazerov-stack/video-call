package com.aether.feature.calls.active

import android.graphics.BitmapFactory
import android.opengl.GLSurfaceView
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.aether.core.designsystem.glass.AetherGlassSurface
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.webrtc.ultralow.CallGear
import com.aether.core.webrtc.ultralow.FaceMeshGlRenderer
import com.aether.core.webrtc.ultralow.FaceMotionFrame
import com.aether.core.webrtc.ultralow.StealthCallState
import com.aether.core.webrtc.ultralow.VisualCallMode
import com.aether.feature.calls.R
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList

/** Stable Compose UI model for a live 320 b/s – 25 kbps semantic caption line. */
@Immutable
data class UltraLowCaptionUi(
    val seq: Int,
    val fromRemote: Boolean,
    val text: String,
    val isRtl: Boolean,
)

/**
 * Stable Compose UI model for the transparent ultra-low-bandwidth stealth call overlay
 * (Face-Mesh Talking Head, Surroundings Tap-to-Sharpen ROI, Sub-2k Voice, and 320 b/s Semantic Speech).
 */
@Immutable
data class UltraLowCallUiModel(
    val active: Boolean = false,
    val modePill: String = "",
    val gear: CallGear = CallGear.G3_TALKING_HEAD_OR_ROI,
    val visualMode: VisualCallMode = VisualCallMode.FACE_MESH,
    val synthesizedTtsEnabled: Boolean = false,
    val constantCadenceCover: Boolean = false,
    val hasPeerPortrait: Boolean = false,
    val hasRealitySnapshot: Boolean = false,
    val captions: ImmutableList<UltraLowCaptionUi> = persistentListOf(),
) {
    companion object {
        fun from(state: StealthCallState): UltraLowCallUiModel = UltraLowCallUiModel(
            active = state.active,
            modePill = state.ladder.modePill,
            gear = state.ladder.gear,
            visualMode = state.ladder.visualMode,
            synthesizedTtsEnabled = state.synthesizedTtsEnabled,
            constantCadenceCover = state.constantCadenceCover,
            hasPeerPortrait = state.peerPortraitBytes != null,
            hasRealitySnapshot = state.latestRealitySnapshot != null,
            captions = state.captions.takeLast(4).map { cap ->
                UltraLowCaptionUi(
                    seq = cap.seq,
                    fromRemote = cap.fromRemote,
                    text = cap.text,
                    isRtl = cap.language.isRtl,
                )
            }.toImmutableList(),
        )
    }
}

/** User intents on [UltraLowCallOverlay]. */
@Immutable
data class UltraLowCallActions(
    val onSelectVisualMode: (VisualCallMode) -> Unit = {},
    val onToggleSynthesizedTts: (Boolean) -> Unit = {},
    val onToggleConstantCadence: (Boolean) -> Unit = {},
    val onSendRealitySnapshot: () -> Unit = {},
    val onTapToSharpen: (normX: Float, normY: Float) -> Unit = { _, _ -> },
) {
    companion object {
        val NoOp = UltraLowCallActions()
    }
}

object UltraLowCallTestTags {
    const val MODE_PILL = "ultralow-mode-pill"
    const val CAPTIONS_CARD = "ultralow-captions-card"
    const val TTS_TOGGLE = "ultralow-tts-toggle"
    const val SNAPSHOT_BTN = "ultralow-snapshot-btn"
    const val VISUAL_TOGGLE = "ultralow-visual-toggle"
    const val COVER_TOGGLE = "ultralow-cover-toggle"
    const val SURROUNDINGS_TAP = "ultralow-surroundings-tap"
}

/**
 * Calm, transparent ultra-low-bandwidth overlay rendered during active stealth calls (`<= 25 kbps`).
 *
 * Displays:
 * - Transparent mode pill (`"Face-Mesh · 2.4 kbps"`, `"Surroundings · 8.5 kbps"`, `"Semantic Speech · 320 b/s"`).
 * - Live scrolling Persian/English semantic captions with clear synthesized-voice badge when TTS is enabled.
 * - One-tap switches for Face-Mesh <-> Surroundings ROI, "Send real snapshot" reality verification,
 *   opt-in offline TTS playback, and Constant-Cadence Cover (`>= 4 kbps`).
 */
@Composable
fun UltraLowCallOverlay(
    model: UltraLowCallUiModel,
    actions: UltraLowCallActions,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.fillMaxWidth().padding(horizontal = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        AetherGlassSurface(
            shape = RoundedCornerShape(999.dp),
            modifier = Modifier.testTag(UltraLowCallTestTags.MODE_PILL),
        ) {
            Text(
                text = model.modePill,
                style = AetherTheme.typography.caption,
                color = Color.White,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
            )
        }

        if (model.visualMode == VisualCallMode.SURROUNDINGS_ROI && model.gear.level >= CallGear.G3_TALKING_HEAD_OR_ROI.level) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(140.dp)
                    .clip(RoundedCornerShape(18.dp))
                    .background(Color(0x550D1422))
                    .testTag(UltraLowCallTestTags.SURROUNDINGS_TAP)
                    .pointerInput(actions) {
                        detectTapGestures { offset ->
                            val nx = (offset.x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f)
                            val ny = (offset.y / size.height.coerceAtLeast(1)).coerceIn(0f, 1f)
                            actions.onTapToSharpen(nx, ny)
                        }
                    },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = stringResource(R.string.call_ultralow_tap_to_sharpen),
                    style = AetherTheme.typography.caption,
                    color = Color.White.copy(alpha = 0.85f),
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(12.dp),
                )
            }
        }

        if (model.captions.isNotEmpty() || model.gear == CallGear.G1_SEMANTIC_BLACKOUT) {
            AetherGlassSurface(
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth().testTag(UltraLowCallTestTags.CAPTIONS_CARD),
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    if (model.synthesizedTtsEnabled) {
                        Text(
                            text = stringResource(R.string.call_ultralow_tts_active_badge),
                            style = AetherTheme.typography.caption,
                            color = AetherTheme.colors.accent,
                        )
                    }
                    if (model.captions.isEmpty()) {
                        Text(
                            text = stringResource(R.string.call_ultralow_semantic_waiting),
                            style = AetherTheme.typography.caption,
                            color = Color.White.copy(alpha = 0.72f),
                        )
                    } else {
                        model.captions.forEach { cap ->
                            Text(
                                text = cap.text,
                                style = AetherTheme.typography.body,
                                color = if (cap.fromRemote) Color.White else Color.White.copy(alpha = 0.75f),
                                textAlign = if (cap.isRtl) TextAlign.End else TextAlign.Start,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                }
            }
        }

        UltraLowActionsRow(model = model, actions = actions)
    }
}

@Composable
private fun UltraLowActionsRow(model: UltraLowCallUiModel, actions: UltraLowCallActions) {
    Row(
        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
    ) {
        val nextVisual = if (model.visualMode == VisualCallMode.FACE_MESH) {
            VisualCallMode.SURROUNDINGS_ROI
        } else {
            VisualCallMode.FACE_MESH
        }
        val visualLabel = if (model.visualMode == VisualCallMode.FACE_MESH) {
            stringResource(R.string.call_ultralow_switch_surroundings)
        } else {
            stringResource(R.string.call_ultralow_switch_face_mesh)
        }
        UltraLowChip(
            label = visualLabel,
            active = model.visualMode == VisualCallMode.SURROUNDINGS_ROI,
            tag = UltraLowCallTestTags.VISUAL_TOGGLE,
            onClick = { actions.onSelectVisualMode(nextVisual) },
        )
        UltraLowChip(
            label = stringResource(R.string.call_ultralow_send_snapshot),
            active = model.hasRealitySnapshot,
            tag = UltraLowCallTestTags.SNAPSHOT_BTN,
            onClick = actions.onSendRealitySnapshot,
        )
        UltraLowChip(
            label = stringResource(R.string.call_ultralow_tts_chip),
            active = model.synthesizedTtsEnabled,
            tag = UltraLowCallTestTags.TTS_TOGGLE,
            onClick = { actions.onToggleSynthesizedTts(!model.synthesizedTtsEnabled) },
        )
        UltraLowChip(
            label = stringResource(R.string.call_ultralow_cover_chip),
            active = model.constantCadenceCover,
            tag = UltraLowCallTestTags.COVER_TOGGLE,
            onClick = { actions.onToggleConstantCadence(!model.constantCadenceCover) },
        )
    }
}

/** @Immutable wrapper for cached portrait bytes so Compose compiler marks [FaceMeshPortraitView] skippable. */
@Immutable
data class PortraitSnapshotUi(val sha256Hex: String, val bytes: ByteArray) {
    override fun equals(other: Any?): Boolean = other is PortraitSnapshotUi && sha256Hex == other.sha256Hex

    override fun hashCode(): Int = sha256Hex.hashCode()
}

/** @Immutable UI copy of [FaceMotionFrame] keeping `:feature:calls` at 0 unstable Compose parameters. */
@Immutable
data class FaceMotionUi(
    val timestampMs: Long = 0L,
    val yawDeg: Float = 0f,
    val pitchDeg: Float = 0f,
    val rollDeg: Float = 0f,
    val jawOpen: Float = 0f,
    val eyeBlinkLeft: Float = 0f,
    val eyeBlinkRight: Float = 0f,
    val mouthFunnel: Float = 0f,
    val mouthSmile: Float = 0f,
    val browInnerUp: Float = 0f,
) {
    fun toCore(): FaceMotionFrame = FaceMotionFrame(
        timestampMs = timestampMs,
        yawDeg = yawDeg,
        pitchDeg = pitchDeg,
        rollDeg = rollDeg,
        eyeBlinkLeft = eyeBlinkLeft,
        eyeBlinkRight = eyeBlinkRight,
        jawOpen = jawOpen,
        mouthFunnel = mouthFunnel,
        mouthSmileLeft = mouthSmile,
        mouthSmileRight = mouthSmile,
        browInnerUp = browInnerUp,
    )

    companion object {
        fun from(frame: FaceMotionFrame): FaceMotionUi = FaceMotionUi(
            timestampMs = frame.timestampMs,
            yawDeg = frame.yawDeg,
            pitchDeg = frame.pitchDeg,
            rollDeg = frame.rollDeg,
            jawOpen = frame.jawOpen,
            eyeBlinkLeft = frame.eyeBlinkLeft,
            eyeBlinkRight = frame.eyeBlinkRight,
            mouthFunnel = frame.mouthFunnel,
            mouthSmile = (frame.mouthSmileLeft + frame.mouthSmileRight) * 0.5f,
            browInnerUp = frame.browInnerUp,
        )
    }
}

/** OpenGL ES 3.0 60 fps Talking-Head portrait view backed by [FaceMeshGlRenderer]. */
@Composable
fun FaceMeshPortraitView(
    portrait: PortraitSnapshotUi?,
    motion: FaceMotionUi,
    modifier: Modifier = Modifier,
) {
    val renderer = remember { FaceMeshGlRenderer() }
    val portraitBitmap = remember(portrait?.sha256Hex) {
        portrait?.bytes?.let { bytes -> BitmapFactory.decodeByteArray(bytes, 0, bytes.size) }
    }
    AndroidView(
        modifier = modifier,
        factory = { context ->
            GLSurfaceView(context).apply {
                setEGLContextClientVersion(3)
                setRenderer(renderer)
                renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY
            }
        },
        update = {
            portraitBitmap?.let { renderer.updatePortrait(it) }
            renderer.updateMotion(motion.toCore())
        },
    )
}

@Composable
private fun UltraLowChip(
    label: String,
    active: Boolean,
    tag: String,
    onClick: () -> Unit,
) {
    val bg = if (active) AetherTheme.colors.accent.copy(alpha = 0.85f) else Color(0x66121826)
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(bg)
            .clickable(onClick = onClick)
            .testTag(tag)
            .padding(horizontal = 12.dp, vertical = 7.dp),
    ) {
        Text(
            text = label,
            style = AetherTheme.typography.caption,
            color = Color.White,
            maxLines = 1,
        )
    }
}
