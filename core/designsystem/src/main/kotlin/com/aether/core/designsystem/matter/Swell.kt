package com.aether.core.designsystem.matter

import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.theme.AetherTheme

/**
 * A list row that is flat until it is touched: under the finger a pillow swells up out of the page and sinks back
 * when it is let go. Give the same [press] to [squish]. With [raised] the pillow stays, for a selected row.
 */
fun Modifier.swell(
    press: PressState,
    raised: Boolean = false,
    matter: Matter? = null,
    shape: MatterShape = RowShape,
    inset: Dp = 6.dp,
): Modifier = composed {
    val light = rememberStudioLight()
    val skin = matter ?: AetherTheme.matter.tray
    val layer = remember { Paint() }
    drawBehind {
        val strength = if (raised) 1f else press.depth.coerceIn(0f, 1f)
        if (strength <= FAINTEST) return@drawBehind
        val grow = inset.toPx() + (1f - strength) * START.toPx()
        val extent = Size(size.width - grow * 2f, size.height - (1f - strength) * START.toPx())
        if (extent.width <= 0f || extent.height <= 0f) return@drawBehind
        val topLeft = Offset(grow, (size.height - extent.height) / 2f)
        if (strength >= 1f) {
            with(MatterRenderer) { body(skin, shape, light, topLeft, extent, press) }
        } else {
            layer.alpha = strength
            drawIntoCanvas { canvas ->
                canvas.saveLayer(Rect(topLeft, extent), layer)
                with(MatterRenderer) { body(skin, shape, light, topLeft, extent, press) }
                canvas.restore()
            }
        }
    }
}

private val RowShape = MatterShape(26.dp, edge = 14.dp)
private val START = 16.dp
private const val FAINTEST = 0.02f
