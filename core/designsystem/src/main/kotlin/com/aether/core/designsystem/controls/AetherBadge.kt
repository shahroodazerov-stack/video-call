package com.aether.core.designsystem.controls

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.R
import com.aether.core.designsystem.matter.Give
import com.aether.core.designsystem.matter.Matter
import com.aether.core.designsystem.matter.MatterShape
import com.aether.core.designsystem.matter.matter
import com.aether.core.designsystem.matter.rememberPress
import com.aether.core.designsystem.matter.squish
import com.aether.core.designsystem.theme.AetherTheme

/** Badge counters stop growing past this font scale. */
const val MAX_BADGE_FONT_SCALE = 1.3f

/** How many things are waiting: a bead that wobbles whenever the number changes. */
@Composable
fun AetherBadge(count: Int, modifier: Modifier = Modifier, quiet: Boolean = false) {
    val motion = AetherTheme.motion
    val colors = AetherTheme.colors
    val press = rememberPress()
    LaunchedEffect(count) {
        if (count > 0 && !motion.reducedMotion) press.knock(Offset.Zero, KNOCK)
    }
    AnimatedVisibility(
        visible = count > 0,
        modifier = modifier,
        enter = scaleIn(motion.orbBloom()) + fadeIn(motion.fade()),
        exit = scaleOut(motion.bubblePop()) + fadeOut(motion.fade()),
    ) {
        val overflow = stringResource(R.string.aether_badge_overflow)
        val matter: Matter = if (quiet) AetherTheme.matter.control else AetherTheme.matter.mine
        Box(
            modifier = Modifier
                .sizeIn(minWidth = 26.dp, minHeight = 26.dp)
                .squish(press, give = Give.Soft, haptic = null, sound = null)
                .matter(matter, MatterShape.Capsule, press)
                .padding(horizontal = 8.dp),
            contentAlignment = Alignment.Center,
        ) {
            AnimatedContent(
                targetState = count,
                transitionSpec = {
                    val direction = if (targetState > initialState) 1 else -1
                    (slideInVertically(motion.bubblePop()) { it * direction } + fadeIn(motion.fade())) togetherWith
                        (slideOutVertically(motion.bubblePop()) { -it * direction } + fadeOut(motion.fade()))
                },
                label = "badgeCount",
            ) { value ->
                // The owner's semantics announce the count, so its size may stop following very large fonts.
                val density = LocalDensity.current
                CompositionLocalProvider(
                    LocalDensity provides Density(density.density, density.fontScale.coerceAtMost(MAX_BADGE_FONT_SCALE)),
                ) {
                    Text(
                        text = if (value > MAX_COUNT) overflow else value.toString(),
                        style = AetherTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                        color = if (quiet) colors.inkSecondary else colors.onOutgoingBubble,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

private const val MAX_COUNT = 99
private const val KNOCK = 0.9f
