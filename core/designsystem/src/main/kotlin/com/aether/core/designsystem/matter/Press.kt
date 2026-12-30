package com.aether.core.designsystem.matter

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.SpringSpec
import androidx.compose.animation.core.spring
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.changedToDownIgnoreConsumed
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import com.aether.core.designsystem.haptics.HapticEvent
import com.aether.core.designsystem.tactile.TactileSound
import com.aether.core.designsystem.theme.AetherTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

/**
 * How a surface gives way under a finger. [depth] is how much it squashes, [stretch] how far it can be pulled out of
 * place before it slips back.
 */
data class Give(val depth: Float = 1f, val stretch: Float = 1f) {
    companion object {
        /** Small beads and pebbles: they squash a lot and stretch like gum. */
        val Soft = Give()

        /** Message pillows and wide buttons. */
        val Firm = Give(depth = 0.55f, stretch = 0.45f)

        /** Large trays and rows, which only breathe. */
        val Stiff = Give(depth = 0.22f, stretch = 0.12f)
    }
}

/**
 * One finger on one surface. The renderer reads it as a [Dent], the layer in [squish] as squash and stretch, so the
 * reflection bends exactly where the finger is while the whole body leans after it.
 */
@Stable
class PressState(private val scope: CoroutineScope) : Dent {
    private val press = Animatable(0f, THRESHOLD)
    private val pullX = Animatable(0f, THRESHOLD)
    private val pullY = Animatable(0f, THRESHOLD)
    override var x: Float by mutableFloatStateOf(0f)
        private set
    override var y: Float by mutableFloatStateOf(0f)
        private set
    override val depth: Float get() = press.value

    internal val stretchX: Float get() = pullX.value
    internal val stretchY: Float get() = pullY.value

    /** True while the surface is held or still settling. */
    val busy: Boolean get() = press.value != 0f || pullX.value != 0f || pullY.value != 0f

    fun down(at: Offset) {
        x = at.x
        y = at.y
        press.launchTo(1f, Squash)
    }

    /** Follows the finger from [start]; the pull weakens with distance, as a rubber skin does. */
    internal fun drag(at: Offset, start: Offset, reach: Float) {
        x = at.x
        y = at.y
        val dx = at.x - start.x
        val dy = at.y - start.y
        val distance = sqrt(dx * dx + dy * dy)
        if (distance < 1f || reach <= 0f) return
        val pull = reach * (1f - 1f / (1f + distance / (reach * SLACK))) / distance
        pullX.launchTo(dx * pull, Follow)
        pullY.launchTo(dy * pull, Follow)
    }

    fun release() {
        press.launchTo(0f, Rebound)
        pullX.launchTo(0f, Rebound)
        pullY.launchTo(0f, Rebound)
    }

    /** A push that comes from the app rather than a finger, such as a message landing. */
    fun knock(at: Offset, strength: Float = 1f) {
        x = at.x
        y = at.y
        scope.launch {
            press.snapTo(strength)
            press.animateTo(0f, Rebound)
        }
    }

    private fun Animatable<Float, AnimationVector1D>.launchTo(target: Float, spec: SpringSpec<Float>) {
        scope.launch { animateTo(target, spec) }
    }

    private companion object {
        const val THRESHOLD = 0.001f
        const val SLACK = 3f
        val Squash = spring<Float>(dampingRatio = 0.72f, stiffness = 1_400f)
        val Follow = spring<Float>(dampingRatio = 0.8f, stiffness = 900f)

        /** Underdamped on purpose: a released bubble rings twice before it rests. */
        val Rebound = spring<Float>(dampingRatio = 0.34f, stiffness = 420f)
    }
}

@Composable
fun rememberPress(): PressState {
    val scope = rememberCoroutineScope()
    return remember(scope) { PressState(scope) }
}

/**
 * Makes a surface physically react to touch without taking the gesture away from `clickable` or a scrolling parent.
 * Give the same [state] to [matter] or [soapBubble] and the reflections dent under the finger as well.
 *
 * With reduced motion or Eco mode the body stays still; the haptic and the sound of a completed tap remain.
 */
