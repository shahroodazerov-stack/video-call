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
import androidx.compose.foundation.layout.windowInsetsBottomHeight
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.windowInsetsTopHeight
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.Constraints
import com.aether.core.designsystem.glass.LocalAetherHazeState
import com.aether.core.designsystem.glass.LocalInsideGlassSource
import com.aether.core.designsystem.glass.aetherGlassSource
import com.aether.core.designsystem.glass.rememberAetherGlassState
import com.aether.core.designsystem.theme.AetherTheme
import kotlin.math.max

private enum class ScaffoldSlot { Background, Content, Top, Bottom, Overlay, Scrims }

/**
 * Edge-to-edge screen skeleton. Content is laid out full-bleed under translucent system-bar scrims and floating
 * glass chrome; it receives [PaddingValues] covering status bar + [topBar] and navigation bar / keyboard +
 * [bottomBar]. The bottom slot rides the IME frame-by-frame (`WindowInsets.ime`, driven by
 * `WindowInsetsAnimationCompat`), and [LocalImeAnimationState] exposes progress for list anchoring.
 */
@Composable
fun AetherScaffold(
    modifier: Modifier = Modifier,
    topBar: @Composable () -> Unit = {},
    bottomBar: @Composable () -> Unit = {},
    overlay: @Composable () -> Unit = {},
    background: @Composable () -> Unit = {},
    containerColor: Color = AetherTheme.colors.canvas,
    systemBarScrims: Boolean = true,
    content: @Composable (PaddingValues) -> Unit,
) {
    val glass = rememberAetherGlassState()
    val ime = rememberImeAnimationState()
    val layoutDirection = LocalLayoutDirection.current
    val statusInsets = WindowInsets.statusBars
    val bottomInsets = WindowInsets.navigationBars.union(WindowInsets.ime)
    val sideInsets = WindowInsets.displayCutout.union(WindowInsets.navigationBars)
    CompositionLocalProvider(LocalAetherHazeState provides glass, LocalImeAnimationState provides ime) {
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
                CompositionLocalProvider(LocalInsideGlassSource provides true) {
                    Box(Modifier.fillMaxSize().aetherGlassSource(glass)) { content(padding) }
                }
            }.map { it.measure(full) }
            val scrims = if (systemBarScrims) {
                subcompose(ScaffoldSlot.Scrims) { SystemBarScrims(containerColor) }.map { it.measure(full) }
            } else {
                emptyList()
            }
            val overlays = subcompose(ScaffoldSlot.Overlay) {
                Box(Modifier.fillMaxSize().windowInsetsPadding(statusInsets), contentAlignment = Alignment.TopCenter) { overlay() }
            }.map { it.measure(full) }
            layout(constraints.maxWidth, constraints.maxHeight) {
                backgroundPlaceables.forEach { it.place(0, 0) }
                contentPlaceables.forEach { it.place(0, 0) }
                scrims.forEach { it.place(0, 0) }
                top.forEach { it.place(0, 0) }
                bottom.forEach { it.place(0, constraints.maxHeight - it.height) }
                overlays.forEach { it.place(0, 0) }
            }
        }
    }
}

/** Translucent gradient scrims under the status and navigation bars. */
@Composable
private fun SystemBarScrims(color: Color) {
    Box(Modifier.fillMaxSize()) {
        Box(
            Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth()
                .windowInsetsTopHeight(WindowInsets.statusBars)
                .background(Brush.verticalGradient(listOf(color.copy(alpha = SCRIM_ALPHA), color.copy(alpha = 0f)))),
        )
        Box(
            Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .windowInsetsBottomHeight(WindowInsets.navigationBars)
                .background(Brush.verticalGradient(listOf(color.copy(alpha = 0f), color.copy(alpha = SCRIM_ALPHA)))),
        )
    }
}

private const val SCRIM_ALPHA = 0.72f
