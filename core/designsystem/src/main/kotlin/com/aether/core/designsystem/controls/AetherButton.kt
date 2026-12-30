package com.aether.core.designsystem.controls

import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.haptics.HapticEvent
import com.aether.core.designsystem.matter.Give
import com.aether.core.designsystem.matter.Matter
import com.aether.core.designsystem.matter.MatterShape
import com.aether.core.designsystem.matter.matter
import com.aether.core.designsystem.matter.rememberPress
import com.aether.core.designsystem.matter.squish
import com.aether.core.designsystem.tactile.TactileSound
import com.aether.core.designsystem.theme.AetherTheme

/** What a wide button means; it decides the material. */
enum class ButtonRole { Primary, Danger, Accept }

/**
 * The one action a screen is about, made of the same matter as your own messages. Use at most one per screen;
 * everything beside it is an [AetherQuietButton].
 */
@Composable
fun AetherButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    loading: Boolean = false,
    role: ButtonRole = ButtonRole.Primary,
    leadingIcon: (@Composable () -> Unit)? = null,
) {
    val colors = AetherTheme.colors
    val matter = AetherTheme.matter
    val skin = when {
        !enabled -> matter.dormant
        role == ButtonRole.Danger -> matter.danger
        role == ButtonRole.Accept -> matter.accept
        else -> matter.mine
    }
    val ink = when {
        !enabled -> colors.inkTertiary
        role == ButtonRole.Primary -> colors.onOutgoingBubble
        else -> colors.onSignal
    }
    ButtonBody(
        text = text,
        onClick = onClick,
        matter = skin,
        ink = ink,
        style = AetherTheme.typography.titleSmall,
        minHeight = 56.dp,
        enabled = enabled && !loading,
        haptic = HapticEvent.PrimaryTap,
        sound = TactileSound.Pop,
        modifier = modifier,
        icon = if (loading) ({ BubbleLoader(ink) }) else leadingIcon,
    )
}

/** Any other action: the same body in the matter of the controls. */
@Composable
fun AetherQuietButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    leadingIcon: (@Composable () -> Unit)? = null,
) {
    val colors = AetherTheme.colors
    val matter = AetherTheme.matter
    ButtonBody(
        text = text,
        onClick = onClick,
        matter = if (enabled) matter.control else matter.dormant,
        ink = if (enabled) colors.onControl else colors.inkTertiary,
        style = AetherTheme.typography.bodyEmphasis,
        minHeight = 56.dp,
        enabled = enabled,
        haptic = HapticEvent.Tap,
        sound = TactileSound.Tap,
        modifier = modifier,
        icon = leadingIcon,
    )
}

@Composable
private fun ButtonBody(
    text: String,
    onClick: () -> Unit,
    matter: Matter,
    ink: Color,
    style: TextStyle,
    minHeight: Dp,
    enabled: Boolean,
    haptic: HapticEvent,
    sound: TactileSound,
    modifier: Modifier,
    icon: (@Composable () -> Unit)?,
) {
    val press = rememberPress()
    Box(
        modifier = modifier
            .heightIn(min = minHeight)
            .squish(press, enabled = enabled, give = Give.Firm, haptic = haptic, sound = sound)
            .matter(matter, MatterShape.Capsule, press)
            .contrastOutline(MatterShape.Capsule)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                enabled = enabled,
                role = Role.Button,
                onClick = onClick,
            )
            .padding(horizontal = 26.dp, vertical = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        CompositionLocalProvider(LocalContentColor provides ink) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                icon?.invoke()
                Text(text, style = style, color = ink, textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}
