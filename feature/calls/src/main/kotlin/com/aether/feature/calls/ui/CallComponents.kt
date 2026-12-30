package com.aether.feature.calls.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aether.core.designsystem.controls.AetherOrbButton
import com.aether.core.designsystem.controls.OrbStyle
import com.aether.core.designsystem.glass.AetherGlassSurface
import com.aether.core.designsystem.haptics.HapticEvent
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.icon.AetherIcons
import com.aether.core.designsystem.tactile.TactilePressSpec
import com.aether.core.designsystem.tactile.TactileSound
import com.aether.core.designsystem.tactile.aetherTactilePress
import com.aether.core.designsystem.theme.AetherColorSchemes
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.designsystem.theme.LocalAetherColors
import com.aether.core.designsystem.theme.TabularNumerals

/** Palette of the call surfaces: deep smoked obsidian, brushed champagne gold and Nishapur turquoise over media. */
object CallColors {
    val OnMedia = Color(0xFFF6F2E9)
    val OnMediaSecondary = Color(0xCCF6F2E9)
    val ChampagneGold = Color(0xFFD8BF92)
    val ChampagneGoldHairline = Color(0x8CD8BF92)
    val SmokedGlassTint = Color(0xB80E1218)
    val SmokedChipTint = Color(0x99121720)
    val GlassTint = Color(0x33FFFFFF)
    val ActiveTint = Color(0xFF128086)
    val OnActive = Color(0xFFFFFFFF)
    val HangUp = Color(0xFFE5484D)
    val Answer = Color(0xFF128A84)
    val Emerald = Color(0xFF1CB8B8)
    val TurquoiseDeep = Color(0xFF0C6D72)
    val Scrim = Color(0x66000000)
}

/** Ensures dark-media call canvases always resolve smoked obsidian tokens even when the app theme is light. */
@Composable
fun CallDarkMediaScope(content: @Composable () -> Unit) {
    val colors = AetherTheme.colors
    if (colors.isDark) {
        content()
    } else {
        CompositionLocalProvider(LocalAetherColors provides AetherColorSchemes.obsidianVelvet, content = content)
    }
}

/** Icon source: the bespoke Aether stroke set, or a Material vector for glyphs the set does not cover. */
@Immutable
sealed interface CallGlyph {
    @Immutable
    data class Aether(val icon: AetherIcon) : CallGlyph

    @Immutable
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
 * Tactile 3D spherical hardware call control ([AetherOrbButton]) with brushed champagne-gold icons on smoked obsidian
 * glass, Nishapur turquoise crystal when toggled active, and sculpted ruby glass for hang-up controls.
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
    size: Dp = 50.dp,
    showLabel: Boolean = true,
    style: OrbStyle? = null,
    haptic: HapticEvent? = null,
) {
    val isActive = checked == true
    val resolvedStyle = style ?: when {
        background == CallColors.HangUp -> OrbStyle.RubyDanger
        background == CallColors.Answer -> OrbStyle.TurquoiseCrystal
        isActive -> OrbStyle.TurquoiseCrystal
        else -> OrbStyle.SmokedGlass
    }
    val resolvedHaptic = haptic ?: when (resolvedStyle) {
        OrbStyle.RubyDanger -> HapticEvent.CallRubyEnd
        OrbStyle.TurquoiseCrystal -> if (background == CallColors.Answer) HapticEvent.CrystalSendPop else HapticEvent.MechanicalDetent
        OrbStyle.BrushedGold -> HapticEvent.CeramicTap
        OrbStyle.SmokedGlass -> HapticEvent.CeramicTap
    }
    val iconTint = when (resolvedStyle) {
        OrbStyle.RubyDanger, OrbStyle.TurquoiseCrystal -> Color.White
        OrbStyle.BrushedGold -> Color(0xFF0B0E12)
        OrbStyle.SmokedGlass -> CallColors.ChampagneGold
    }.copy(alpha = if (enabled) 1f else DISABLED_ALPHA)

    Column(
        modifier = modifier.semantics(mergeDescendants = true) {
            if (checked != null) toggleableState = ToggleableState(checked)
        },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        AetherOrbButton(
            onClick = onClick,
            contentDescription = label,
            size = size,
            style = resolvedStyle,
            active = isActive,
            enabled = enabled,
            haptic = resolvedHaptic,
        ) {
            CallGlyphIcon(glyph, tint = iconTint, size = (size * ICON_RATIO).coerceIn(20.dp, 28.dp))
        }
        if (showLabel) {
            val labelStyle = AetherTheme.typography.labelSmall
            BasicText(
                text = label,
                style = labelStyle.copy(color = CallColors.OnMediaSecondary, textAlign = TextAlign.Center),
                maxLines = 1,
                autoSize = TextAutoSize.StepBased(minFontSize = LABEL_MIN_FONT, maxFontSize = labelStyle.fontSize),
                modifier = Modifier.width(size + 6.dp).clearAndSetSemantics { },
            )
        }
    }
}

