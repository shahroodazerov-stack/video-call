package com.aether.feature.stories.common

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import com.aether.core.designsystem.matter.rememberStudioLight
import com.aether.core.designsystem.matter.soapBubble
import com.aether.core.designsystem.theme.AetherFonts
import kotlin.math.sin
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf

/** The voice of a card: a plain, a light, a firm and a poster one. */
fun StoryFont.textStyle(size: Int): TextStyle = when (this) {
    StoryFont.Modern -> TextStyle(fontFamily = AetherFonts.Vazirmatn, fontWeight = FontWeight.SemiBold, lineHeight = 1.5.em)
    StoryFont.Serif -> TextStyle(fontFamily = AetherFonts.Vazirmatn, fontWeight = FontWeight.Normal, lineHeight = 1.6.em)
    StoryFont.Mono -> TextStyle(fontFamily = AetherFonts.Vazirmatn, fontWeight = FontWeight.Bold, lineHeight = 1.45.em)
    StoryFont.Bold -> TextStyle(fontFamily = AetherFonts.Lalezar, lineHeight = 1.3.em)
}.copy(fontSize = size.sp, textAlign = TextAlign.Center, color = CardInk)

/** A few words are set as large as a poster; a paragraph stays a readable paragraph. */
internal fun StoryFont.fittedStyle(text: String): TextStyle {
    val length = text.trim().length
    val size = SizeSteps.first { length <= it.upTo }.size
    return textStyle(if (this == StoryFont.Bold) size + POSTER_EXTRA else size)
}

/** The field of colour behind a text card, and the bubbles that wander up through it. */
@Composable
internal fun StoryBackdrop(colors: ImmutableList<Color>, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    BoxWithConstraints(
        modifier.fillMaxSize().drawWithCache {
            val stops = if (colors.size >= 2) colors else persistentListOf(Color.Black, Color.Black)
            // Lit from above, darker towards the floor: a painted studio wall.
            val wall = Brush.radialGradient(
                colors = stops.reversed(),
                center = Offset(size.width * LAMP_X, size.height * LAMP_Y),
                radius = (size.height * LAMP_REACH).coerceAtLeast(1f),
            )
            onDrawBehind { drawRect(wall) }
        },
    ) {
        Wanderers.forEach { WanderingBubble(it, maxWidth, maxHeight) }
        content()
    }
}

@Composable
private fun WanderingBubble(wanderer: Wanderer, width: Dp, height: Dp) {
    val light = rememberStudioLight()
    Box(
        Modifier
            .offset(x = width * wanderer.x - wanderer.size / 2)
            .graphicsLayer {
                val track = height.toPx() + 2 * wanderer.size.toPx()
                val risen = (wanderer.y + 1f - light.time * wanderer.speed % 1f) % 1f
                translationY = risen * track - wanderer.size.toPx()
                translationX = sin(light.time * SWAY_SPEED + wanderer.seed) * SWAY.toPx()
            }
            .size(wanderer.size)
            .soapBubble(flowing = true, seed = wanderer.seed),
    )
}

/** Words on a field of colour, the same in the studio and in the viewer. */
@Composable
fun StoryTextCard(text: String, style: StoryCardStyle, modifier: Modifier = Modifier) {
    StoryBackdrop(style.gradient, modifier) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text(text, Modifier.padding(horizontal = CARD_MARGIN), style = style.font.fittedStyle(text))
        }
    }
}

@Immutable
private data class Wanderer(val x: Float, val y: Float, val size: Dp, val speed: Float, val seed: Float)

private data class SizeStep(val upTo: Int, val size: Int)

private val Wanderers = persistentListOf(
    Wanderer(x = 0.86f, y = 0.28f, size = 148.dp, speed = 0.018f, seed = 1.3f),
    Wanderer(x = 0.08f, y = 0.66f, size = 96.dp, speed = 0.024f, seed = 3.8f),
    Wanderer(x = 0.78f, y = 0.69f, size = 44.dp, speed = 0.040f, seed = 6.1f),
    Wanderer(x = 0.22f, y = 0.22f, size = 30.dp, speed = 0.048f, seed = 8.4f),
)
private val SizeSteps = listOf(SizeStep(14, 52), SizeStep(36, 40), SizeStep(110, 30), SizeStep(Int.MAX_VALUE, 22))
internal val CardInk = Color(0xFFFFFDF8)
internal val CARD_MARGIN = 36.dp
private val SWAY = 12.dp
private const val SWAY_SPEED = 0.4f
private const val POSTER_EXTRA = 10
private const val LAMP_X = 0.42f
private const val LAMP_Y = 0.12f
private const val LAMP_REACH = 1.05f
