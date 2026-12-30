package com.aether.core.designsystem.bubble

import androidx.compose.runtime.Immutable
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.matter.MatterShape
import kotlin.math.abs
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.toImmutableList

/** Where a bubble sits inside a visual cluster of consecutive messages from one sender. */
enum class ClusterPosition {
    Single,
    Top,
    Middle,
    Bottom,
    ;

    /** Only the final bubble of a cluster sheds the two drops that point at its sender. */
    val hasTail: Boolean get() = this == Single || this == Bottom

    val joinsPrevious: Boolean get() = this == Middle || this == Bottom
    val joinsNext: Boolean get() = this == Top || this == Middle
}

/** Minimal message facts needed for clustering, in chronological order. */
@Immutable
data class ClusterInput(
    val senderId: String,
    val timestampMillis: Long,
    /** Forces a new cluster (day separator, unread divider, system event in between). */
    val breakBefore: Boolean = false,
)

/**
 * Spatial bubble grouping (master prompt §3): consecutive messages from the same sender sent within 90 seconds of
 * the previous one merge into a cluster.
 */
object BubbleClusterer {
    const val WINDOW_MILLIS: Long = 90_000L

    fun joins(previous: ClusterInput, current: ClusterInput, windowMillis: Long = WINDOW_MILLIS): Boolean =
        !current.breakBefore &&
            previous.senderId == current.senderId &&
            abs(current.timestampMillis - previous.timestampMillis) <= windowMillis

    fun cluster(messages: List<ClusterInput>, windowMillis: Long = WINDOW_MILLIS): ImmutableList<ClusterPosition> =
        messages.indices.map { i ->
            val prev = i > 0 && joins(messages[i - 1], messages[i], windowMillis)
            val next = i < messages.lastIndex && joins(messages[i], messages[i + 1], windowMillis)
            when {
                prev && next -> ClusterPosition.Middle
                prev -> ClusterPosition.Bottom
                next -> ClusterPosition.Top
                else -> ClusterPosition.Single
            }
        }.toImmutableList()
}

/** Geometry of chat bubbles; [outerRadius] is user-adjustable. */
@Immutable
data class BubbleGeometry(
    val outerRadius: Dp = 24.dp,
    val innerRadius: Dp = 9.dp,
    val clusterSpacing: Dp = 3.dp,
    val groupSpacing: Dp = 14.dp,
    /** How far the skin curves inwards before the pillow turns flat. */
    val swell: Dp = 15.dp,
) {
    fun spacingAbove(position: ClusterPosition): Dp = if (position.joinsPrevious) clusterSpacing else groupSpacing

    /**
     * Sender-side corners tighten to [innerRadius] where a bubble touches its neighbour in the cluster. Outgoing
     * bubbles sit on the end side; the shape mirrors itself in right-to-left layouts.
     */
    fun shape(position: ClusterPosition, isOutgoing: Boolean): MatterShape {
        val inner = minOf(innerRadius, outerRadius)
        val top = if (position.joinsPrevious) inner else outerRadius
        val bottom = if (position.joinsNext) inner else outerRadius
        return if (isOutgoing) {
            MatterShape(topStart = outerRadius, topEnd = top, bottomEnd = bottom, bottomStart = outerRadius, edge = swell)
        } else {
            MatterShape(topStart = top, topEnd = outerRadius, bottomEnd = outerRadius, bottomStart = bottom, edge = swell)
        }
    }
}
