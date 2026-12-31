package com.aether.core.designsystem.physics

import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitTouchSlopOrCancellation
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.input.pointer.util.addPointerInputChange
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import com.aether.core.designsystem.haptics.HapticEvent
import com.aether.core.designsystem.matter.Give
import com.aether.core.designsystem.matter.PressState
import com.aether.core.designsystem.matter.rememberPress
import com.aether.core.designsystem.matter.rememberStudioLight
import com.aether.core.designsystem.matter.squish
import com.aether.core.designsystem.theme.AetherTheme
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.sqrt
import kotlinx.collections.immutable.ImmutableList
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch

/** One bubble of a [BubblePool]. [weight] in `[0, 1]` decides its size next to the others. */
@Immutable
data class PoolBubble(val id: String, val weight: Float)

/** Works out how large the bubbles of a pool are and where they like to float. */
object PoolLayout {
    private const val SMALLEST = 0.56f
    private const val FILL = 0.60f
    private const val TALLEST = 0.43f

    /** Radii that together cover a fixed share of the pool, so three people get big bubbles and twelve small ones. */
    fun radii(weights: List<Float>, width: Float, height: Float, smallest: Float): List<Float> {
        if (weights.isEmpty()) return emptyList()
        val shares = weights.map { SMALLEST + (1f - SMALLEST) * it.coerceIn(0f, 1f) }
        val unit = sqrt(FILL * width * height / (Math.PI.toFloat() * shares.sumOf { (it * it).toDouble() }.toFloat()))
        return shares.map { (it * unit).coerceIn(min(smallest, height * TALLEST), height * TALLEST * (0.62f + 0.38f * it)) }
    }

    /** Resting places along the pool from the leading edge, each as wide as its bubble. */
    fun homes(radii: List<Float>, width: Float, rtl: Boolean): List<Float> {
        val total = radii.sum().coerceAtLeast(1f)
        var passed = 0f
        return radii.map { radius ->
            val at = (passed + radius / 2f) / total * width
            passed += radius
            if (rtl) width - at else at
        }
    }
}

/** Lets a screen push the bubbles of its pool around. */
@Stable
class BubblePoolState {
    internal var world: BubbleWorld? = null
    internal val wake = Channel<Unit>(Channel.CONFLATED)

    /** Sends a gust through the pool, in pixels per second. */
    fun gust(velocityX: Float, velocityY: Float) {
        world?.gust(velocityX, velocityY)
        wake.trySend(Unit)
    }
}

@Composable
fun rememberBubblePoolState(): BubblePoolState = remember { BubblePoolState() }

/**
 * A strip of water with bubbles on it. They drift together, can be grabbed and thrown, bump into each other with a
 * small haptic tick and slosh when the phone tilts. A tap opens one. Vertical drags still scroll the page.
 *
 * With reduced motion or Eco mode the bubbles lie still where they would have come to rest.
 */
