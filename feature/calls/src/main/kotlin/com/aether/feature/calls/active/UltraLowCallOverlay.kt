package com.aether.feature.calls.active

import android.graphics.BitmapFactory
import android.opengl.GLSurfaceView
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Face
import androidx.compose.material.icons.rounded.Landscape
import androidx.compose.material.icons.rounded.PhotoCamera
import androidx.compose.material.icons.rounded.RecordVoiceOver
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.aether.core.designsystem.controls.AetherOrbButton
import com.aether.core.designsystem.controls.OrbStyle
import com.aether.core.designsystem.glass.AetherGlassSurface
import com.aether.core.designsystem.haptics.HapticEvent
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.webrtc.ultralow.CallGear
import com.aether.core.webrtc.ultralow.FaceMeshGlRenderer
import com.aether.core.webrtc.ultralow.FaceMotionFrame
import com.aether.core.webrtc.ultralow.StealthCallState
import com.aether.core.webrtc.ultralow.VisualCallMode
import com.aether.feature.calls.R
import com.aether.feature.calls.ui.CallColors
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
 * Stable Compose UI model for the discreet ultra-low-bandwidth stealth call overlay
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
 * Discreet, unobtrusive stealth overlay rendered only when an ultra-low-bandwidth call is active.
 *
 * - Full-frame transparent tap-to-sharpen ROI surface with a subtle focus reticle (zero opaque dark box).
 * - Whisper-quiet smoked-glass status pill when active and non-blank.
 * - Floating smoked-glass icon-only edge orbs ([AetherOrbButton], 42dp) preserving all accessibility descriptions.
 * - Refined floating smoked-glass bottom caption ribbon when captions exist or semantic blackout is active.
 */
@Composable
fun UltraLowCallOverlay(
    model: UltraLowCallUiModel,
    actions: UltraLowCallActions,
    modifier: Modifier = Modifier,
    topInset: Dp = 0.dp,
    bottomInset: Dp = 0.dp,
) {
    val showSurroundings = model.visualMode == VisualCallMode.SURROUNDINGS_ROI &&
        model.gear.level >= CallGear.G3_TALKING_HEAD_OR_ROI.level
    val showCaptions = model.captions.isNotEmpty() || model.gear == CallGear.G1_SEMANTIC_BLACKOUT

    Box(modifier = modifier.fillMaxSize()) {
        if (showSurroundings) {
            SurroundingsTapLayer(
                onTapToSharpen = actions.onTapToSharpen,
                modifier = Modifier.fillMaxSize(),
            )
        }

        if (model.active && model.modePill.isNotBlank()) {
            AetherGlassSurface(
                shape = CircleShape,
                tint = Color(0x660E1218),
                border = CallColors.ChampagneGold.copy(alpha = 0.28f),
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = topInset + 8.dp, start = 16.dp, end = 16.dp)
                    .testTag(UltraLowCallTestTags.MODE_PILL),
            ) {
                Text(
                    text = model.modePill,
                    style = AetherTheme.typography.caption,
                    color = CallColors.OnMedia.copy(alpha = 0.82f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                )
            }
        }

        UltraLowEdgeOrbs(
            model = model,
            actions = actions,
            modifier = Modifier
                .align(Alignment.CenterEnd)
                .padding(end = 14.dp),
        )

        if (showCaptions) {
            UltraLowCaptionRibbon(
                model = model,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .padding(start = 16.dp, end = 68.dp, bottom = bottomInset + 12.dp),
            )
        }
    }
}

@Composable
private fun SurroundingsTapLayer(
    onTapToSharpen: (Float, Float) -> Unit,
    modifier: Modifier = Modifier,
) {
    val reducedMotion = AetherTheme.motion.reducedMotion
    val eco = AetherTheme.ecoMode
    val haptics = AetherTheme.haptics
    var tapPoint by remember { mutableStateOf<Offset?>(null) }
    var tapCounter by remember { mutableIntStateOf(0) }
    val ripple = remember { Animatable(0f) }

    LaunchedEffect(tapCounter) {
        if (tapCounter == 0) return@LaunchedEffect
        if (reducedMotion || eco) {
            ripple.snapTo(1f)
            return@LaunchedEffect
        }
        ripple.snapTo(0f)
        ripple.animateTo(1f, tween(RETICLE_DURATION_MS))
    }

    Box(
        modifier = modifier
            .testTag(UltraLowCallTestTags.SURROUNDINGS_TAP)
            .pointerInput(onTapToSharpen) {
                detectTapGestures { offset ->
                    val nx = (offset.x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f)
                    val ny = (offset.y / size.height.coerceAtLeast(1)).coerceIn(0f, 1f)
                    tapPoint = offset
                    tapCounter++
                    haptics.onCeramicTap()
                    onTapToSharpen(nx, ny)
                }
            },
    ) {
        val origin = tapPoint
        if (origin != null && ripple.value < 1f) {
            val progress = ripple.value
            val alpha = (1f - progress).coerceIn(0f, 1f)
            Canvas(Modifier.fillMaxSize()) {
                val baseRadius = 18.dp.toPx()
                val ringRadius = baseRadius + 30.dp.toPx() * progress
                drawCircle(
                    color = CallColors.ChampagneGold.copy(alpha = alpha * 0.85f),
                    radius = ringRadius,
                    center = origin,
                    style = Stroke(width = 1.25.dp.toPx()),
                )
                drawCircle(
                    color = CallColors.Emerald.copy(alpha = alpha * 0.45f),
                    radius = (ringRadius * 0.52f).coerceAtLeast(1f),
                    center = origin,
                    style = Stroke(width = 1.dp.toPx()),
                )
            }
        }
    }
}

