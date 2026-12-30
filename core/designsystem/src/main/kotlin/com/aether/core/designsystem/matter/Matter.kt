package com.aether.core.designsystem.matter

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline as ShapeOutline
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.theme.AetherColorScheme
import kotlin.math.min

/**
 * What a surface is made of. The renderer lights it; nothing here describes a gradient or a glow.
 *
 * Two rules give shapes their meaning: things you press bulge out, things you fill in are [hollow].
 */
@Immutable
data class Matter(
    val albedo: Color,
    /** How much thin-film colour its skin carries, like mother-of-pearl: 0 is plain lacquer. */
    val nacre: Float = 0f,
    /** How sharply it mirrors the room. */
    val gloss: Float = 1f,
    /** Light travels through it and gathers on the far side, like a pomegranate seed. */
    val gel: Boolean = false,
    /** The surface sinks in instead of bulging out. */
    val hollow: Boolean = false,
    /** Film thickness in micrometres; it decides which colours of the interference series appear. */
    val thickness: Float = 0.42f,
)

/** The materials of one palette, by role. */
@Immutable
data class MatterSet(
    /** What you wrote, chose or switched on. */
    val mine: Matter,
    /** What others wrote. */
    val theirs: Matter,
    /** Quiet trays that group rows. */
    val tray: Matter,
    /** Round controls. */
    val control: Matter,
    /** Floating sheets, menus and docks. */
    val raised: Matter,
    /** Tinted glass for controls that float over photos and live video. */
    val glass: Matter,
    /** Text fields, tracks and meters. */
    val well: Matter,
    val danger: Matter,
    val accept: Matter,
    /** A control that cannot be used now. */
    val dormant: Matter,
) {
    companion object {
        fun of(colors: AetherColorScheme): MatterSet = MatterSet(
            mine = Matter(colors.outgoingBubble, nacre = 1f, gel = colors.outgoingGel, thickness = colors.filmThickness),
            theirs = Matter(colors.incomingBubble, nacre = 1f, thickness = colors.filmThickness),
            tray = Matter(colors.surface, nacre = 0.5f, gloss = 0.8f, thickness = colors.filmThickness),
            control = Matter(colors.control, nacre = 1f, thickness = colors.filmThickness),
            raised = Matter(colors.surfaceElevated, nacre = 0.6f, thickness = colors.filmThickness),
            glass = Matter(colors.surfaceGlass, nacre = 0.6f, thickness = colors.filmThickness),
            well = Matter(colors.well, hollow = true),
            danger = Matter(colors.danger, gel = true),
            accept = Matter(colors.accept, gel = true),
            dormant = Matter(colors.surface, gloss = 0.35f),
        )
    }
}

/**
 * The outline and swell of a pillow. [edge] is how far the curve reaches inwards before the top turns flat, so a
 * small edge gives a slab and an edge of half the height gives a bead. [power] rounds corners as a superellipse:
 * 2 is a circle, a little more is a pebble.
 */
@Immutable
data class MatterShape(
    val topStart: Dp,
    val topEnd: Dp,
    val bottomEnd: Dp,
    val bottomStart: Dp,
    val edge: Dp,
    val power: Float = PEBBLE,
) : Shape {
    constructor(radius: Dp, edge: Dp = radius, power: Float = PEBBLE) : this(radius, radius, radius, radius, edge, power)

    /** Resolves to pixels for [size]: radii in the order top left, top right, bottom right, bottom left. */
    internal fun resolve(size: Size, density: Density, direction: LayoutDirection, into: Pixels) = with(density) {
        val limit = min(size.width, size.height) / 2f
        val rtl = direction == LayoutDirection.Rtl
        into.radii[0] = min((if (rtl) topEnd else topStart).toPx(), limit)
        into.radii[1] = min((if (rtl) topStart else topEnd).toPx(), limit)
        into.radii[2] = min((if (rtl) bottomStart else bottomEnd).toPx(), limit)
        into.radii[3] = min((if (rtl) bottomEnd else bottomStart).toPx(), limit)
        into.edge = min(edge.toPx(), limit).coerceAtLeast(1f)
        into.power = power
    }

    /** The flat silhouette, for clipping content and focus outlines. */
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): ShapeOutline {
        val pixels = Pixels()
        resolve(size, density, layoutDirection, pixels)
        return ShapeOutline.Rounded(
            RoundRect(
                left = 0f,
                top = 0f,
                right = size.width,
                bottom = size.height,
                topLeftCornerRadius = CornerRadius(pixels.radii[0]),
                topRightCornerRadius = CornerRadius(pixels.radii[1]),
                bottomRightCornerRadius = CornerRadius(pixels.radii[2]),
                bottomLeftCornerRadius = CornerRadius(pixels.radii[3]),
            ),
        )
    }

    /** Pixel values of a [MatterShape]; reused between frames. */
    internal class Pixels {
        val radii = FloatArray(4)
        var edge = 1f
        var power = PEBBLE
    }

    companion object {
        /** Slightly squarer than a circle, like a stone worn by water. */
        const val PEBBLE = 2.35f
        const val CIRCLE = 2f

        /** Fully round ends whatever the size. */
        val Capsule = MatterShape(1000.dp)
        val Bead = MatterShape(1000.dp, power = CIRCLE)
        val Tray = MatterShape(28.dp, edge = 16.dp)
        val Sheet = MatterShape(36.dp, 36.dp, 0.dp, 0.dp, edge = 22.dp)
        val Field = MatterShape(1000.dp, edge = 16.dp)
    }
}

/**
 * Where a finger dents a surface and how deep: 1 is fully pressed, below 0 it springs outwards. Implementations keep
 * their values in snapshot state, so a surface redraws on its own when they move.
 */
@Stable
interface Dent {
    /** Touch point in pixels from the top left of the surface. */
    val x: Float
    val y: Float
    val depth: Float

    /** No finger. */
    object None : Dent {
        override val x = 0f
        override val y = 0f
        override val depth = 0f
    }
}
