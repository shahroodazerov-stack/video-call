package com.aether.core.media.pip

import android.view.TextureView
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.VectorConverter
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.absoluteOffset
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aether.core.designsystem.controls.OverlayPebble
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.icon.image
import com.aether.core.designsystem.matter.soapBubble
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.media.R
import kotlin.math.roundToInt
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Floating mini video player overlay. Place it once at the root of the app (above navigation): it follows the
 * [FloatingPlayerController] state, can be dragged and flung to any corner (spring snap), dismissed by dropping on
 * the bottom target, and tapped to reveal play/pause, expand ([onExpand]) and close controls. Hidden while the
 * activity is in OS PiP (the host renders the full-bleed video there).
 */
@Composable
fun FloatingVideoPlayer(controller: FloatingPlayerController, onExpand: (String) -> Unit, modifier: Modifier = Modifier) {
    val state by controller.state.collectAsStateWithLifecycle()
    val uri = state.uri ?: return
    val density = LocalDensity.current
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val insets = WindowInsets.safeDrawing
    BoxWithConstraints(modifier.fillMaxSize()) {
        val screenW = constraints.maxWidth.toFloat()
        val screenH = constraints.maxHeight.toFloat()
        if (state.inSystemPip) {
            VideoSurface(controller, Modifier.fillMaxSize())
            return@BoxWithConstraints
        }
        val (w, h) = FloatingWindowMath.size(state.aspect, screenW)
        val margin = with(density) { 12.dp.toPx() }
        val top = insets.getTop(density).toFloat()
        val bottom = insets.getBottom(density).toFloat()
        fun target(corner: FloatingCorner): Offset {
            val b = FloatingWindowMath.anchor(corner, w, h, screenW, screenH, margin, top, bottom)
            val left = if (rtl) screenW - b.left - w else b.left
            return Offset(left, b.top)
        }
        val position = remember(uri) { Animatable(target(state.corner), Offset.VectorConverter) }
        LaunchedEffect(state.corner, w, h, screenW, screenH) { position.animateTo(target(state.corner)) }
        val scope = rememberCoroutineScope()
        var showControls by remember { mutableStateOf(false) }
        var dragging by remember { mutableStateOf(false) }
        LaunchedEffect(showControls) {
            if (showControls) {
                delay(CONTROLS_TIMEOUT_MS)
                showControls = false
            }
        }
        if (dragging) {
            Box(
                Modifier
                    .align(Alignment.BottomCenter)
                    .offset(y = (-28).dp)
                    .size(76.dp)
                    .soapBubble(filled = true, hero = false, seed = 2.2f),
                contentAlignment = Alignment.Center,
            ) { Icon(AetherIcon.Close.image, contentDescription = null, tint = AetherTheme.colors.ink, modifier = Modifier.size(28.dp)) }
        }
        Box(
            Modifier
                // position is in absolute (left-origin) pixels; RTL mirroring already happened in target().
                .align(AbsoluteAlignment.TopLeft)
                .absoluteOffset { IntOffset(position.value.x.roundToInt(), position.value.y.roundToInt()) }
                .size(with(density) { w.toDp() }, with(density) { h.toDp() })
                .shadow(12.dp, WindowShape)
                .clip(WindowShape)
                .background(Color.Black)
                .pointerInput(uri, w, h) {
                    val tracker = VelocityTracker()
                    detectDragGestures(
                        onDragStart = {
                            dragging = true
                            tracker.resetTracking()
                        },
                        onDragEnd = {
                            dragging = false
                            val v = tracker.calculateVelocity()
                            val cx = position.value.x + w / 2
                            val cy = position.value.y + h / 2
                            if (FloatingWindowMath.shouldDismiss(cx, cy, screenW, screenH)) {
                                controller.close()
                            } else {
                                val ltrX = if (rtl) screenW - cx else cx
                                val vx = if (rtl) -v.x else v.x
                                val corner = FloatingWindowMath.snap(ltrX, cy, vx, v.y, screenW, screenH)
                                controller.moveTo(corner)
                                scope.launch { position.animateTo(target(corner)) }
                            }
                        },
                        onDragCancel = {
                            dragging = false
                            scope.launch { position.animateTo(target(state.corner)) }
                        },
                    ) { change, drag ->
                        change.consume()
                        tracker.addPosition(change.uptimeMillis, change.position)
                        scope.launch { position.snapTo(position.value + drag) }
                    }
                },
        ) {
            VideoSurface(controller, Modifier.fillMaxSize())
            // Taps are caught above the embedded View, which would otherwise receive them first.
            Box(Modifier.fillMaxSize().pointerInput(uri) { detectTapGestures { showControls = !showControls } })
            if (showControls) Controls(state, controller, onExpand = { state.sourceKey?.let(onExpand) })
        }
    }
}

@Composable
private fun VideoSurface(controller: FloatingPlayerController, modifier: Modifier) {
    AndroidView(
        factory = { ctx -> TextureView(ctx).also { view -> controller.player?.setVideoTextureView(view) } },
        update = { view -> controller.player?.setVideoTextureView(view) },
        modifier = modifier,
    )
}

@Composable
private fun Controls(state: FloatingPlayerState, controller: FloatingPlayerController, onExpand: () -> Unit) {
    Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = SCRIM))) {
        Row(Modifier.align(Alignment.Center), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ControlButton(AetherIcon.Expand, stringResource(R.string.media_pip_expand), onExpand)
            ControlButton(
                if (state.isPlaying) AetherIcon.Pause else AetherIcon.Play,
                stringResource(if (state.isPlaying) R.string.media_pip_pause else R.string.media_pip_play),
                controller::togglePlay,
            )
            ControlButton(AetherIcon.Close, stringResource(R.string.media_pip_close), controller::close)
        }
    }
}

@Composable
private fun ControlButton(
    icon: AetherIcon,
    label: String,
    onClick: () -> Unit,
) = OverlayPebble(icon, label, size = 44.dp, onClick = onClick)

private val WindowShape = RoundedCornerShape(22.dp)
private const val SCRIM = 0.45f
private const val CONTROLS_TIMEOUT_MS = 3_000L