@Composable
fun BubblePool(
    bubbles: ImmutableList<PoolBubble>,
    onClick: (String) -> Unit,
    modifier: Modifier = Modifier,
    state: BubblePoolState = rememberBubblePoolState(),
    bubbleModifier: (id: String) -> Modifier = { Modifier },
    content: @Composable (id: String, diameter: Dp, press: PressState) -> Unit,
) {
    BoxWithConstraints(modifier) {
        val density = LocalDensity.current
        val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
        val moves = !AetherTheme.motion.reducedMotion && !AetherTheme.ecoMode
        val width = constraints.maxWidth.toFloat()
        val height = constraints.maxHeight.toFloat()
        val seats = remember { HashMap<String, Offset>() }
        val bodies = remember(bubbles, width, height, rtl) {
            val world = BubbleWorld(width, height, with(density) { GAP.toPx() })
            val radii = PoolLayout.radii(bubbles.map { it.weight }, width, height, with(density) { SMALLEST_RADIUS.toPx() })
            val homes = PoolLayout.homes(radii, width, rtl)
            val known = seats.isNotEmpty()
            val added = bubbles.mapIndexed { index, bubble ->
                val seat = seats[bubble.id]
                val body = world.add(radii[index], homes[index], seat?.y ?: (height * if (index % 2 == 0) UPPER else LOWER))
                if (seat != null) body.x = seat.x
                bubble.id to body
            }
            if (!known || !moves) world.settle()
            state.world = world
            seats.clear()
            added.toMap()
        }
        var frame by remember { mutableIntStateOf(0) }
        if (moves) Motion(state, onFrame = { frame++ })
        Box(
            Modifier
                .fillMaxSize()
                .then(if (moves) Modifier.pointerInput(bodies) { throwBubbles(state, bodies.values) } else Modifier),
        ) {
            bubbles.forEachIndexed { index, bubble ->
                val body = bodies.getValue(bubble.id)
                key(bubble.id) {
                    val press = rememberPress()
                    val diameter = with(density) { (body.radius * 2f).toDp() }
                    Box(
                        modifier = Modifier
                            // The first bubble floats on top, so nothing rolls over what it carries.
                            .zIndex((bubbles.size - index).toFloat())
                            .size(diameter)
                            .graphicsLayer {
                                @Suppress("UNUSED_EXPRESSION")
                                frame
                                seats[bubble.id] = Offset(body.x, body.y)
                                translationX = if (rtl) body.x + body.radius - width else body.x - body.radius
                                translationY = body.y - body.radius
                                val squash = body.bump * SQUASH
                                scaleX = 1f - squash * abs(body.bumpX) + squash * abs(body.bumpY) * 0.6f
                                scaleY = 1f - squash * abs(body.bumpY) + squash * abs(body.bumpX) * 0.6f
                            }
                            .squish(press, give = Give(depth = 1f, stretch = 0f))
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                                role = Role.Button,
                            ) { onClick(bubble.id) }
                            .then(bubbleModifier(bubble.id)),
                        contentAlignment = Alignment.Center,
                    ) { content(bubble.id, diameter, press) }
                }
            }
        }
    }
}

/** Runs the simulation while something moves and sleeps otherwise. */
@Composable
private fun Motion(state: BubblePoolState, onFrame: () -> Unit) {
    val light = rememberStudioLight()
    val haptics by rememberUpdatedState(AetherTheme.haptics)
    val currentOnFrame by rememberUpdatedState(onFrame)
    LaunchedEffect(state, light) {
        launch { snapshotFlow { light.tiltX to light.tiltY }.collect { state.wake.trySend(Unit) } }
        var lastTick = 0L
        while (true) {
            state.wake.receive()
            var last = 0L
            while (true) {
                val now = withFrameNanos { it }
                val world = state.world ?: break
                world.onBump = { strength ->
                    if (strength > FELT && now - lastTick > TICK_GAP_NANOS) {
                        lastTick = now
                        haptics.perform(HapticEvent.BubbleBump)
                    }
                }
                if (last != 0L) world.advance((now - last) / NANOS, light.tiltX, light.tiltY)
                last = now
                currentOnFrame()
                if (world.isStill()) break
            }
        }
    }
}

private suspend fun PointerInputScope.throwBubbles(state: BubblePoolState, bodies: Collection<BubbleBody>) = awaitEachGesture {
    val down = awaitFirstDown(requireUnconsumed = false)
    val at = down.position
    val body = bodies.firstOrNull {
        val dx = at.x - it.x
        val dy = at.y - it.y
        dx * dx + dy * dy <= it.radius * it.radius
    } ?: return@awaitEachGesture
    // Mostly vertical movement belongs to the page.
    val start = awaitTouchSlopOrCancellation(down.id) { change, over ->
        if (abs(over.x) > abs(over.y) * SIDEWAYS) change.consume()
    } ?: return@awaitEachGesture
    val world = state.world ?: return@awaitEachGesture
    val offset = Offset(body.x - at.x, body.y - at.y)
    val tracker = VelocityTracker()
    world.grab(body)
    world.pull(body, start.position.x + offset.x, start.position.y + offset.y)
    state.wake.trySend(Unit)
    try {
        drag(start.id) { change ->
            tracker.addPointerInputChange(change)
            world.pull(body, change.position.x + offset.x, change.position.y + offset.y)
            state.wake.trySend(Unit)
            change.consume()
        }
    } finally {
        val velocity = tracker.calculateVelocity()
        world.letGo(body, velocity.x, velocity.y)
        state.wake.trySend(Unit)
    }
}

private val GAP = 3.dp
private val SMALLEST_RADIUS = 23.dp
private const val UPPER = 0.36f
private const val LOWER = 0.66f
private const val SQUASH = 0.2f
private const val SIDEWAYS = 0.6f
private const val NANOS = 1_000_000_000f
private const val TICK_GAP_NANOS = 55_000_000L
private const val FELT = 0.05f
