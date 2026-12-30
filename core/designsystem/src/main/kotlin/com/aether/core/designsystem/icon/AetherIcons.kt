package com.aether.core.designsystem.icon

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import java.util.concurrent.ConcurrentHashMap

/** Optical sizes. Compact keeps the same visual stroke weight by thickening strokes in grid units. */
enum class AetherIconSize(val size: Dp, val strokeWidth: Float) {
    Regular(24.dp, 1.75f),
    Compact(20.dp, 1.92f),
}

/**
 * Builds and caches [ImageVector]s for [AetherIcon]. Icons are stroke-only and tinted by `Icon(tint = …)`, so a
 * single vector serves every theme.
 */
object AetherIcons {
    const val VIEWPORT = 24f
    /** Icons that point along the reading direction and turn around in right-to-left layouts. */
    private val DIRECTIONAL = setOf(AetherIcon.Back, AetherIcon.Next, AetherIcon.Send, AetherIcon.Exit, AetherIcon.List)
    private val cache = ConcurrentHashMap<Pair<AetherIcon, AetherIconSize>, ImageVector>()

    fun vector(icon: AetherIcon, size: AetherIconSize = AetherIconSize.Regular): ImageVector =
        cache.getOrPut(icon to size) { build(icon, size) }

    private fun build(icon: AetherIcon, size: AetherIconSize): ImageVector {
        val builder = ImageVector.Builder(
            name = "Aether.${icon.name}.${size.name}",
            defaultWidth = size.size,
            defaultHeight = size.size,
            viewportWidth = VIEWPORT,
            viewportHeight = VIEWPORT,
            autoMirror = icon in DIRECTIONAL,
        )
        icon.paths.forEach { data ->
            builder.addPath(
                pathData = addPathNodes(data),
                fill = null,
                stroke = SolidColor(Color.Black),
                strokeLineWidth = size.strokeWidth,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            )
        }
        return builder.build()
    }

    val TickQueued get() = vector(AetherIcon.TickQueued, AetherIconSize.Compact)
    val TickSent get() = vector(AetherIcon.TickSent, AetherIconSize.Compact)
    val TickDelivered get() = vector(AetherIcon.TickDelivered, AetherIconSize.Compact)
    val TickRead get() = vector(AetherIcon.TickRead, AetherIconSize.Compact)
    val LockShield get() = vector(AetherIcon.LockShield)
    val Network2G get() = vector(AetherIcon.Network2G)
    val Network3G get() = vector(AetherIcon.Network3G)
    val Network4G get() = vector(AetherIcon.Network4G)
    val Wifi get() = vector(AetherIcon.Wifi)
    val CallAccept get() = vector(AetherIcon.CallAccept)
    val CallDecline get() = vector(AetherIcon.CallDecline)
    val Mic get() = vector(AetherIcon.Mic)
    val MicOff get() = vector(AetherIcon.MicOff)
    val Speaker get() = vector(AetherIcon.Speaker)
    val VideoOn get() = vector(AetherIcon.VideoOn)
    val VideoOff get() = vector(AetherIcon.VideoOff)
    val FlipCamera get() = vector(AetherIcon.FlipCamera)
    val ScreenShare get() = vector(AetherIcon.ScreenShare)
    val Crop get() = vector(AetherIcon.Crop)
    val Rotate get() = vector(AetherIcon.Rotate)
    val Draw get() = vector(AetherIcon.Draw)
    val Text get() = vector(AetherIcon.Text)
    val Sticker get() = vector(AetherIcon.Sticker)
    val Filter get() = vector(AetherIcon.Filter)
    val Adjust get() = vector(AetherIcon.Adjust)
    val Undo get() = vector(AetherIcon.Undo)
}

/** The drawable of this icon at its regular optical size. */
val AetherIcon.image: ImageVector get() = AetherIcons.vector(this)
