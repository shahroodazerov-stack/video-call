package com.aether.core.designsystem.controls

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.theme.AetherTheme
import kotlin.math.PI
import kotlin.math.sin

/** Three drops passing a wave along: the app's only waiting sign. It stands still when motion is reduced. */
@Composable
fun BubbleLoader(color: Color = LocalContentColor.current, modifier: Modifier = Modifier, width: Dp = 30.dp) {
    val moving = AetherTheme.motion.ambientAnimationsEnabled && !AetherTheme.ecoMode
    val phase by if (moving) {
        rememberInfiniteTransition(label = "loader").animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(tween(PERIOD_MILLIS, easing = LinearEasing), RepeatMode.Restart),
            label = "loaderPhase",
        )
    } else {
        remember { mutableFloatStateOf(STILL_PHASE) }
    }
    Canvas(modifier.size(width, width * 0.6f)) {
        val unit = size.width / (DROPS * 2 - 1)
        repeat(DROPS) { index ->
            val wave = sin((phase - index * LAG) * 2f * PI).toFloat()
            val radius = unit * (0.44f + 0.14f * wave)
            drawCircle(color, radius, Offset(unit * (index * 2 + 0.5f), size.height / 2f - wave * size.height * 0.16f))
        }
    }
}

private const val DROPS = 3
private const val LAG = 0.16f
private const val PERIOD_MILLIS = 1_100
private const val STILL_PHASE = 0.3f
