package com.aether.core.designsystem.controls

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.layout.Spacer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.theme.AetherTheme

/**
 * Progress around something round. The track is a faint groove and the part that is done is a thick, plain cord:
 * a ring runs around faces and films, which bring the colour themselves.
 */
@Composable
fun AetherRing(
    progress: Float,
    modifier: Modifier = Modifier,
    color: Color = AetherTheme.colors.ink,
    width: Dp = 5.dp,
) {
    val shown by animateFloatAsState(progress.coerceIn(0f, 1f), AetherTheme.motion.swipeSnap(), label = "ring")
    Spacer(
        modifier.drawBehind {
            val thickness = width.toPx()
            val side = size.minDimension - thickness
            val corner = Offset((size.width - side) / 2f, (size.height - side) / 2f)
            val stroke = Stroke(thickness, cap = StrokeCap.Round)
            drawArc(color.copy(alpha = color.alpha * GROOVE), 0f, FULL, false, corner, Size(side, side), style = stroke)
            if (shown > 0f) drawArc(color, TOP, shown.coerceAtLeast(MIN_SHARE) * FULL, false, corner, Size(side, side), style = stroke)
        },
    )
}

private const val GROOVE = 0.22f
private const val FULL = 360f
private const val TOP = -90f
private const val MIN_SHARE = 0.02f
