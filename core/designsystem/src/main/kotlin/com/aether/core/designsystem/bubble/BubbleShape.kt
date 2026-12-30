package com.aether.core.designsystem.bubble

import androidx.compose.runtime.Immutable
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Matrix
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathOperation
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp

/** Pure geometry math for adaptive crystal-chamfered to pillow-rounded bubble silhouettes. */
object BubbleShapeMath {
    /** Corner radii at or below this threshold render with full hand-cut crystal chamfers. */
    const val FULL_CHAMFER_RADIUS_DP = 8f

    /** Corner radii at or above this threshold render as smooth optical-crystal pillows. */
    const val FULL_ROUND_RADIUS_DP = 22f

    private const val CIRCLE_KAPPA = 0.55228475f
    private const val CHAMFER_HANDLE_RATIO = 0.08f

    /**
     * Smoothly tapers from `1f` at `<= 8dp` (crisp hand-cut crystal chamfer) to `0f` at `>= 22dp` (lush rounded
     * optical pillow) using a cubic Hermite curve.
     */
    fun chamferFactor(radiusDp: Float): Float {
        if (radiusDp.isNaN()) return 0f
        if (radiusDp <= FULL_CHAMFER_RADIUS_DP) return 1f
        if (radiusDp >= FULL_ROUND_RADIUS_DP) return 0f
        val t = (radiusDp - FULL_CHAMFER_RADIUS_DP) / (FULL_ROUND_RADIUS_DP - FULL_CHAMFER_RADIUS_DP)
        val smooth = t * t * (3f - 2f * t)
        return (1f - smooth).coerceIn(0f, 1f)
    }

    /**
     * Cubic Bézier handle ratio for a corner blended between a true circular arc (`chamfer = 0f`) and a crisp
     * hand-cut 45° crystal facet (`chamfer = 1f`).
     */
    fun cornerHandleRatio(chamfer: Float): Float {
        val clamped = if (chamfer.isNaN()) 0f else chamfer.coerceIn(0f, 1f)
        return CIRCLE_KAPPA * (1f - clamped) + CHAMFER_HANDLE_RATIO * clamped
    }

    /** Uniform scale factor in `[0f, 1f]` preventing adjacent corners from overlapping on compact bubbles. */
    fun radiusScaleFactor(width: Float, height: Float, topLeft: Float, topRight: Float, bottomRight: Float, bottomLeft: Float): Float {
        if (width <= 0f || height <= 0f) return 0f
        var scale = 1f
        val topSum = topLeft + topRight
        val bottomSum = bottomLeft + bottomRight
        val leftSum = topLeft + bottomLeft
        val rightSum = topRight + bottomRight
        if (topSum > width) scale = minOf(scale, width / topSum)
        if (bottomSum > width) scale = minOf(scale, width / bottomSum)
        if (leftSum > height) scale = minOf(scale, height / leftSum)
        if (rightSum > height) scale = minOf(scale, height / rightSum)
        return scale.coerceIn(0f, 1f)
    }
}

/**
 * Cluster-aware bubble outline with adaptive crystal-chamfered to pillow-rounded corners and an organic cubic-Bézier
 * tail. The shape's bounds include a [BubbleGeometry.tailWidth] gutter on the sender side; the body is inset from it
 * and the tail sweeps out into the gutter.
 */