@Composable
private fun UltraLowCaptionRibbon(model: UltraLowCallUiModel, modifier: Modifier = Modifier) {
    AetherGlassSurface(
        shape = RoundedCornerShape(20.dp),
        tint = Color(0xA60C1016),
        border = CallColors.ChampagneGold.copy(alpha = 0.30f),
        shadowElevation = 10.dp,
        modifier = modifier.testTag(UltraLowCallTestTags.CAPTIONS_CARD),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (model.synthesizedTtsEnabled) {
                Text(
                    text = stringResource(R.string.call_ultralow_tts_active_badge),
                    style = AetherTheme.typography.caption,
                    color = CallColors.ChampagneGold,
                )
            }
            if (model.captions.isEmpty()) {
                Text(
                    text = stringResource(R.string.call_ultralow_semantic_waiting),
                    style = AetherTheme.typography.caption,
                    color = CallColors.OnMediaSecondary,
                )
            } else {
                model.captions.forEach { cap ->
                    Text(
                        text = cap.text,
                        style = AetherTheme.typography.bodySmall,
                        color = if (cap.fromRemote) CallColors.OnMedia else CallColors.OnMediaSecondary,
                        textAlign = if (cap.isRtl) TextAlign.End else TextAlign.Start,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
    }
}

@Composable
private fun UltraLowEdgeOrbs(
    model: UltraLowCallUiModel,
    actions: UltraLowCallActions,
    modifier: Modifier = Modifier,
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
    val visualIcon = if (model.visualMode == VisualCallMode.FACE_MESH) {
        Icons.Rounded.Landscape
    } else {
        Icons.Rounded.Face
    }
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(10.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        StealthEdgeOrb(
            icon = visualIcon,
            description = visualLabel,
            active = model.visualMode == VisualCallMode.SURROUNDINGS_ROI,
            tag = UltraLowCallTestTags.VISUAL_TOGGLE,
            onClick = { actions.onSelectVisualMode(nextVisual) },
        )
        StealthEdgeOrb(
            icon = Icons.Rounded.PhotoCamera,
            description = stringResource(R.string.call_ultralow_send_snapshot),
            active = model.hasRealitySnapshot,
            tag = UltraLowCallTestTags.SNAPSHOT_BTN,
            onClick = actions.onSendRealitySnapshot,
        )
        StealthEdgeOrb(
            icon = Icons.Rounded.RecordVoiceOver,
            description = stringResource(R.string.call_ultralow_tts_chip),
            active = model.synthesizedTtsEnabled,
            tag = UltraLowCallTestTags.TTS_TOGGLE,
            onClick = { actions.onToggleSynthesizedTts(!model.synthesizedTtsEnabled) },
        )
        StealthEdgeOrb(
            icon = Icons.Rounded.Shield,
            description = stringResource(R.string.call_ultralow_cover_chip),
            active = model.constantCadenceCover,
            tag = UltraLowCallTestTags.COVER_TOGGLE,
            onClick = { actions.onToggleConstantCadence(!model.constantCadenceCover) },
        )
    }
}

@Composable
private fun StealthEdgeOrb(
    icon: ImageVector,
    description: String,
    active: Boolean,
    tag: String,
    onClick: () -> Unit,
) {
    AetherOrbButton(
        onClick = onClick,
        contentDescription = description,
        size = STEALTH_ORB_SIZE,
        style = if (active) OrbStyle.TurquoiseCrystal else OrbStyle.SmokedGlass,
        active = active,
        haptic = if (active) HapticEvent.MechanicalDetent else HapticEvent.CeramicTap,
        modifier = Modifier.testTag(tag),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = if (active) Color.White else CallColors.ChampagneGold,
            modifier = Modifier.size(19.dp),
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

private val STEALTH_ORB_SIZE = 42.dp
private const val RETICLE_DURATION_MS = 750
