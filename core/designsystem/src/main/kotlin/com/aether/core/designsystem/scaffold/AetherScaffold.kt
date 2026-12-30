package com.aether.core.designsystem.scaffold

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.theme.AetherTheme
import kotlin.math.max

private enum class ScaffoldSlot { Background, Content, Top, Bottom, Overlay }

/**
 * Edge-to-edge screen skeleton. There is no header bar: content is laid out full-bleed, and with [mist] it dissolves
 * before it reaches the floating chrome, so the wallpaper stays whole. Content receives [PaddingValues] covering
 * status bar + [topBar] and navigation bar / keyboard + [bottomBar]. The bottom slot rides the IME frame-by-frame
 * (`WindowInsets.ime`, driven by `WindowInsetsAnimationCompat`), and [LocalImeAnimationState] exposes progress for list
 * anchoring.
 */
@Composable
fun AetherScaffold(
    modifier: Modifier = Modifier,
    topBar: @Composable () -> Unit = {},
    bottomBar: @Composable () -> Unit = {},
    overlay: @Composable () -> Unit = {},
    background: @Composable () -> Unit = {},
    containerColor: Color = AetherTheme.colors.canvas,
    mist: Boolean = true,
    content: @Composable (PaddingValues) -> Unit,
) {
    val ime = rememberImeAnimationState()
    val layoutDirection = LocalLayoutDirection.current
    val statusInsets = WindowInsets.statusBars
    val bottomInsets = WindowInsets.navigationBars.union(WindowInsets.ime)
    val sideInsets = WindowInsets.displayCutout.union(WindowInsets.navigationBars)
    CompositionLocalProvider(LocalImeAnimationState provides ime, LocalContentColor provides AetherTheme.colors.ink) {
        SubcomposeLayout(modifier.background(containerColor)) { constraints ->
            val loose = constraints.copy(minWidth = 0, minHeight = 0)
            val full = Constraints.fixed(constraints.maxWidth, constraints.maxHeight)
            val top = subcompose(ScaffoldSlot.Top) {
                Box(Modifier.fillMaxWidth().windowInsetsPadding(statusInsets)) { topBar() }
            }.map { it.measure(loose) }
            val bottom = subcompose(ScaffoldSlot.Bottom) {
                Box(Modifier.fillMaxWidth().windowInsetsPadding(bottomInsets)) { bottomBar() }
            }.map { it.measure(loose) }
            val topHeight = top.maxOfOrNull { it.height } ?: 0
            val bottomHeight = bottom.maxOfOrNull { it.height } ?: 0
            val sides = sideInsets.asPaddingValues(this)
            val padding = PaddingValues(
                start = sides.calculateStartPadding(layoutDirection),
                top = max(topHeight, statusInsets.getTop(this)).toDp(),
                end = sides.calculateEndPadding(layoutDirection),
                bottom = max(bottomHeight, bottomInsets.getBottom(this)).toDp(),
            )
            val backgroundPlaceables = subcompose(ScaffoldSlot.Background) { Box(Modifier.fillMaxSize()) { background() } }
                .map { it.measure(full) }
            val contentPlaceables = subcompose(ScaffoldSlot.Content) {
                val edges = MistEdges(
                    clearTop = statusInsets.getTop(this).toFloat(),
                    top = topHeight.toFloat(),
                    clearBottom = bottomInsets.getBottom(this).toFloat(),
                    bottom = bottomHeight.toFloat(),
                )
                Box(Modifier.fillMaxSize().then(if (mist) Modifier.mist(edges) else Modifier)) { content(padding) }
            }.map { it.measure(full) }
            val overlays = subcompose(ScaffoldSlot.Overlay) {
                Box(Modifier.fillMaxSize().windowInsetsPadding(statusInsets), contentAlignment = Alignment.TopCenter) { overlay() }
            }.map { it.measure(full) }
            layout(constraints.maxWidth, constraints.maxHeight) {
                backgroundPlaceables.forEach { it.place(0, 0) }
                contentPlaceables.forEach { it.place(0, 0) }
                top.forEach { it.place(0, 0) }
                bottom.forEach { it.place(0, constraints.maxHeight - it.height) }
                overlays.forEach { it.place(0, 0) }
            }
        }
    }
}

/** Where the content starts to fade and where it is gone, in pixels from each edge. */
private data class MistEdges(val clearTop: Float, val top: Float, val clearBottom: Float, val bottom: Float) {
    /** Rows are gone behind the lower part of the bottom controls and only shimmer through between them. */
    val goneBottom: Float get() = clearBottom + (bottom - clearBottom) * MIST_BASE
}

/** Fades the content itself towards the chrome instead of painting a bar over it. */
private fun Modifier.mist(edges: MistEdges): Modifier = graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
    .drawWithCache {
        val reach = MIST_REACH.toPx()
        val height = size.height.coerceAtLeast(1f)
        val top = if (edges.top <= edges.clearTop) null else mask(edges.clearTop * MIST_START, edges.top + reach, height, fromTop = true)
        val statusOnly = edges.top <= edges.clearTop && edges.clearTop > 0f
        val plain = if (statusOnly) mask(0f, edges.clearTop + reach / 2, height, fromTop = true) else null
        val bottom = if (edges.bottom <= 0f) null else mask(edges.goneBottom, edges.bottom + reach, height, fromTop = false)
        onDrawWithContent {
            drawContent()
            top?.let { drawRect(it, blendMode = BlendMode.DstIn) }
            plain?.let { drawRect(it, blendMode = BlendMode.DstIn) }
            bottom?.let { drawRect(it, blendMode = BlendMode.DstIn) }
        }
    }

private fun mask(gone: Float, whole: Float, height: Float, fromTop: Boolean): Brush {
    val from = if (fromTop) gone else height - gone
    val to = if (fromTop) whole else height - whole
    return Brush.verticalGradient(
        0f to Color.Transparent,
        0.50f to Color.Black.copy(alpha = 0.02f),
        0.70f to Color.Black.copy(alpha = 0.20f),
        0.86f to Color.Black.copy(alpha = 0.66f),
        1f to Color.Black,
        startY = from,
        endY = to,
    )
}

private val MIST_REACH = 18.dp
private const val MIST_START = 0.7f
private const val MIST_BASE = 0.38f
