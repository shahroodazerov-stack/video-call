package com.aether.core.designsystem.controls

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.size
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.isSpecified
import com.aether.core.designsystem.haptics.HapticEvent
import com.aether.core.designsystem.matter.Give
import com.aether.core.designsystem.matter.Matter
import com.aether.core.designsystem.matter.MatterSet
import com.aether.core.designsystem.matter.MatterShape
import com.aether.core.designsystem.matter.PressState
import com.aether.core.designsystem.matter.matter
import com.aether.core.designsystem.matter.rememberPress
import com.aether.core.designsystem.matter.soapBubble
import com.aether.core.designsystem.matter.squish
import com.aether.core.designsystem.tactile.TactileSound
import com.aether.core.designsystem.theme.AetherColorScheme
import com.aether.core.designsystem.theme.AetherTheme

/** What a round button is made of. */
enum class PebbleStyle {
    /** The default control. */
    Quiet,

    /** The main action, in the matter of your own messages. */
    Mine,

    /** An empty soap bubble, for the one thing on a screen that invites play: start a chat, blow a voice note. */
    Film,

    /** Tinted glass for controls that float over photos and live video. */
    Glass,
    Danger,
    Accept,
}

/** Material and glyph colour of a pebble. A null matter is a soap bubble. */
internal data class PebbleSkin(val matter: Matter?, val ink: Color) {
    companion object {
        fun of(style: PebbleStyle, active: Boolean, enabled: Boolean, colors: AetherColorScheme, matter: MatterSet): PebbleSkin = when {
            !enabled -> PebbleSkin(matter.dormant, colors.inkTertiary)
            style == PebbleStyle.Danger -> PebbleSkin(matter.danger, colors.onSignal)
            style == PebbleStyle.Accept -> PebbleSkin(matter.accept, colors.onSignal)
            style == PebbleStyle.Mine || active -> PebbleSkin(matter.mine, colors.onOutgoingBubble)
            style == PebbleStyle.Film -> PebbleSkin(null, colors.ink)
            style == PebbleStyle.Glass -> PebbleSkin(matter.glass, colors.ink)
            else -> PebbleSkin(matter.control, colors.onControl)
        }
    }
}

/**
 * A round control. It squashes, stretches after the finger and rings when let go. An [active] pebble turns into
 * your own matter, which is how every toggle in the app shows that it is on.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun AetherPebble(
    onClick: () -> Unit,
    contentDescription: String?,
    modifier: Modifier = Modifier,
    size: Dp = 52.dp,
    style: PebbleStyle = PebbleStyle.Quiet,
    active: Boolean = false,
    enabled: Boolean = true,
    haptic: HapticEvent = HapticEvent.Tap,
    seed: Float = 0f,
    press: PressState = rememberPress(),
    onLongClick: (() -> Unit)? = null,
    onLongClickLabel: String? = null,
    content: @Composable BoxScope.() -> Unit,
) {
    val colors = AetherTheme.colors
    val matter = AetherTheme.matter
    val skin = remember(style, active, enabled, colors, matter) { PebbleSkin.of(style, active, enabled, colors, matter) }
    // People who asked for larger targets get larger pebbles, not just a larger invisible margin.
    val least = LocalMinimumInteractiveComponentSize.current
    val side = if (least.isSpecified && least > ORDINARY_TARGET) maxOf(size, least) else size
    val body = if (skin.matter == null) {
        Modifier.soapBubble(flowing = true, hero = false, seed = seed + FILM_SEED, press = press)
    } else {
        Modifier.matter(skin.matter, if (size > SMALL) MatterShape.Capsule else MatterShape.Bead, press, seed)
    }
    Box(
        modifier = modifier
            .size(side)
            .squish(
                state = press,
                enabled = enabled,
                give = Give.Soft,
                haptic = haptic,
                sound = if (style == PebbleStyle.Quiet) TactileSound.Tap else TactileSound.Pop,
            )
            .then(body)
            .contrastOutline(MatterShape.Capsule)
            .combinedClickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                enabled = enabled,
                role = Role.Button,
                onClick = onClick,
                onLongClick = onLongClick,
                onLongClickLabel = onLongClickLabel,
            )
            .semantics {
                if (contentDescription != null) this.contentDescription = contentDescription
                if (active) this.selected = true
            },
        contentAlignment = Alignment.Center,
    ) {
        CompositionLocalProvider(LocalContentColor provides skin.ink) { content() }
    }
}

private val SMALL = 28.dp
private val ORDINARY_TARGET = 48.dp
private const val FILM_SEED = 1.9f
