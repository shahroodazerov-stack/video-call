package com.aether.core.designsystem.matter

import android.os.Build
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.theme.AetherTheme

/**
 * Steps a whole page back while something floats in front of it: it shrinks a little, loses focus and fades into
 * the canvas. Nothing dark is laid over it.
 */
fun Modifier.recede(away: Boolean, blur: Dp = 14.dp): Modifier = composed {
    val amount by animateFloatAsState(if (away) 1f else 0f, AetherTheme.motion.swipeSnap(), label = "recede")
    val blurs = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !AetherTheme.ecoMode
    graphicsLayer {
        val t = amount.coerceIn(0f, 1f)
        if (t <= 0f) return@graphicsLayer
        scaleX = 1f - t * SHRINK
        scaleY = scaleX
        alpha = 1f - t * if (blurs) FADE_BLURRED else FADE_SHARP
        val radius = blur.toPx() * t
        renderEffect = if (blurs && radius > 0.5f) BlurEffect(radius, radius, TileMode.Decal) else null
    }
}

/** Lets a floating slab come up the way a bubble does: a little too far, then back. */
fun Modifier.riseIn(): Modifier = composed {
    val motion = AetherTheme.motion
    val rise = remember { Animatable(if (motion.reducedMotion) 1f else RISE_FROM) }
    LaunchedEffect(Unit) { rise.animateTo(1f, motion.orbBloom()) }
    graphicsLayer {
        scaleX = rise.value
        scaleY = rise.value
    }
}

private const val RISE_FROM = 0.82f
private const val SHRINK = 0.05f
private const val FADE_BLURRED = 0.55f
private const val FADE_SHARP = 0.86f
