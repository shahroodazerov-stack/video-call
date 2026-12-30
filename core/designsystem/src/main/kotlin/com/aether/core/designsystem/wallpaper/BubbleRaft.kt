package com.aether.core.designsystem.wallpaper

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.haptics.HapticEvent
import com.aether.core.designsystem.matter.Matter
import com.aether.core.designsystem.matter.MatterRenderer
import com.aether.core.designsystem.matter.MatterShape
import com.aether.core.designsystem.matter.rememberStudioLight
import com.aether.core.designsystem.theme.AetherTheme
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Geometry of a close-packed raft: rows sit half a bubble apart, as bubbles do when they float together. */
internal object RaftLattice {
    private const val ROW_PITCH = 0.8660254f

    data class Cell(val row: Int, val column: Int)

    fun center(cell: Cell, pitch: Float): Offset {
        val shift = if (cell.row % 2 == 0) 0f else pitch / 2f
        return Offset(cell.column * pitch + shift, cell.row * pitch * ROW_PITCH)
    }

    fun rows(height: Float, pitch: Float): Int = (height / (pitch * ROW_PITCH)).toInt() + 2

    fun columns(width: Float, pitch: Float): Int = (width / pitch).toInt() + 2

    /** The bubble under [at], or null between bubbles. */
    fun cellAt(at: Offset, pitch: Float): Cell? {
        val guess = (at.y / (pitch * ROW_PITCH)).roundToInt()
        return (guess - 1..guess + 1).filter { it >= 0 }
            .map { row ->
                val shift = if (row % 2 == 0) 0f else pitch / 2f
                Cell(row, floor((at.x - shift) / pitch + 0.5f).toInt())
            }
            .minByOrNull { distance(center(it, pitch), at) }
            ?.takeIf { distance(center(it, pitch), at) <= pitch / 2f }
    }

    private fun distance(a: Offset, b: Offset): Float = sqrt((a.x - b.x) * (a.x - b.x) + (a.y - b.y) * (a.y - b.y))
}

/** Which bubbles of the raft are popped. A popped one fills with air again after a while. */
@Stable
class BubbleRaftState internal constructor(private val scope: CoroutineScope) {
    internal val dents = mutableStateMapOf<RaftLattice.Cell, Animatable<Float, *>>()
    internal var pitch = 0f
    internal var origin = Offset.Zero

    /** Pops the bubble under [at]; returns false when there is none or it is already flat. */
    fun pop(at: Offset): Boolean {
        val cell = if (pitch > 0f) RaftLattice.cellAt(at, pitch) else null
        if (cell == null || cell in dents) return false
        val dent = Animatable(0f)
        dents[cell] = dent
        scope.launch {
            dent.animateTo(1f, spring(dampingRatio = 0.5f, stiffness = 1_600f))
            delay(REFILL_MILLIS)
            dent.animateTo(0f, spring(dampingRatio = 0.6f, stiffness = 120f))
            dents.remove(cell)
        }
        return true
    }

    /** [pop] for a touch in window coordinates. */
    fun popInWindow(at: Offset): Boolean = pop(at - origin)

    private companion object {
        const val REFILL_MILLIS = 6_000L
    }
}

@Composable
fun rememberBubbleRaftState(): BubbleRaftState {
    val scope = rememberCoroutineScope()
    return remember(scope) { BubbleRaftState(scope) }
}

/** The haptic of one popped bubble. */
val RaftPopHaptic = HapticEvent.BubblePop

@Composable
internal fun BubbleRaft(state: BubbleRaftState, modifier: Modifier = Modifier) {
    val colors = AetherTheme.colors
    val light = rememberStudioLight()
    val skin = remember(colors) { Matter(colors.surface, nacre = 0.5f, gloss = 0.55f, thickness = colors.filmThickness) }
    val flat = remember(colors) { Matter(colors.well, hollow = true) }
    // Without a raft on screen there is nothing to pop.
    DisposableEffect(state) { onDispose { state.pitch = 0f } }
    Spacer(
        modifier.fillMaxSize().onGloballyPositioned { state.origin = it.positionInWindow() }.drawBehind {
            val pitch = PITCH.toPx()
            state.pitch = pitch
            val outline = MatterShape.Pixels()
            for (row in 0 until RaftLattice.rows(size.height, pitch)) {
                for (column in 0 until RaftLattice.columns(size.width, pitch)) {
                    val cell = RaftLattice.Cell(row, column)
                    val dent = state.dents[cell]?.value as? Float ?: 0f
                    val side = pitch * (FILL - SHRINK * dent)
                    val extent = Size(side, side)
                    val center = RaftLattice.center(cell, pitch)
                    MatterShape.Bead.resolve(extent, this, layoutDirection, outline)
                    with(MatterRenderer) {
                        pillow(
                            matter = if (dent > 0.5f) flat else skin,
                            outline = outline,
                            light = light,
                            topLeft = Offset(center.x - side / 2f, center.y - side / 2f),
                            extent = extent,
                        )
                    }
                }
            }
        },
    )
}

private val PITCH = 38.dp
private const val FILL = 0.94f
private const val SHRINK = 0.10f
