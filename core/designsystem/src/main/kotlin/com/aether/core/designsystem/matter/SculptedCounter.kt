package com.aether.core.designsystem.matter

import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.layout.Row
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.sp
import com.aether.core.designsystem.theme.AetherTheme

/**
 * A running number in inflated digits, for a call timer or a recording. Every digit is its own body, so a tick only
 * re-inflates the one that changed, which plops into place while its neighbours stay put.
 */
@Composable
fun SculptedCounter(text: String, modifier: Modifier = Modifier, size: TextUnit = 40.sp) {
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        Row(
            modifier.clearAndSetSemantics { this.text = AnnotatedString(text) },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // Counted from the right, so that seconds stay seconds when the hour arrives.
            text.forEachIndexed { index, digit ->
                key(text.length - index) { Digit(digit, size) }
            }
        }
    }
}

@Composable
private fun Digit(digit: Char, size: TextUnit) {
    val motion = AetherTheme.motion
    val plop = remember { Animatable(1f) }
    val first = remember { booleanArrayOf(true) }
    LaunchedEffect(digit) {
        if (first[0]) {
            first[0] = false
        } else if (motion.ambientAnimationsEnabled) {
            plop.snapTo(PLOP_FROM)
            plop.animateTo(1f, motion.bubblePop())
        }
    }
    SculptedText(
        text = digit.toString(),
        size = size,
        heading = false,
        modifier = Modifier.graphicsLayer {
            scaleX = plop.value
            scaleY = plop.value
        },
    )
}

private const val PLOP_FROM = 0.7f
