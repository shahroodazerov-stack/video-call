package com.aether.feature.chat.conversation.components

import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.controls.SwipeBubble
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.icon.image
import com.aether.core.designsystem.tactile.TactileSound
import com.aether.core.designsystem.theme.AetherTheme
import kotlin.math.roundToInt
import kotlinx.coroutines.launch

/** Pure swipe-to-reply geometry (Phase 092), unit-tested. */
object SwipeReplyMath {
    /** Fraction of [maxTravel] at which releasing triggers a reply. */
    const val THRESHOLD_FRACTION = 0.5f

    /**
     * Rubber-band resistance: the bubble follows the finger 1:1 at first, then asymptotically approaches
     * [maxTravel] so it never escapes the row. Negative input (wrong direction) is clamped to 0.
     */
    fun resisted(raw: Float, maxTravel: Float): Float {
        if (raw <= 0f || maxTravel <= 0f) return 0f
        return maxTravel * (1f - 1f / (raw / maxTravel + 1f))
    }

    fun crossed(offset: Float, maxTravel: Float): Boolean = offset >= maxTravel * THRESHOLD_FRACTION
}

/**
 * Pull a message towards the end of the line to answer it. A bubble grows in the gap; it ticks and turns to film at
 * the point where letting go starts the reply.
 */
@Composable
fun SwipeToReply(enabled: Boolean, onReply: () -> Unit, modifier: Modifier = Modifier, content: @Composable BoxScope.() -> Unit) {
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val maxTravel = with(LocalDensity.current) { MAX_TRAVEL.toPx() }
    val offset = remember { Animatable(0f) }
    var armed by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val currentOnReply by rememberUpdatedState(onReply)
    val haptics by rememberUpdatedState(AetherTheme.haptics)
    val sound by rememberUpdatedState(AetherTheme.soundEffects)
    val motion by rememberUpdatedState(AetherTheme.motion)
    Box(
        modifier.pointerInput(enabled, rtl, maxTravel) {
            if (!enabled) return@pointerInput
            var raw = 0f
            fun settle() {
                armed = false
                scope.launch { offset.animateTo(0f, motion.swipeSnap()) }
            }
            detectHorizontalDragGestures(
                onDragStart = { raw = 0f },
                onDragEnd = {
                    if (armed) currentOnReply()
                    settle()
                },
                onDragCancel = { settle() },
                onHorizontalDrag = { change, dragAmount ->
                    raw += if (rtl) -dragAmount else dragAmount
                    if (raw > 0f) change.consume()
                    val next = SwipeReplyMath.resisted(raw, maxTravel)
                    val crossed = SwipeReplyMath.crossed(next, maxTravel)
                    if (crossed && !armed) {
                        haptics.onSwipeReplyThreshold()
                        sound.play(TactileSound.Pop)
                    }
                    armed = crossed
                    scope.launch { offset.snapTo(next) }
                },
            )
        },
    ) {
        if (offset.value > MIN_VISIBLE_OFFSET_PX) {
            SwipeBubble(
                icon = AetherIcon.Reply.image,
                armed = armed,
                growth = { (offset.value / (maxTravel * SwipeReplyMath.THRESHOLD_FRACTION)).coerceIn(0f, 1f) },
                size = 46.dp,
                seed = 2.6f,
                modifier = Modifier.align(Alignment.CenterStart),
            )
        }
        Box(Modifier.offset { IntOffset(((if (rtl) -1 else 1) * offset.value).roundToInt(), 0) }) { content() }
    }
}

private val MAX_TRAVEL = 116.dp
private const val MIN_VISIBLE_OFFSET_PX = 0.5f
