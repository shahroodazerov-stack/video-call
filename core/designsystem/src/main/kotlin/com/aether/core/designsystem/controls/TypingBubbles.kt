package com.aether.core.designsystem.controls

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.matter.soapBubble
import com.aether.core.designsystem.theme.AetherTheme
import kotlin.math.PI
import kotlin.math.sin

/** Somebody is writing: three soap bubbles bob in turn. */
@Composable
fun TypingBubbles(modifier: Modifier = Modifier, size: Dp = 22.dp) {
    val moving = AetherTheme.motion.ambientAnimationsEnabled && !AetherTheme.ecoMode
    val phase = if (moving) {
        rememberInfiniteTransition(label = "typing").animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(tween(PERIOD_MILLIS, easing = LinearEasing), RepeatMode.Restart),
            label = "typingPhase",
        )
    } else {
        remember { mutableFloatStateOf(0f) }
    }
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(-size * 0.08f), verticalAlignment = Alignment.CenterVertically) {
        SIZES.forEachIndexed { index, share ->
            Spacer(
                Modifier
                    .size(size * share)
                    .graphicsLayer {
                        val wave = sin((phase.value - index * LAG) * 2f * PI).toFloat()
                        translationY = -wave * size.toPx() * BOB
                        scaleX = 1f + wave * BREATH
                        scaleY = scaleX
                    }
                    .soapBubble(flowing = true, seed = index * 1.7f),
            )
        }
    }
}

private val SIZES = floatArrayOf(0.82f, 1f, 0.72f).toList()
private const val LAG = 0.17f
private const val BOB = 0.16f
private const val BREATH = 0.06f
private const val PERIOD_MILLIS = 1_300