fun Modifier.squish(
    state: PressState? = null,
    enabled: Boolean = true,
    give: Give = Give.Firm,
    haptic: HapticEvent? = HapticEvent.Tap,
    sound: TactileSound? = TactileSound.Tap,
): Modifier = if (!enabled) this else composed {
    val press = state ?: rememberPress()
    val moves = !AetherTheme.motion.reducedMotion && !AetherTheme.ecoMode
    val haptics by rememberUpdatedState(AetherTheme.haptics)
    val sounds by rememberUpdatedState(AetherTheme.soundEffects)
    val currentHaptic by rememberUpdatedState(haptic)
    val currentSound by rememberUpdatedState(sound)
    val touch = Modifier.pointerInput(press, moves, give) {
        awaitPointerEventScope {
            while (true) {
                if (followFinger(press.takeIf { moves }, give)) {
                    currentHaptic?.let(haptics::perform)
                    currentSound?.let(sounds::play)
                }
            }
        }
    }
    if (moves) this.then(Modifier.jelly(press, give)).then(touch) else this.then(touch)
}

/** Squashes and stretches the body while keeping its volume. */
private fun Modifier.jelly(press: PressState, give: Give): Modifier = graphicsLayer {
    val depth = press.depth * give.depth
    val pullX = press.stretchX
    val pullY = press.stretchY
    if (depth == 0f && pullX == 0f && pullY == 0f) return@graphicsLayer
    val reach = max(size.width, size.height).coerceAtLeast(1f)
    val alongX = abs(pullX) / reach
    val alongY = abs(pullY) / reach
    translationX = pullX
    translationY = pullY
    scaleX = 1f - SQUASH_X * depth + alongX * STRETCH - alongY * STRETCH / 2f
    scaleY = 1f - SQUASH_Y * depth + alongY * STRETCH - alongX * STRETCH / 2f
    val lean = LEAN_DEGREES * depth.coerceAtLeast(0f)
    rotationY = (press.x / size.width.coerceAtLeast(1f) - 0.5f).coerceIn(-0.5f, 0.5f) * lean
    rotationX = -(press.y / size.height.coerceAtLeast(1f) - 0.5f).coerceIn(-0.5f, 0.5f) * lean
    cameraDistance = CAMERA * density
}

/** Tracks one finger from down to up on the initial pass. Returns true when it was a clean tap. */
private suspend fun AwaitPointerEventScope.followFinger(press: PressState?, give: Give): Boolean {
    var down: PointerInputChange? = null
    while (down == null) {
        down = awaitPointerEvent(PointerEventPass.Initial).changes.firstOrNull { it.changedToDownIgnoreConsumed() }
    }
    val start = down.position
    val reach = REACH.toPx() * give.stretch
    press?.down(start)
    var tapped = false
    try {
        while (true) {
            val event = awaitPointerEvent(PointerEventPass.Final)
            val change = event.changes.firstOrNull { it.id == down.id } ?: break
            if (change.changedToUpIgnoreConsumed()) {
                val moved = (change.position - start).getDistance()
                tapped = moved <= viewConfiguration.touchSlop && isInside(change.position)
                break
            }
            // A parent that scrolls consumes the move: let go at once so lists never drag their rows out of shape.
            if (!change.pressed || (change.isConsumed && change.position != change.previousPosition)) break
            press?.drag(change.position, start, reach)
        }
    } finally {
        press?.release()
    }
    return tapped
}

private fun AwaitPointerEventScope.isInside(at: Offset): Boolean = at.x >= 0f && at.y >= 0f && at.x <= size.width && at.y <= size.height

private const val SQUASH_X = 0.045f
private const val SQUASH_Y = 0.105f
private const val STRETCH = 0.9f
private const val LEAN_DEGREES = 22f
private const val CAMERA = 14f
private val REACH = androidx.compose.ui.unit.Dp(26f)
