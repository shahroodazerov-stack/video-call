package com.aether.core.designsystem.sheet

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.R
import com.aether.core.designsystem.glass.AetherGlassSurface
import com.aether.core.designsystem.glass.GlassSpec
import com.aether.core.designsystem.glass.LocalAetherHazeState
import com.aether.core.designsystem.theme.AetherTheme
import dev.chrisbanes.haze.HazeStyle
import dev.chrisbanes.haze.HazeTint
import dev.chrisbanes.haze.hazeEffect
import kotlin.math.roundToInt
import kotlinx.coroutines.launch

private val SheetShape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)
private const val BACKDROP_SCRIM_MAX = 1f

/**
 * Smoked optical-crystal bottom sheet with a blurred, dimming backdrop, a brushed champagne-gold top grabber
 * pill and spring-settled detents. Place it as the top-most layer of a full-size container (e.g.
 * [com.aether.core.designsystem.scaffold.AetherScaffold] `overlay`). Inner scrollables hand their overscroll to
 * the sheet through nested scrolling.
 */
@Composable
fun AetherBottomSheet(
    state: AetherSheetState,
    onDismissRequest: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    val scope = rememberCoroutineScope()
    val motion = AetherTheme.motion
    val colors = AetherTheme.colors
    val haptics = AetherTheme.haptics
    if (!state.isVisible) return
    BackHandler(enabled = state.target != SheetDetent.Hidden) { onDismissRequest() }
    BoxWithConstraints(modifier.fillMaxSize()) {
        val heightPx = with(LocalDensity.current) { maxHeight.toPx() }.coerceAtLeast(1f)
        val progress = { (state.currentFraction / state.minVisibleDetent.fraction).coerceIn(0f, 1f) }
        val hazeState = if (AetherTheme.ecoMode) null else LocalAetherHazeState.current
        val dismissLabel = stringResource(R.string.aether_sheet_dismiss)
        Box(
            Modifier
                .fillMaxSize()
                .then(
                    if (hazeState != null) {
                        Modifier.hazeEffect(hazeState, HazeStyle(colors.canvas, HazeTint(colors.scrim), 20.dp, 0f)) { alpha = progress() }
                    } else {
                        Modifier
                    },
                )
                .graphicsLayer { alpha = progress() * BACKDROP_SCRIM_MAX }
                .background(colors.scrim)
                .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onDismissRequest)
                .semantics { contentDescription = dismissLabel },
        )
        val draggableState = rememberDraggableState { delta -> state.dispatchRawDelta(-delta / heightPx) }
        val nestedScroll = remember(state, heightPx, motion) {
            SheetNestedScroll(state, heightPx) { velocity ->
                val detent = state.settle(velocity, motion.sheetDetent())
                haptics.onMechanicalDetent()
                if (detent == SheetDetent.Hidden) onDismissRequest()
            }
        }
        val sheetHeight = maxHeight * state.maxFraction
        AetherGlassSurface(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .height(sheetHeight)
                .offset { IntOffset(0, ((state.maxFraction - state.currentFraction) * heightPx).roundToInt()) }
                .nestedScroll(nestedScroll)
                .draggable(
                    state = draggableState,
                    orientation = Orientation.Vertical,
                    onDragStarted = { state.stopAnimation() },
                    onDragStopped = { velocity ->
                        val detent = state.settle(-velocity / heightPx, motion.sheetDetent())
                        haptics.onMechanicalDetent()
                        if (detent == SheetDetent.Hidden) onDismissRequest()
                    },
                ),
            shape = SheetShape,
            tint = colors.surfaceGlass,
            spec = GlassSpec(blurRadius = 32.dp, highlightAlpha = 0.28f, hairlineWidth = 0.85.dp),
            shadowElevation = 18.dp,
            border = colors.hairline,
        ) {
            Column(Modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.navigationBars)) {
                DragHandle(
                    onCycle = {
                        haptics.onMechanicalDetent()
                        scope.launch { state.animateTo(state.nextDetent(), motion.sheetDetent()) }
                    },
                )
                content()
            }
        }
    }
}

@Composable
private fun DragHandle(onCycle: () -> Unit) {
    val label = stringResource(R.string.aether_sheet_handle)
    val gold = AetherTheme.colors.specularHighlight
    val goldSheen = remember(gold) {
        Brush.horizontalGradient(
            0.0f to gold.copy(alpha = 0.48f),
            0.35f to gold.copy(alpha = 0.88f),
            0.52f to lerp(gold, Color.White, 0.34f),
            0.72f to gold.copy(alpha = 0.84f),
            1.0f to gold.copy(alpha = 0.48f),
        )
    }
    Box(
        Modifier
            .fillMaxWidth()
            .padding(vertical = 12.dp)
            .semantics(mergeDescendants = true) {
                contentDescription = label
                onClick { onCycle(); true }
            },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier
                .size(width = 40.dp, height = 4.dp)
                .clip(CircleShape)
                .background(goldSheen, CircleShape),
        )
    }
}

/** Lets inner lists expand the sheet before scrolling and collapse it once scrolled back to the top. */
private class SheetNestedScroll(
    private val state: AetherSheetState,
    private val heightPx: Float,
    private val onSettle: suspend (Float) -> Unit,
) : NestedScrollConnection {
    override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
        if (available.y < 0f && source == NestedScrollSource.UserInput && state.currentFraction < state.maxFraction) {
            val applied = state.dispatchRawDelta(-available.y / heightPx)
            return Offset(0f, -applied * heightPx)
        }
        return Offset.Zero
    }

    override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
        if (available.y > 0f && source == NestedScrollSource.UserInput) {
            val applied = state.dispatchRawDelta(-available.y / heightPx)
            return Offset(0f, -applied * heightPx)
        }
        return Offset.Zero
    }

    override suspend fun onPreFling(available: Velocity): Velocity {
        if (state.isSettled) return Velocity.Zero
        onSettle(-available.y / heightPx)
        return available
    }
}
