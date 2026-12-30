package com.aether.feature.calls.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aether.core.designsystem.glass.AetherGlassSurface
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.icon.AetherIcons
import com.aether.core.designsystem.motion.AetherMotion
import com.aether.core.designsystem.theme.AetherTheme

/** Palette of the call surfaces: they always sit on dark media (mesh or video), whatever the app theme. */
object CallColors {
    val OnMedia = Color(0xFFF7F5F2)
    val OnMediaSecondary = Color(0xCCF7F5F2)
    val GlassTint = Color(0x33FFFFFF)
    val ActiveTint = Color(0xFFF7F5F2)
    val OnActive = Color(0xFF111015)
    val HangUp = Color(0xFFE5484D)
    val Answer = Color(0xFF1DB386)
    val Emerald = Color(0xFF10B981)
    val Scrim = Color(0x66000000)
}

/** Icon source: the bespoke Aether stroke set, or a Material vector for glyphs the set does not cover. */
sealed interface CallGlyph {
    data class Aether(val icon: AetherIcon) : CallGlyph
    data class Vector(val vector: ImageVector) : CallGlyph
}

@Composable
fun CallGlyphIcon(glyph: CallGlyph, tint: Color, modifier: Modifier = Modifier, size: Dp = 24.dp) {
    val vector = when (glyph) {
        is CallGlyph.Aether -> AetherIcons.vector(glyph.icon)
        is CallGlyph.Vector -> glyph.vector
    }
    Icon(vector, contentDescription = null, tint = tint, modifier = modifier.size(size))
}

/**
 * Round frosted control (Mute, Speaker, Camera…). [checked] renders the inverted "on" state; `null` means the control
 * is a plain action rather than a toggle. 52dp target, above the 48dp accessibility minimum.
 */
@Composable
fun CallControlButton(
    glyph: CallGlyph,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    checked: Boolean? = null,
    enabled: Boolean = true,
    background: Color? = null,
    size: Dp = 52.dp,
    showLabel: Boolean = true,
) {
    val on = checked == true
    val container by animateColorAsState(
        background ?: if (on) CallColors.ActiveTint else CallColors.GlassTint,
        animationSpec = AetherMotion.SwipeSnapSpring(),
        label = "call-control",
    )
    val tint = when {
        background != null -> Color.White
        on -> CallColors.OnActive
        else -> CallColors.OnMedia
    }
    Column(
        modifier = modifier.semantics(mergeDescendants = true) {},
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(
            modifier = Modifier
                .size(size)
                .clip(CircleShape)
                .background(container.copy(alpha = if (enabled) container.alpha else container.alpha * DISABLED_ALPHA))
                .clickable(enabled = enabled, role = if (checked == null) Role.Button else Role.Switch, onClick = onClick)
                .semantics {
                    contentDescription = label
                    if (checked != null) toggleableState = ToggleableState(checked)
                },
            contentAlignment = Alignment.Center,
        ) {
            CallGlyphIcon(glyph, tint.copy(alpha = if (enabled) 1f else DISABLED_ALPHA))
        }
        if (showLabel) {
            // Large font scales shrink the caption to fit the button instead of clipping it ("Shar", "Leav").
            val labelStyle = AetherTheme.typography.labelSmall
            BasicText(
                text = label,
                style = labelStyle.copy(color = CallColors.OnMediaSecondary, textAlign = TextAlign.Center),
                maxLines = 1,
                autoSize = TextAutoSize.StepBased(minFontSize = LABEL_MIN_FONT, maxFontSize = labelStyle.fontSize),
                modifier = Modifier.width(size + 8.dp).clearAndSetSemantics { },
            )
        }
    }
}

/** Floating glass pill hosting the call controls. */
@Composable
fun CallControlPill(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    AetherGlassSurface(
        modifier = modifier,
        shape = RoundedCornerShape(36.dp),
        tint = Color(0x40141218),
        border = Color(0x26FFFFFF),
        shadowElevation = 12.dp,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.Top,
        ) { content() }
    }
}

/** Live signal-health badge: 0–4 bars plus the total bitrate; tap opens the telemetry sheet. */
@Composable
fun SignalHealthBadge(bars: Int, kbps: Int, description: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    AetherGlassSurface(
        modifier = modifier
            .clip(RoundedCornerShape(16.dp))
            .clickable(role = Role.Button, onClick = onClick)
            .semantics(mergeDescendants = true) {
                contentDescription = description
                stateDescription = "$bars/4"
            },
        shape = RoundedCornerShape(16.dp),
        tint = Color(0x33000000),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            SignalBars(bars)
            Text("$kbps کیلوبیت بر ثانیه", style = AetherTheme.typography.telemetry, color = CallColors.OnMedia)
        }
    }
}

@Composable
fun SignalBars(bars: Int, modifier: Modifier = Modifier) {
    val tone = when {
        bars >= 3 -> CallColors.Emerald
        bars == 2 -> Color(0xFFF5B83D)
        else -> CallColors.HangUp
    }
    Row(modifier, verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
        repeat(MAX_BARS) { index ->
            Box(
                Modifier
                    .width(3.dp)
                    .height((5 + index * 3).dp)
                    .clip(RoundedCornerShape(1.dp))
                    .background(if (index < bars) tone else CallColors.OnMedia.copy(alpha = 0.25f)),
            )
        }
    }
}

private const val MAX_BARS = 4
private const val DISABLED_ALPHA = 0.4f
private val LABEL_MIN_FONT = 8.sp
