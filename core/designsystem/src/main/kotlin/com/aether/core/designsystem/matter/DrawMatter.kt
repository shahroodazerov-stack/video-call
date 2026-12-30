package com.aether.core.designsystem.matter

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.DrawScope

/** Draws a solid body inside a larger drawing, such as the part of a poll bar that is filled. */
fun DrawScope.drawMatter(
    matter: Matter,
    shape: MatterShape,
    light: StudioLight,
    topLeft: Offset,
    size: Size,
    press: Dent = Dent.None,
) {
    if (size.width <= 0f || size.height <= 0f) return
    with(MatterRenderer) { body(matter, shape, light, topLeft, size, press) }
}
