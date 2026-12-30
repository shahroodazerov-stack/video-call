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
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.R
import com.aether.core.designsystem.controls.contrastOutline
import com.aether.core.designsystem.haptics.HapticEvent
import com.aether.core.designsystem.matter.Give
import com.aether.core.designsystem.matter.MatterShape
import com.aether.core.designsystem.matter.matter
import com.aether.core.designsystem.matter.rememberPress
import com.aether.core.designsystem.matter.squish
import com.aether.core.designsystem.theme.AetherTheme
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/**
 * A slab that slides up from below, with springy detents and a bead to pull it by. Place it as the top-most layer
 * of a full-size container (e.g. [com.aether.core.designsystem.scaffold.AetherScaffold] `overlay`). Inner
 * scrollables hand their overscroll to the sheet through nested scrolling.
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
        val progress = { (state.shownFraction / minOf(state.minVisibleDetent.fraction, state.contentFraction)).coerceIn(0f, 1f) }
        val dismissLabel = stringResource(R.string.aether_sheet_dismiss)
        Box(
            Modifier
                .fillMaxSize()
                .graphicsLayer { alpha = progress() }
                .background(colors.scrim)
                .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onDismissRequest)
                .semantics { contentDescription = dismissLabel },
        )
        val draggableState = rememberDraggableState { delta -> state.dispatchRawDelta(-delta / heightPx) }
        val nestedScroll = remember(state, heightPx, motion) {
            SheetNestedScroll(state, heightPx) { velocity ->
                val detent = state.settle(velocity, motion.sheetDetent())
                haptics.perform(HapticEvent.Detent)
                if (detent == SheetDetent.Hidden) onDismissRequest()
            }
        }
        Box(
            Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .height(maxHeight * state.maxFraction)
                .offset { IntOffset(0, ((state.maxFraction - state.shownFraction) * heightPx).roundToInt()) }
                .nestedScroll(nestedScroll)
                .draggable(
                    state = draggableState,
                    orientation = Orientation.Vertical,
                    onDragStarted = { state.stopAnimation() },
                    onDragStopped = { velocity ->
                        val detent = state.settle(-velocity / heightPx, motion.sheetDetent())
                        haptics.perform(HapticEvent.Detent)
                        if (detent == SheetDetent.Hidden) onDismissRequest()
                    },
                )
                .matter(AetherTheme.matter.raised, MatterShape.Sheet)
                .contrastOutline(MatterShape.Sheet)
                .clip(MatterShape.Sheet),
        ) {
            CompositionLocalProvider(LocalContentColor provides colors.ink) {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .onSizeChanged { state.contentFraction = (it.height / heightPx).coerceIn(SHORTEST, 1f) }
                        .windowInsetsPadding(WindowInsets.navigationBars),
                ) {
                    SheetHandle(
                        onCycle = {
                            haptics.perform(HapticEvent.Detent)
                            scope.launch { state.animateTo(state.nextDetent(), motion.sheetDetent()) }
                        },
                    )
                    content()
                }
            }
        }
    }
}

/** A groove with a bead of the user's own matter in it. */
@Composable
private fun SheetHandle(onCycle: () -> Unit) {
    val label = stringResource(R.string.aether_sheet_handle)
    val press = rememberPress()
    Box(
        Modifier
            .fillMaxWidth()
            .padding(top = 12.dp, bottom = 10.dp)
            .semantics(mergeDescendants = true) {
                contentDescription = label
                onClick { onCycle(); true }
            },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier
                .size(width = 46.dp, height = 8.dp)
                .squish(press, give = Give.Soft, haptic = null, sound = null)
                .matter(AetherTheme.matter.well, MatterShape.Capsule, press),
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

/** Even a sheet with next to nothing in it stays large enough to be grabbed. */
private const val SHORTEST = 0.12f
