package com.aether.core.designsystem.matter

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.aether.core.designsystem.haptics.AetherHaptics
import com.aether.core.designsystem.haptics.HapticEvent
import com.aether.core.designsystem.theme.AetherTheme

/** A bubble that can shake with a voice and burst. Pass it to [soapBubble] as its motion. */
@Stable
class FragileBubble internal constructor(private val haptics: AetherHaptics, private val still: Boolean) : BubbleMotion {
    private val tear = Animatable(0f)
    private val breath = Animatable(1f)

    /** Size of a bubble that is being blown, up to its full 1. */
    val size: Float get() = breath.value

    override val pop: Float get() = tear.value
    override var popX: Float by mutableFloatStateOf(0f)
        private set
    override var popY: Float by mutableFloatStateOf(0f)
        private set

    /** Loudness that shakes the film, 0..1. */
    override var level: Float by mutableFloatStateOf(0f)

    val burst: Boolean get() = tear.value >= 1f

    /** Tears the film open from a point given in units of the radius, (0, 0) being the middle. */
    suspend fun burst(x: Float = 0f, y: Float = 0f) {
        popX = x
        popY = y
        haptics.perform(HapticEvent.BubblePop)
        if (still) tear.snapTo(1f) else tear.animateTo(1f, tween(TEAR_MILLIS, easing = FastOutLinearInEasing))
    }

    /** Makes it whole again at once. */
    suspend fun mend() = tear.snapTo(0f)

    /** Blows a new one: whole, and growing from almost nothing. */
    suspend fun blow() {
        mend()
        if (still) {
            breath.snapTo(1f)
            return
        }
        breath.snapTo(FIRST_BREATH)
        breath.animateTo(1f, spring(dampingRatio = 0.52f, stiffness = 190f))
    }

    private companion object {
        /** A real film tears in a few milliseconds; this is the shortest time an eye can still follow. */
        const val TEAR_MILLIS = 170
        const val FIRST_BREATH = 0.12f
    }
}

@Composable
fun rememberFragileBubble(): FragileBubble {
    val haptics = AetherTheme.haptics
    val still = AetherTheme.motion.reducedMotion || AetherTheme.ecoMode
    return remember(haptics, still) { FragileBubble(haptics, still) }
}
