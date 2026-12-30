package com.aether.core.designsystem.placeholder

import android.graphics.Matrix
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.LinearGradientShader
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.bubble.ClusterPosition
import com.aether.core.designsystem.theme.AetherTheme

private const val SHIMMER_PERIOD_MILLIS = 1400

/** One shared sweep clock so every skeleton on screen shimmers in phase. */
val LocalShimmerProgress = staticCompositionLocalOf<State<Float>?> { null }

@Composable
fun rememberShimmerProgress(): State<Float> {
    if (!AetherTheme.motion.ambientAnimationsEnabled) return remember { mutableFloatStateOf(STATIC_PROGRESS) }
    return rememberInfiniteTransition(label = "shimmer").animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(SHIMMER_PERIOD_MILLIS, easing = LinearEasing), RepeatMode.Restart),
        label = "shimmerProgress",
    )
}

private const val STATIC_PROGRESS = 0.5f

/** Provides a single shimmer clock to all skeletons in [content]. */
@Composable
fun ShimmerHost(content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalShimmerProgress provides rememberShimmerProgress(), content = content)
}

/**
 * GPU shimmer: one gradient shader per size, swept by mutating its local matrix inside the draw phase. Frames
 * allocate nothing and never recompose; only the draw layer is invalidated by [progress].
 */
fun Modifier.shimmer(progress: State<Float>, base: Color, highlight: Color): Modifier = drawWithCache {
    val band = size.width.coerceAtLeast(1f)
    val shader = LinearGradientShader(
        from = Offset.Zero,
        to = Offset(band, 0f),
        colors = listOf(base, highlight, base),
    )
    val brush = ShaderBrush(shader)
    val matrix = Matrix()
    onDrawBehind {
        drawRect(base)
        matrix.setTranslate((progress.value * 2f - 1f) * band, 0f)
        shader.setLocalMatrix(matrix)
        drawRect(brush)
    }
}

@Composable
private fun shimmerProgress(): State<Float> = LocalShimmerProgress.current ?: rememberShimmerProgress()

/** A shimmering block of arbitrary [shape]. */
@Composable
fun SkeletonBlock(modifier: Modifier = Modifier, shape: Shape = RoundedCornerShape(8.dp)) {
    val colors = AetherTheme.colors
    Box(modifier.clip(shape).shimmer(shimmerProgress(), colors.shimmerBase, colors.shimmerHighlight))
}

@Composable
fun SkeletonLine(widthFraction: Float, modifier: Modifier = Modifier, height: Dp = 12.dp) {
    SkeletonBlock(modifier.fillMaxWidth(widthFraction).height(height), RoundedCornerShape(height / 2))
}

/** Placeholder for a chat-list row: avatar + two text lines. */
@Composable
fun ChatListItemSkeleton(modifier: Modifier = Modifier) {
    Row(
        modifier = modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        SkeletonBlock(Modifier.size(52.dp), CircleShape)
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            SkeletonLine(0.55f, height = 14.dp)
            SkeletonLine(0.85f)
        }
    }
}

/** Placeholder bubble using the real bubble geometry so content swaps in without a layout jump. */
@Composable
fun MessageBubbleSkeleton(isOutgoing: Boolean, modifier: Modifier = Modifier, widthFraction: Float = 0.6f, height: Dp = 44.dp) {
    val geometry = AetherTheme.bubbleGeometry
    Box(
        modifier = modifier.fillMaxWidth().padding(top = geometry.groupSpacing),
        contentAlignment = if (isOutgoing) Alignment.CenterEnd else Alignment.CenterStart,
    ) {
        SkeletonBlock(
            modifier = Modifier.fillMaxWidth(widthFraction).height(height),
            shape = geometry.shape(ClusterPosition.Single, isOutgoing),
        )
    }
}

/** A conversation-shaped stack of bubble skeletons sharing one shimmer clock. */
@Composable
fun ConversationSkeleton(modifier: Modifier = Modifier, rows: Int = 6) {
    ShimmerHost {
        Column(modifier.padding(horizontal = 12.dp)) {
            repeat(rows) { index ->
                MessageBubbleSkeleton(
                    isOutgoing = index % 3 == 1,
                    widthFraction = SKELETON_WIDTHS[index % SKELETON_WIDTHS.size],
                )
            }
        }
    }
}

private val SKELETON_WIDTHS = floatArrayOf(0.62f, 0.48f, 0.74f, 0.4f, 0.66f, 0.54f)
