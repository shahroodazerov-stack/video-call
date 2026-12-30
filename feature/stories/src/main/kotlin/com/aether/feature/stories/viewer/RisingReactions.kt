package com.aether.feature.stories.viewer

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aether.core.designsystem.matter.rememberFragileBubble
import com.aether.core.designsystem.matter.soapBubble
import kotlin.math.PI
import kotlin.math.sin
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.delay

/** The bubbles a reaction lets go of: they carry the emoji up the picture, swaying, and burst at the top. */
@Stable
internal class RisingReactions {
    var rising: ImmutableList<Reaction> by mutableStateOf(persistentListOf())
        private set
    private var last = 0L

    /** Lets go of one large bubble and two small ones. */
    fun letGo(emoji: String) {
        val fresh = Trail.map { Reaction(++last, emoji, it) }
        rising = (rising.takeLast(MAX_RISING - fresh.size) + fresh).toImmutableList()
    }

    fun gone(id: Long) {
        rising = rising.filterNot { it.id == id }.toImmutableList()
    }

    @Immutable
    data class Reaction(val id: Long, val emoji: String, val flight: Flight)

    @Immutable
    data class Flight(val size: Dp, val aside: Dp, val rise: Float, val waitMillis: Long, val sway: Float)

    private companion object {
        const val MAX_RISING = 9
        val Trail = listOf(
            Flight(size = 84.dp, aside = (-72).dp, rise = 0.62f, waitMillis = 0, sway = 1f),
            Flight(size = 48.dp, aside = (-28).dp, rise = 0.48f, waitMillis = 140, sway = -1.3f),
            Flight(size = 34.dp, aside = (-124).dp, rise = 0.40f, waitMillis = 260, sway = 1.6f),
        )
    }
}

@Composable
internal fun BoxScope.RisingReactionLayer(state: RisingReactions) {
    Box(Modifier.matchParentSize().navigationBarsPadding().clearAndSetSemantics { }) {
        state.rising.forEach { reaction ->
            key(reaction.id) { RisingBubble(reaction, Modifier.align(Alignment.BottomEnd)) { state.gone(reaction.id) } }
        }
    }
}

@Composable
private fun RisingBubble(reaction: RisingReactions.Reaction, modifier: Modifier, onGone: () -> Unit) {
    val flight = reaction.flight
    val height = remember { Animatable(0f) }
    val bubble = rememberFragileBubble()
    LaunchedEffect(reaction.id) {
        delay(flight.waitMillis)
        height.animateTo(1f, tween(RISE_MILLIS, easing = LinearOutSlowInEasing))
        bubble.burst()
        onGone()
    }
    Box(
        modifier
            .graphicsLayer {
                val risen = height.value
                val blown = (risen * BLOW_SPEED).coerceAtMost(1f)
                translationX = flight.aside.toPx() + sin(risen * 2f * PI.toFloat() * flight.sway) * SWAY.toPx()
                translationY = -START.toPx() - risen * flight.rise * RISE.toPx()
                scaleX = blown
                scaleY = blown
                alpha = if (risen > 0f) 1f else 0f
            }
            .size(flight.size)
            .soapBubble(flowing = true, seed = flight.sway, motion = bubble),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            reaction.emoji,
            fontSize = (flight.size.value * EMOJI_SHARE).sp,
            modifier = Modifier.graphicsLayer { alpha = 1f - bubble.pop },
        )
    }
}

private const val RISE_MILLIS = 1_500
private const val BLOW_SPEED = 5f
private const val EMOJI_SHARE = 0.44f
private val RISE = 700.dp
private val START = 76.dp
private val SWAY = 16.dp
