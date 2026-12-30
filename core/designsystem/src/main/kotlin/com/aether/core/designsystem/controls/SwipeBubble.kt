package com.aether.core.designsystem.controls

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.matter.MatterShape
import com.aether.core.designsystem.matter.matter
import com.aether.core.designsystem.matter.rememberPress
import com.aether.core.designsystem.matter.soapBubble
import com.aether.core.designsystem.matter.squish
import com.aether.core.designsystem.theme.AetherTheme

/**
 * Grows in the gap that a pulled row or message leaves behind. It is smoke while the finger has not gone far enough;
 * once letting go will do something it jumps and turns into a soap bubble.
 *
 * @param growth how far along the pull is, from 0 to 1; read while drawing
 */
@Composable
fun SwipeBubble(
    icon: ImageVector,
    armed: Boolean,
    growth: () -> Float,
    modifier: Modifier = Modifier,
    size: Dp = 54.dp,
    label: String? = null,
    labelFirst: Boolean = false,
    seed: Float = 0f,
) {
    val colors = AetherTheme.colors
    val press = rememberPress()
    LaunchedEffect(icon, armed) { if (armed) press.knock(Offset(0f, -1f)) }
    val body = if (armed) {
        Modifier.soapBubble(flowing = true, hero = false, seed = seed, press = press)
    } else {
        Modifier.matter(AetherTheme.matter.control, MatterShape.Capsule)
    }
    Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        if (labelFirst) SwipeLabel(label)
        Box(
            Modifier
                .size(size)
                .graphicsLayer {
                    scaleX = growth()
                    scaleY = scaleX
                }
                .squish(press, enabled = false)
                .then(body),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                icon,
                contentDescription = null,
                tint = if (armed) colors.ink else colors.inkSecondary,
                modifier = Modifier.size(size * ICON_SHARE),
            )
        }
        if (!labelFirst) SwipeLabel(label)
    }
}

@Composable
private fun SwipeLabel(label: String?) {
    if (label == null) return
    Text(
        text = label,
        style = AetherTheme.typography.labelSmall,
        color = AetherTheme.colors.ink,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.widthIn(max = 104.dp),
    )
}

private const val ICON_SHARE = 0.42f
