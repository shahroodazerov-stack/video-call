package com.aether.core.designsystem.controls

import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.matter.rememberFragileBubble
import com.aether.core.designsystem.matter.rememberStudioLight
import com.aether.core.designsystem.matter.soapBubble
import kotlin.math.cos
import kotlin.math.sin
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Where a small bubble floats around a big one: its bearing in degrees, distance in big radii, and its own size. */
@Immutable
data class Satellite(val bearing: Float, val distance: Float, val size: Dp)

/**
 * The small bubbles that come off a big one. They drift, and each can be popped; a new one is blown a moment later.
 * Purely something to play with, so TalkBack does not hear about them.
 *
 * @param around diameter of the big bubble in the middle of this box
 */
@Composable
fun BoxScope.BubbleSatellites(
    around: Dp,
    modifier: Modifier = Modifier,
    satellites: ImmutableList<Satellite> = DefaultSatellites,
) {
    satellites.forEachIndexed { index, satellite ->
        val radians = Math.toRadians(satellite.bearing.toDouble())
        val reach = around / 2 * satellite.distance
        SatelliteBubble(
            index,
            satellite.size,
            modifier.align(Alignment.Center).offset(x = reach * cos(radians).toFloat(), y = reach * sin(radians).toFloat()),
        )
    }
}

@Composable
private fun SatelliteBubble(index: Int, size: Dp, modifier: Modifier) {
    val bubble = rememberFragileBubble()
    val light = rememberStudioLight()
    val scope = rememberCoroutineScope()
    val drift = remember(index) { DRIFT_SPEED * (1f + index * 0.23f) }
    Box(
        modifier
            .size(size.coerceAtLeast(TOUCH))
            .graphicsLayer {
                translationX = sin(light.time * drift + index * 2.1f) * DRIFT.toPx()
                translationY = cos(light.time * drift * 0.8f + index * 1.3f) * DRIFT.toPx()
                scaleX = bubble.size
                scaleY = bubble.size
            }
            .pointerInput(bubble) {
                detectTapGestures {
                    if (bubble.pop > 0f) return@detectTapGestures
                    scope.launch {
                        bubble.burst()
                        delay(BLOW_AGAIN_MILLIS)
                        bubble.blow()
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Box(Modifier.size(size)) { Box(Modifier.matchParentSize().soapBubble(flowing = true, seed = index * 1.7f, motion = bubble)) }
    }
}

private val DefaultSatellites: ImmutableList<Satellite> = persistentListOf(
    Satellite(bearing = -132f, distance = 1.14f, size = 22.dp),
    Satellite(bearing = -48f, distance = 1.18f, size = 15.dp),
    Satellite(bearing = 38f, distance = 1.16f, size = 28.dp),
    Satellite(bearing = 126f, distance = 1.2f, size = 13.dp),
)
private val TOUCH = 40.dp
private val DRIFT = 5.dp
private const val DRIFT_SPEED = 0.55f
private const val BLOW_AGAIN_MILLIS = 1_600L