@Immutable
class BubbleShape(
    private val position: ClusterPosition,
    private val isOutgoing: Boolean,
    private val geometry: BubbleGeometry,
    private val showTail: Boolean = position.hasTail,
) : Shape {

    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline = with(density) {
        val rtl = layoutDirection == LayoutDirection.Rtl
        val senderOnRight = isOutgoing != rtl
        val corners = BubbleCorners.resolve(position, isOutgoing, rtl, geometry)
        val gutter = geometry.tailWidth.toPx()
        val left = if (senderOnRight) 0f else gutter
        val right = if (senderOnRight) size.width - gutter else size.width
        val chamfer = BubbleShapeMath.chamferFactor(geometry.outerRadius.value)
        val body = buildBodyPath(
            left = left,
            right = right,
            height = size.height,
            tlPx = corners.topLeft.toPx(),
            trPx = corners.topRight.toPx(),
            brPx = corners.bottomRight.toPx(),
            blPx = corners.bottomLeft.toPx(),
            chamfer = chamfer,
        )
        if (!showTail) return Outline.Generic(body)
        val tail = tailPath(size, gutter, geometry.tailHeight.toPx().coerceAtMost(size.height))
        if (!senderOnRight) {
            tail.transform(Matrix().apply { translate(size.width, 0f); scale(-1f, 1f) })
        }
        Outline.Generic(Path.combine(PathOperation.Union, body, tail))
    }

    private fun buildBodyPath(
        left: Float,
        right: Float,
        height: Float,
        tlPx: Float,
        trPx: Float,
        brPx: Float,
        blPx: Float,
        chamfer: Float,
    ): Path {
        val bodyWidth = (right - left).coerceAtLeast(0f)
        if (chamfer <= CHAMFER_EPSILON || bodyWidth <= 0f || height <= 0f) {
            return Path().apply {
                addRoundRect(
                    RoundRect(
                        left = left,
                        top = 0f,
                        right = right,
                        bottom = height,
                        topLeftCornerRadius = CornerRadius(tlPx),
                        topRightCornerRadius = CornerRadius(trPx),
                        bottomRightCornerRadius = CornerRadius(brPx),
                        bottomLeftCornerRadius = CornerRadius(blPx),
                    ),
                )
            }
        }
        val scale = BubbleShapeMath.radiusScaleFactor(bodyWidth, height, tlPx, trPx, brPx, blPx)
        val tl = tlPx * scale
        val tr = trPx * scale
        val br = brPx * scale
        val bl = blPx * scale
        val invHandle = 1f - BubbleShapeMath.cornerHandleRatio(chamfer)
        return Path().apply {
            moveTo(left + tl, 0f)
            lineTo(right - tr, 0f)
            if (tr > 0f) cubicTo(right - tr * invHandle, 0f, right, tr * invHandle, right, tr)
            lineTo(right, height - br)
            if (br > 0f) cubicTo(right, height - br * invHandle, right - br * invHandle, height, right - br, height)
            lineTo(left + bl, height)
            if (bl > 0f) cubicTo(left + bl * invHandle, height, left, height - bl * invHandle, left, height - bl)
            lineTo(left, tl)
            if (tl > 0f) cubicTo(left, tl * invHandle, left + tl * invHandle, 0f, left + tl, 0f)
            close()
        }
    }

    /** Tail for a sender on the right; mirrored for the left. */
    private fun Density.tailPath(size: Size, gutter: Float, tailHeight: Float): Path {
        val w = size.width
        val h = size.height
        val bodyRight = w - gutter
        val bodyOverlap = tailHeight * TAIL_BODY_OVERLAP
        return Path().apply {
            moveTo(bodyRight, h - tailHeight)
            // Outer flank: hugs the body, then flares out to the tip.
            cubicTo(bodyRight, h - tailHeight * 0.32f, bodyRight + gutter * 0.42f, h - 1.dp.toPx(), w, h)
            // Underside: sweeps back under the body for an organic, ink-drop finish.
            cubicTo(w - gutter * 1.25f, h, bodyRight - 2.dp.toPx(), h, bodyRight - bodyOverlap, h)
            lineTo(bodyRight - bodyOverlap, h - tailHeight)
            close()
        }
    }

    override fun equals(other: Any?): Boolean = other is BubbleShape &&
        other.position == position && other.isOutgoing == isOutgoing && other.geometry == geometry && other.showTail == showTail

    override fun hashCode(): Int {
        var result = position.hashCode()
        result = 31 * result + isOutgoing.hashCode()
        result = 31 * result + geometry.hashCode()
        return 31 * result + showTail.hashCode()
    }

    private companion object {
        const val TAIL_BODY_OVERLAP = 0.75f
        const val CHAMFER_EPSILON = 0.001f
    }
}
