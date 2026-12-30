package com.aether.feature.settings.theme

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.controls.LocalAetherHighContrast
import com.aether.core.designsystem.haptics.HapticEvent
import com.aether.core.designsystem.matter.Matter
import com.aether.core.designsystem.matter.MatterSet
import com.aether.core.designsystem.matter.MatterShape
import com.aether.core.designsystem.matter.drawMatter
import com.aether.core.designsystem.matter.matter
import com.aether.core.designsystem.matter.rememberStudioLight
import com.aether.core.designsystem.matter.soapBubble
import com.aether.core.designsystem.theme.AetherColorSchemes
import com.aether.core.designsystem.theme.prefs.AccentHue
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.ui.unit.lerp
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.Alignment
import kotlin.math.abs
import kotlin.math.exp
import com.aether.core.designsystem.tactile.TactileSound
import com.aether.core.designsystem.theme.AetherColorScheme
import com.aether.core.designsystem.theme.AetherTheme
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/** Pure geometry of the hue wheel (0° at the top, clockwise), unit-tested. */
object HueMath {
    const val FULL_TURN = 360f

    /** Hue for a touch at offset ([dx], [dy]) from the wheel centre. */
    fun hueAt(dx: Float, dy: Float): Float {
        val degrees = Math.toDegrees(atan2(dx.toDouble(), -dy.toDouble())).toFloat()
        return normalize(degrees)
    }

    fun normalize(hue: Float): Float = ((hue % FULL_TURN) + FULL_TURN) % FULL_TURN

    /** Offset of the thumb for [hue] on a ring of [radius]. */
    fun thumbOffset(hue: Float, radius: Float): Offset {
        val radians = hue / FULL_TURN * 2 * PI
        return Offset((radius * sin(radians)).toFloat(), (-radius * cos(radians)).toFloat())
    }

    /** Rounds to whole degrees and wraps 360 → 0, so TalkBack adjustments land on clean values. */
    fun snap(hue: Float): Float = normalize(hue.roundToInt().toFloat())
}

/** How the colours lie on the wheel, unit-tested. */
internal object HueRing {
    const val DROPS = 24
    const val STEP = HueMath.FULL_TURN / DROPS

    /** 1 for a drop right under [hue], falling to 0 a few drops away. */
    fun swell(drop: Int, hue: Float?): Float {
        if (hue == null) return 0f
        val away = abs(HueMath.normalize(drop * STEP - hue + HALF_TURN) - HALF_TURN)
        val x = away / REACH
        return exp(-x * x)
    }

    private const val HALF_TURN = 180f
    private const val REACH = 19f
}

/**
 * Twenty-four drops of gel in a circle, each in the colour your messages would really get. The drops swell under the
 * finger as it passes. Drag anywhere on the ring; TalkBack users adjust it like a slider (`setProgress`) and hear the
 * current hue as the state description.
 */
@Composable
fun HueWheel(
    hue: Float?,
    onHueChange: (Float) -> Unit,
    onHueChangeFinished: () -> Unit,
    label: String,
    valueDescription: String,
    modifier: Modifier = Modifier,
    diameter: Dp = 264.dp,
) {
    val colors = AetherTheme.colors
    val light = rememberStudioLight()
    val haptics = AetherTheme.haptics
    val sound = AetherTheme.soundEffects
    val latestChange by rememberUpdatedState(onHueChange)
    val latestFinish by rememberUpdatedState(onHueChangeFinished)
    val latestHaptics by rememberUpdatedState(haptics)
    val latestSound by rememberUpdatedState(sound)
    var lastDrop by remember { mutableIntStateOf(-1) }
    val base = remember(colors.palette) { AetherColorSchemes.forPalette(colors.palette) }
    val drops = remember(base) {
        List(HueRing.DROPS) { Matter(AccentHue.apply(base, it * HueRing.STEP).outgoingBubble, nacre = 0.5f, gel = true) }
    }
    val chosen = remember(base, hue) {
        if (hue == null) MatterSet.of(base).mine else Matter(AccentHue.apply(base, hue).outgoingBubble, nacre = 1f, gel = true)
    }
    val swells = List(HueRing.DROPS) { index ->
        animateFloatAsState(HueRing.swell(index, hue), AetherTheme.motion.tactilePress(), label = "hue-drop")
    }
    fun detent(next: Float) {
        val drop = (next / HueRing.STEP).roundToInt() % HueRing.DROPS
        if (drop == lastDrop) return
        lastDrop = drop
        latestHaptics.perform(HapticEvent.Detent)
    }
    Box(
        modifier
            .size(diameter)
            .semantics {
                contentDescription = label
                stateDescription = valueDescription
                progressBarRangeInfo = ProgressBarRangeInfo(hue ?: 0f, 0f..HueMath.FULL_TURN)
                setProgress { target ->
                    latestHaptics.perform(HapticEvent.Detent)
                    latestChange(HueMath.snap(target))
                    latestFinish()
                    true
                }
            }
            .hueGestures(
                onTap = { next ->
                    latestHaptics.perform(HapticEvent.Detent)
                    latestSound.play(TactileSound.Detent)
                    latestChange(next)
                    latestFinish()
                },
                onDrag = { next ->
                    detent(next)
                    latestChange(next)
                },
                onEnd = { latestFinish() },
            )
            .drawBehind {
                val radius = size.minDimension / 2f - LARGEST.toPx() / 2f
                drops.forEachIndexed { index, matter ->
                    val side = lerp(SMALLEST, LARGEST, swells[index].value).toPx()
                    val at = center + HueMath.thumbOffset(index * HueRing.STEP, radius)
                    drawMatter(matter, MatterShape.Capsule, light, at - Offset(side / 2f, side / 2f), Size(side, side))
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Box(Modifier.size(diameter * 0.44f).soapBubble(flowing = true, seed = 3.3f), contentAlignment = Alignment.Center) {
            Box(Modifier.size(diameter * 0.22f).matter(chosen, MatterShape.Bead))
        }
    }
}

private fun Modifier.hueGestures(onTap: (Float) -> Unit, onDrag: (Float) -> Unit, onEnd: () -> Unit): Modifier = this
    .pointerInput(Unit) {
        detectTapGestures { at -> onTap(HueMath.hueAt(at.x - size.width / 2f, at.y - size.height / 2f)) }
    }
    .pointerInput(Unit) {
        detectDragGestures(onDragEnd = onEnd, onDragCancel = onEnd) { change, _ ->
            onDrag(HueMath.hueAt(change.position.x - size.width / 2f, change.position.y - size.height / 2f))
        }
    }

private val SMALLEST = 22.dp
private val LARGEST = 46.dp
