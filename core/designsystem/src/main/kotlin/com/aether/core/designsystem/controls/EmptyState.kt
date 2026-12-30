package com.aether.core.designsystem.controls

import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.matter.BubbleMotion
import com.aether.core.designsystem.matter.Give
import com.aether.core.designsystem.matter.rememberFragileBubble
import com.aether.core.designsystem.matter.rememberPress
import com.aether.core.designsystem.matter.soapBubble
import com.aether.core.designsystem.matter.squish
import com.aether.core.designsystem.theme.AetherTheme
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * A soap bubble that is there to be played with: it dents and stretches under the finger, a tap bursts it, and a new
 * one is blown a moment later. What is inside stays where it was.
 */
@Composable
fun PlayBubble(
    size: Dp,
    modifier: Modifier = Modifier,
    seed: Float = 0f,
    motion: BubbleMotion? = null,
    onBurst: () -> Unit = {},
    content: @Composable () -> Unit = {},
) {
    val bubble = rememberFragileBubble()
    val press = rememberPress()
    val scope = rememberCoroutineScope()
    val breath = remember { Animatable(1f) }
    val rebloom = AetherTheme.motion.bubblePop<Float>()
    val currentOnBurst by rememberUpdatedState(onBurst)
    Box(modifier.size(size), contentAlignment = Alignment.Center) {
        Box(
            Modifier
                .matchParentSize()
                .graphicsLayer {
                    scaleX = breath.value
                    scaleY = breath.value
                }
                .squish(press, give = Give(depth = 1f, stretch = 1.6f), haptic = null, sound = null)
                .pointerInput(bubble) {
                    detectTapGestures { at ->
                        if (bubble.pop > 0f) return@detectTapGestures
                        scope.launch {
                            val radius = this@pointerInput.size.width / 2f
                            bubble.burst(at.x / radius - 1f, at.y / radius - 1f)
                            currentOnBurst()
                            delay(BLOW_AGAIN_MILLIS)
                            breath.snapTo(BREATH_START)
                            bubble.mend()
                            breath.animateTo(1f, rebloom)
                        }
                    }
                }
                .soapBubble(flowing = true, seed = seed, press = press, motion = Merged(bubble, motion)),
        )
        content()
    }
}

/** Bursting comes from the bubble, shaking from whoever owns the sound. */
private data class Merged(val bubble: BubbleMotion, val voice: BubbleMotion?) : BubbleMotion {
    override val level get() = voice?.level ?: bubble.level
    override val pop get() = bubble.pop
    override val popX get() = bubble.popX
    override val popY get() = bubble.popY
}

/** Nothing here yet: a bubble to poke, one sentence and at most one thing to do. */
@Composable
fun EmptyState(
    icon: ImageVector,
    title: String,
    modifier: Modifier = Modifier,
    body: String? = null,
    actionLabel: String? = null,
    onAction: () -> Unit = {},
    actionModifier: Modifier = Modifier,
) {
    val colors = AetherTheme.colors
    Column(
        modifier.fillMaxWidth().padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        PlayBubble(132.dp, Modifier.padding(bottom = 10.dp), seed = title.length * 0.7f) {
            Icon(icon, contentDescription = null, tint = colors.ink, modifier = Modifier.size(34.dp))
        }
        Text(title, style = AetherTheme.typography.title, color = colors.ink, textAlign = TextAlign.Center)
        if (body != null) {
            Text(
                body,
                style = AetherTheme.typography.body,
                color = colors.inkSecondary,
                textAlign = TextAlign.Center,
                modifier = Modifier.widthIn(max = 320.dp),
            )
        }
        if (actionLabel != null) AetherButton(actionLabel, onAction, actionModifier.padding(top = 12.dp))
    }
}

private const val BLOW_AGAIN_MILLIS = 420L
private const val BREATH_START = 0.12f