/** Floating smoked-glass hardware dock with brushed champagne-gold hairline bezel hosting the spherical call controls. */
@Composable
fun CallControlPill(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    AetherGlassSurface(
        modifier = modifier.padding(horizontal = 8.dp),
        shape = RoundedCornerShape(34.dp),
        tint = CallColors.SmokedGlassTint,
        border = CallColors.ChampagneGoldHairline,
        shadowElevation = 18.dp,
    ) {
        Row(
            modifier = Modifier
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 10.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.Top,
        ) { content() }
    }
}

/**
 * Quiet, ultra-slim floating smoked-glass top identity capsule (`🔒 peer · 04:12` or `🔒 group · 4`).
 * Never plasters technical bitrates over media; optionally opens the telemetry sheet when tapped.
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
    val interactive = if (onClick != null) {
        Modifier
            .aetherTactilePress(
                enabled = true,
                spec = IdentityPillTactileSpec,
                causticColor = CallColors.ChampagneGold,
            )
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                role = Role.Button,
                onClick = onClick,
            )
            .semantics {
                if (actionDescription != null) contentDescription = actionDescription
                if (actionState != null) stateDescription = actionState
            }
    } else {
        Modifier
    }
    AetherGlassSurface(
        modifier = modifier
            .padding(horizontal = 16.dp)
            .widthIn(max = 360.dp)
            .then(interactive),
        shape = CircleShape,
        tint = CallColors.SmokedGlassTint,
        border = CallColors.ChampagneGoldHairline,
        shadowElevation = 12.dp,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = Icons.Rounded.Lock,
                contentDescription = null,
                tint = CallColors.ChampagneGold,
                modifier = Modifier.size(14.dp),
            )
            Text(
                text = title,
                style = AetherTheme.typography.label,
                color = CallColors.OnMedia,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false).semantics { heading() },
            )
            if (subtitle.isNotBlank()) {
                Text(
                    text = "·",
                    style = AetherTheme.typography.label,
                    color = CallColors.ChampagneGold.copy(alpha = 0.7f),
                    modifier = Modifier.clearAndSetSemantics { },
                )
                Text(
                    text = subtitle,
                    style = AetherTheme.typography.label.copy(fontFeatureSettings = TabularNumerals),
                    color = CallColors.ChampagneGold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/** Discreet smoked-glass signal-health pill; tap opens the detailed telemetry sheet. */
@Composable
fun SignalHealthBadge(bars: Int, kbps: Int, description: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    AetherGlassSurface(
        modifier = modifier
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                role = Role.Button,
                onClick = onClick,
            )
            .semantics(mergeDescendants = true) {
                contentDescription = description
                stateDescription = "$bars/$MAX_BARS · $kbps"
            },
        shape = CircleShape,
        tint = CallColors.SmokedGlassTint,
        border = CallColors.ChampagneGoldHairline,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            SignalBars(bars)
        }
    }
}

@Composable
fun SignalBars(bars: Int, modifier: Modifier = Modifier) {
    val tone = when {
        bars >= 3 -> CallColors.Emerald
        bars == 2 -> CallColors.ChampagneGold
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

private val IdentityPillTactileSpec = TactilePressSpec(
    pressedScale = 0.965f,
    maxTiltDegrees = 3.2f,
    rippleMaxRadiusDp = 96f,
    hapticEvent = HapticEvent.CeramicTap,
    sound = TactileSound.CeramicClick,
)

private const val MAX_BARS = 4
private const val DISABLED_ALPHA = 0.4f
private const val ICON_RATIO = 0.44f
private val LABEL_MIN_FONT = 8.sp
