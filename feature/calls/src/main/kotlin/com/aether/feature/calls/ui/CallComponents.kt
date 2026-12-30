package com.aether.feature.calls.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.coerceIn
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aether.core.designsystem.controls.AetherPebble
import com.aether.core.designsystem.controls.AetherTray
import com.aether.core.designsystem.controls.PebbleStyle
import com.aether.core.designsystem.haptics.HapticEvent
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.icon.image
import com.aether.core.designsystem.matter.Give
import com.aether.core.designsystem.matter.MatterShape
import com.aether.core.designsystem.matter.matter
import com.aether.core.designsystem.matter.rememberPress
import com.aether.core.designsystem.matter.squish
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.designsystem.theme.TabularNumerals
import com.aether.feature.calls.R

/** Whether the controls lie on live video. They are clear glass there, and smoke on the bare canvas. */
val LocalOverVideo = compositionLocalOf { false }

/** Icon source: the Aether set by name, or any vector. */
@Immutable
sealed interface CallGlyph {
    @Immutable
    data class Aether(val icon: AetherIcon) : CallGlyph

    @Immutable
    data class Vector(val vector: ImageVector) : CallGlyph
}

val CallGlyph.vector: ImageVector
    get() = when (this) {
        is CallGlyph.Aether -> icon.image
        is CallGlyph.Vector -> vector
    }

@Composable
fun CallGlyphIcon(glyph: CallGlyph, modifier: Modifier = Modifier, size: Dp = 24.dp) {
    Icon(glyph.vector, contentDescription = null, modifier = modifier.size(size))
}

/** One big round call control with its name underneath. Switched on, it turns into your own pearl. */
@Composable
fun CallControlButton(
    glyph: CallGlyph,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    checked: Boolean? = null,
    enabled: Boolean = true,
    size: Dp = 62.dp,
    showLabel: Boolean = true,
    style: PebbleStyle? = null,
    haptic: HapticEvent? = null,
    onLongClick: (() -> Unit)? = null,
    onLongClickLabel: String? = null,
    description: String = label,
) {
    val on = checked == true
    val look = style ?: when {
        on -> PebbleStyle.Mine
        LocalOverVideo.current -> PebbleStyle.Glass
        else -> PebbleStyle.Quiet
    }
    Column(
        modifier = modifier.semantics(mergeDescendants = true) {
            if (checked != null) toggleableState = ToggleableState(checked)
        },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        AetherPebble(
            onClick = onClick,
            contentDescription = description,
            size = size,
            style = look,
            active = on,
            enabled = enabled,
            haptic = haptic ?: look.haptic(checked != null),
            seed = label.length * 0.9f,
            onLongClick = onLongClick,
            onLongClickLabel = onLongClickLabel,
        ) {
            CallGlyphIcon(glyph, size = (size * ICON_RATIO).coerceIn(20.dp, 32.dp))
        }
        if (showLabel) ControlLabel(label, enabled, Modifier.width(size + 14.dp))
    }
}

private fun PebbleStyle.haptic(toggles: Boolean): HapticEvent = when {
    this == PebbleStyle.Danger -> HapticEvent.CallEnd
    this == PebbleStyle.Accept -> HapticEvent.PrimaryTap
    toggles -> HapticEvent.Detent
    else -> HapticEvent.Tap
}

@Composable
private fun ControlLabel(text: String, enabled: Boolean, modifier: Modifier) {
    val style = AetherTheme.typography.labelSmall
    val colors = AetherTheme.colors
    val color = when {
        !enabled -> colors.inkTertiary
        LocalOverVideo.current -> colors.ink
        else -> colors.inkSecondary
    }
    BasicText(
        text = text,
        style = style.copy(color = color, textAlign = TextAlign.Center),
        maxLines = 1,
        autoSize = TextAutoSize.StepBased(minFontSize = LABEL_MIN_FONT, maxFontSize = style.fontSize),
        modifier = modifier.clearAndSetSemantics { },
    )
}

/** The main controls in one row, floating on whatever is behind them. */
@Composable
fun CallControlRow(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Row(
        modifier = modifier.widthIn(max = MAX_CONTROLS_WIDTH).fillMaxWidth().padding(horizontal = 14.dp),
        horizontalArrangement = Arrangement.SpaceEvenly,
        verticalAlignment = Alignment.Top,
    ) { content() }
}

