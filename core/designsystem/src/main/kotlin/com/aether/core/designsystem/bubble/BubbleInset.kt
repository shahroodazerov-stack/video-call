package com.aether.core.designsystem.bubble

import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.matter.Matter
import com.aether.core.designsystem.matter.MatterShape
import com.aether.core.designsystem.matter.matter

/**
 * A dent in the pillow of a message for things that lie in it: a quote, a link, a contact. It takes its tone from the
 * ink of the bubble, so it works on pearl, lacquer and smoke alike.
 */
fun Modifier.bubbleInset(ink: BubbleInk, shape: MatterShape = InsetShape): Modifier = composed {
    val dent = remember(ink) { Matter(ink.primary.copy(alpha = TINT), gloss = 0.4f, hollow = true) }
    matter(dent, shape).clip(shape)
}

private val InsetShape = MatterShape(17.dp, edge = 9.dp)
private const val TINT = 0.09f