/** Hanging up is the widest thing on the screen, so a thumb finds it without looking. */
@Composable
fun HangUpButton(label: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val press = rememberPress()
    Box(
        modifier
            .widthIn(max = 212.dp)
            .fillMaxWidth()
            .height(70.dp)
            .squish(press, haptic = HapticEvent.CallEnd)
            .matter(AetherTheme.matter.danger, MatterShape.Capsule, press)
            .clip(CircleShape)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                role = Role.Button,
                onClick = onClick,
            )
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        Icon(AetherIcon.CallDecline.image, contentDescription = null, tint = AetherTheme.colors.onSignal, modifier = Modifier.size(32.dp))
    }
}

/**
 * Who this is and how long it has been, as a capsule over the video. With [onClick] it opens the call statistics.
 */
@Composable
fun CallIdentityPill(
    title: String,
    subtitle: String,
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    actionDescription: String? = null,
    actionState: String? = null,
) {
    val colors = AetherTheme.colors
    val press = rememberPress()
    Row(
        modifier = modifier
            .padding(horizontal = 16.dp)
            .widthIn(max = 360.dp)
            .then(if (onClick != null) Modifier.squish(press, give = Give.Firm) else Modifier)
            .matter(if (LocalOverVideo.current) AetherTheme.matter.glass else AetherTheme.matter.control, MatterShape.Capsule, press)
            .clip(CircleShape)
            .then(if (onClick != null) Modifier.opens(onClick, actionDescription, actionState) else Modifier)
            .heightIn(min = 44.dp)
            .padding(horizontal = 18.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(AetherIcon.Lock.image, contentDescription = null, tint = colors.inkSecondary, modifier = Modifier.size(15.dp))
        Text(
            text = title,
            style = AetherTheme.typography.label,
            color = colors.ink,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false).semantics { heading() },
        )
        if (subtitle.isNotBlank()) {
            Text(
                text = subtitle,
                style = AetherTheme.typography.label.copy(fontFeatureSettings = TabularNumerals),
                color = colors.inkSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** Makes something that shows the call's health open its details. */
@Composable
fun Modifier.opens(onClick: () -> Unit, description: String?, state: String?): Modifier = clickable(
    interactionSource = remember { MutableInteractionSource() },
    indication = null,
    role = Role.Button,
    onClick = onClick,
).semantics {
    if (description != null) contentDescription = description
    if (state != null) stateDescription = state
}

/** Signal strength as four beads, the way a phone shows it. */
@Composable
fun SignalBars(bars: Int, modifier: Modifier = Modifier) {
    val colors = AetherTheme.colors
    val lit = if (bars > 1) colors.ink else colors.danger
    val dim = colors.inkTertiary.copy(alpha = 0.4f)
    Box(
        modifier.size(width = 20.dp, height = 14.dp).drawBehind {
            val bar = 3.5.dp.toPx()
            val step = (size.width - bar) / (MAX_BARS - 1)
            repeat(MAX_BARS) { index ->
                val tall = size.height * (index + 1.4f) / (MAX_BARS + 0.4f)
                drawRoundRect(
                    color = if (index < bars) lit else dim,
                    topLeft = Offset(index * step, size.height - tall),
                    size = Size(bar, tall),
                    cornerRadius = CornerRadius(bar / 2),
                )
            }
        },
    )
}

/** Words on a small piece of matter: a state of the call that is worth a glance and nothing more. */
@Composable
internal fun CallNote(text: String, modifier: Modifier = Modifier) {
    AetherTray(
        modifier = modifier,
        shape = MatterShape.Capsule,
        matter = if (LocalOverVideo.current) AetherTheme.matter.glass else AetherTheme.matter.control,
    ) {
        Text(
            text = text,
            style = AetherTheme.typography.labelSmall,
            color = AetherTheme.colors.ink,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 9.dp),
        )
    }
}

@Composable
internal fun onOffState(on: Boolean): String = stringResource(if (on) R.string.call_state_on else R.string.call_state_off)


private const val MAX_BARS = 4
private const val ICON_RATIO = 0.42f
private val MAX_CONTROLS_WIDTH = 460.dp
private val LABEL_MIN_FONT = 9.sp
