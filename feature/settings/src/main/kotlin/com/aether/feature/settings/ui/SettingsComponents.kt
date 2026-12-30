package com.aether.feature.settings.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.controls.AetherCeramicCard
import com.aether.core.designsystem.controls.AetherCrystalButton
import com.aether.core.designsystem.controls.AetherCrystalSlider
import com.aether.core.designsystem.controls.AetherCrystalSwitch
import com.aether.core.designsystem.controls.AetherOrbButton
import com.aether.core.designsystem.controls.AetherSecondaryCeramicButton
import com.aether.core.designsystem.controls.OrbStyle
import com.aether.core.designsystem.glass.AetherGlassSurface
import com.aether.core.designsystem.glass.LocalAetherHighContrast
import com.aether.core.designsystem.haptics.HapticEvent
import com.aether.core.designsystem.haptics.LocalAetherHaptics
import com.aether.core.designsystem.haptics.NoOpAetherHaptics
import com.aether.core.designsystem.scaffold.AetherScaffold
import com.aether.core.designsystem.tactile.LocalAetherSoundEffects
import com.aether.core.designsystem.tactile.NoOpAetherSoundEffects
import com.aether.core.designsystem.tactile.TactilePressSpec
import com.aether.core.designsystem.tactile.TactileSound
import com.aether.core.designsystem.tactile.aetherTactilePress
import com.aether.core.designsystem.theme.AetherPalette
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.feature.settings.R
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf

/** Accessibility visuals applied to every settings surface (Phase 177). */
@Immutable
data class SettingsVisuals(
    val highContrastOutlines: Boolean = false,
    /** Minimum interactive size; 48dp (Material / WCAG 2.5.5) or 56dp with "larger touch targets". */
    val minTouchTarget: Dp = MinTouchTarget,
)

val LocalSettingsVisuals = staticCompositionLocalOf { SettingsVisuals() }

/** Default minimum interactive size (Material / WCAG 2.5.5 target size). */
val MinTouchTarget: Dp = 48.dp

/** Enforces the active minimum touch target in both dimensions. */
@Composable
fun Modifier.settingsTouchTarget(): Modifier {
    val target = LocalSettingsVisuals.current.minTouchTarget
    return sizeIn(minWidth = target, minHeight = target)
}

/** Row height: never below the comfortable 56dp list height nor the active touch target. */
@Composable
private fun rowMinHeight(): Dp = maxOf(RowMinHeight, LocalSettingsVisuals.current.minTouchTarget)

private val SectionShape = RoundedCornerShape(22.dp)
private val TopBarShape = RoundedCornerShape(28.dp)
private val FieldShape = RoundedCornerShape(16.dp)
private val RowMinHeight = 56.dp

private val NavRowTactileSpec = TactilePressSpec(
    pressedScale = 0.985f,
    maxTiltDegrees = 2.2f,
    rippleMaxRadiusDp = 128f,
    hapticEvent = HapticEvent.CeramicTap,
    sound = TactileSound.CeramicClick,
)

private val SwitchRowTactileSpec = TactilePressSpec(
    pressedScale = 0.985f,
    maxTiltDegrees = 2.0f,
    rippleMaxRadiusDp = 124f,
    hapticEvent = HapticEvent.MechanicalDetent,
    sound = TactileSound.DetentTick,
)

private val RadioRowTactileSpec = TactilePressSpec(
    pressedScale = 0.985f,
    maxTiltDegrees = 2.0f,
    rippleMaxRadiusDp = 120f,
    hapticEvent = HapticEvent.MechanicalDetent,
    sound = TactileSound.DetentTick,
)

/** Border used by cards: a hairline normally, a 2dp ink outline when high-contrast outlines are on. */
@Composable
fun settingsBorder(): BorderStroke {
    val colors = AetherTheme.colors
    return if (LocalSettingsVisuals.current.highContrastOutlines) {
        BorderStroke(2.dp, colors.ink)
    } else {
        BorderStroke(1.dp, colors.hairline)
    }
}

/**
 * Edge-to-edge settings screen: volcanic basalt / alabaster atmospheric canvas, floating smoked-glass top bar with
 * a 3D [AetherOrbButton] back control, and virtualised [LazyColumn] content.
 */
@Composable
fun SettingsScreenScaffold(
    title: String,
    onBack: (() -> Unit)?,
    modifier: Modifier = Modifier,
    overlay: @Composable () -> Unit = {},
    subtitle: String? = null,
    content: LazyListScope.() -> Unit,
) {
    val highContrast = LocalAetherHighContrast.current || LocalSettingsVisuals.current.highContrastOutlines
    CompositionLocalProvider(LocalAetherHighContrast provides highContrast) {
        AetherScaffold(
            modifier = modifier.fillMaxSize(),
            background = { SettingsAtmosphericCanvas() },
            topBar = { SettingsTopBar(title = title, onBack = onBack, subtitle = subtitle) },
            overlay = overlay,
        ) { padding ->
            LazyColumn(
                modifier = Modifier.fillMaxSize().testTag(SettingsTestTags.LIST),
                contentPadding = PaddingValues(
                    start = 16.dp,
                    end = 16.dp,
                    top = padding.calculateTopPadding() + 4.dp,
                    bottom = padding.calculateBottomPadding() + 24.dp,
                ),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                content = content,
            )
        }
    }
}

/** Quiet studio atmospheric canvas: restrained depth veil over volcanic basalt or warm alabaster. */
@Composable
private fun SettingsAtmosphericCanvas() {
    val colors = AetherTheme.colors
    val eco = AetherTheme.ecoMode
    if (eco || colors.palette == AetherPalette.AmoledPitch) {
        Box(Modifier.fillMaxSize().background(colors.canvas))
        return
    }
    Canvas(Modifier.fillMaxSize()) {
        drawRect(colors.canvas)
        val topGlowRadius = (size.width * 0.92f).coerceAtLeast(1f)
        drawCircle(
            brush = Brush.radialGradient(
                0.0f to colors.causticGlow.copy(alpha = if (colors.isDark) 0.075f else 0.055f),
                0.55f to colors.causticGlow.copy(alpha = if (colors.isDark) 0.025f else 0.018f),
                1.0f to Color.Transparent,
                center = Offset(size.width * 0.14f, size.height * 0.08f),
                radius = topGlowRadius,
            ),
            radius = topGlowRadius,
            center = Offset(size.width * 0.14f, size.height * 0.08f),
        )
        val goldRadius = (size.width * 0.84f).coerceAtLeast(1f)
        drawCircle(
            brush = Brush.radialGradient(
                0.0f to colors.specularHighlight.copy(alpha = if (colors.isDark) 0.065f else 0.05f),
                0.58f to colors.specularHighlight.copy(alpha = 0.015f),
                1.0f to Color.Transparent,
                center = Offset(size.width * 0.88f, size.height * 0.12f),
                radius = goldRadius,
            ),
            radius = goldRadius,
            center = Offset(size.width * 0.88f, size.height * 0.12f),
        )
    }
}

@Composable
fun SettingsTopBar(title: String, onBack: (() -> Unit)?, subtitle: String? = null) {
    val colors = AetherTheme.colors
    val backSize = LocalSettingsVisuals.current.minTouchTarget
    val titleColor = if (colors.isDark) lerp(colors.ink, colors.specularHighlight, 0.24f) else colors.ink
    AetherGlassSurface(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
        shape = TopBarShape,
        shadowElevation = 6.dp,
        border = if (LocalSettingsVisuals.current.highContrastOutlines) colors.ink else null,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp).padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (onBack != null) {
                AetherOrbButton(
                    onClick = onBack,
                    contentDescription = stringResource(R.string.settings_navigate_back),
                    size = backSize,
                    style = OrbStyle.SmokedGlass,
                    modifier = Modifier.testTag(SettingsTestTags.BACK),
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = null,
                        tint = colors.ink,
                        modifier = Modifier.size(20.dp),
                    )
                }
            } else {
                Spacer(Modifier.width(8.dp))
            }
            Column(
                modifier = Modifier.weight(1f).padding(horizontal = 4.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = title,
                    style = AetherTheme.typography.title,
                    color = titleColor,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.semantics { heading() },
                )
                if (subtitle != null) {
                    Text(
                        text = subtitle,
                        style = AetherTheme.typography.bodySmall,
                        color = colors.inkSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

/**
 * Sculpted carved-ceramic card grouping related rows under an optional brushed champagne-gold header and footer.
 */
@Composable
fun SettingsSection(
    title: String?,
    modifier: Modifier = Modifier,
    footer: String? = null,
    icon: ImageVector? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val colors = AetherTheme.colors
    val headerTitleColor = if (colors.isDark) colors.specularHighlight else colors.accent
    val headerTint = if (colors.isDark) {
        colors.surfaceElevated.copy(alpha = 0.48f)
    } else {
        lerp(colors.surface, colors.hairline, 0.24f)
    }
    Column(modifier.fillMaxWidth()) {
        AetherCeramicCard(
            modifier = Modifier.fillMaxWidth(),
            shape = SectionShape,
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                if (title != null) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(headerTint)
                            .padding(horizontal = 16.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        if (icon != null) {
                            SectionHeaderBadge(icon = icon, tint = headerTitleColor)
                        }
                        Text(
                            text = title,
                            style = AetherTheme.typography.label,
                            color = headerTitleColor,
                            modifier = Modifier.weight(1f).semantics { heading() },
                        )
                    }
                    SectionHeaderDivider()
                }
                Column(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                    content = content,
                )
            }
        }
        if (footer != null) {
            Text(
                text = footer,
                style = AetherTheme.typography.bodySmall,
                color = colors.inkSecondary,
                modifier = Modifier.padding(start = 12.dp, top = 8.dp, end = 12.dp),
            )
        }
    }
}

@Composable
private fun SectionHeaderBadge(icon: ImageVector, tint: Color) {
    val colors = AetherTheme.colors
    Box(
        modifier = Modifier
            .size(24.dp)
            .drawBehind {
                val r = size.minDimension / 2f
                drawCircle(
                    brush = Brush.radialGradient(
                        0.0f to tint.copy(alpha = 0.26f),
                        1.0f to tint.copy(alpha = 0.08f),
                    ),
                    radius = r,
                )
                drawCircle(
                    color = colors.specularHighlight.copy(alpha = 0.40f),
                    radius = (r - 0.5.dp.toPx()).coerceAtLeast(1f),
                    style = Stroke(width = 0.8.dp.toPx()),
                )
            },
        contentAlignment = Alignment.Center,
    ) {
        Icon(imageVector = icon, contentDescription = null, tint = tint, modifier = Modifier.size(14.dp))
    }
}

@Composable
private fun SectionHeaderDivider() {
    val colors = AetherTheme.colors
    val rim = if (colors.isDark) {
        lerp(colors.hairline, colors.specularHighlight, 0.24f).copy(alpha = 0.62f)
    } else {
        colors.hairline.copy(alpha = 0.85f)
    }
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(0.8.dp)
            .background(Brush.horizontalGradient(listOf(Color.Transparent, rim, rim, Color.Transparent))),
    )
}

/** Delicate tapered hairline divider separating sibling rows inside a carved ceramic [SettingsSection]. */
@Composable
fun SettingsRowDivider(modifier: Modifier = Modifier) {
    val colors = AetherTheme.colors
    val lineColor = colors.hairline.copy(alpha = if (colors.isDark) 0.58f else 0.72f)
    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .height(0.75.dp)
            .background(Brush.horizontalGradient(listOf(Color.Transparent, lineColor, lineColor, Color.Transparent))),
    )
}

@Composable
private fun RowScope.RowTexts(title: String, summary: String?) {
    Column(Modifier.weight(1f).padding(vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(title, style = AetherTheme.typography.bodyEmphasis, color = AetherTheme.colors.ink)
        if (summary != null) {
            Text(summary, style = AetherTheme.typography.bodySmall, color = AetherTheme.colors.inkSecondary)
        }
    }
}

/** Sculpted miniature 3D hardware medallion backing leading row icons. */
@Composable
private fun LeadingIcon(icon: ImageVector?, tint: Color) {
    if (icon == null) return
    val colors = AetherTheme.colors
    val eco = AetherTheme.ecoMode
    Box(
        modifier = Modifier
            .size(38.dp)
            .drawBehind {
                val radius = size.minDimension / 2f
                val center = Offset(size.width / 2f, size.height / 2f)
                val domeHighlight = lerp(colors.surfaceElevated, tint, if (colors.isDark) 0.30f else 0.16f)
                val bodyMid = lerp(colors.surface, tint, if (colors.isDark) 0.16f else 0.10f)
                val bodyDeep = lerp(colors.surface, colors.canvas, 0.42f)
                drawCircle(
                    brush = Brush.radialGradient(
                        0.0f to domeHighlight,
                        0.58f to bodyMid,
                        1.0f to bodyDeep,
                        center = Offset(center.x - radius * 0.22f, center.y - radius * 0.26f),
                        radius = radius * 1.45f,
                    ),
                    radius = radius,
                    center = center,
                )
                if (!eco) {
                    drawOval(
                        brush = Brush.verticalGradient(
                            0.0f to Color.White.copy(alpha = if (colors.isDark) 0.20f else 0.36f),
                            1.0f to Color.Transparent,
                            startY = center.y - radius * 0.88f,
                            endY = center.y,
                        ),
                        topLeft = Offset(center.x - radius * 0.62f, center.y - radius * 0.84f),
                        size = Size(radius * 1.24f, radius * 0.68f),
                    )
                }
                drawCircle(
                    brush = Brush.linearGradient(
                        0.0f to lerp(tint, colors.specularHighlight, 0.42f).copy(alpha = 0.56f),
                        1.0f to Color.Black.copy(alpha = 0.24f),
                        start = Offset.Zero,
                        end = Offset(size.width, size.height),
                    ),
                    radius = (radius - 0.5.dp.toPx()).coerceAtLeast(1f),
                    center = center,
                    style = Stroke(width = 0.9.dp.toPx()),
                )
            }
            .clip(CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(19.dp))
    }
}

/** A row that opens another screen or dialog, with tactile 3D ceramic press and sculpted leading icon medallion. */
@Composable
fun SettingsNavigationRow(
    title: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    summary: String? = null,
    icon: ImageVector? = null,
    iconTint: Color = AetherTheme.colors.accent,
    showChevron: Boolean = true,
    enabled: Boolean = true,
    customActions: ImmutableList<CustomAccessibilityAction> = persistentListOf(),
) {
    val colors = AetherTheme.colors
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = rowMinHeight())
            .aetherTactilePress(
                enabled = enabled,
                spec = NavRowTactileSpec,
                causticColor = colors.specularHighlight,
            )
            .clickable(
                enabled = enabled,
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                role = Role.Button,
                onClick = onClick,
            )
            .then(if (customActions.isEmpty()) Modifier else Modifier.semantics { this.customActions = customActions })
            .padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        LeadingIcon(icon, iconTint)
        RowTexts(title, summary)
        if (showChevron) {
            Icon(
                imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                contentDescription = null,
                tint = colors.inkTertiary,
            )
        }
    }
}

/**
 * A row whose whole surface toggles a 3D [AetherCrystalSwitch]; exposes `Role.Switch` and an explicit on/off
 * state description on the full row while pruning inner duplicate semantics.
 */
@Composable
fun SettingsSwitchRow(
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    summary: String? = null,
    icon: ImageVector? = null,
    enabled: Boolean = true,
) {
    val state = stringResource(if (checked) R.string.settings_state_on else R.string.settings_state_off)
    val colors = AetherTheme.colors
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = rowMinHeight())
            .aetherTactilePress(
                enabled = enabled,
                spec = SwitchRowTactileSpec,
                causticColor = colors.causticGlow,
            )
            .toggleable(
                value = checked,
                enabled = enabled,
                role = Role.Switch,
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onValueChange = onCheckedChange,
            )
            .semantics { stateDescription = state }
            .padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        LeadingIcon(icon, colors.accent)
        RowTexts(title, summary)
        Box(modifier = Modifier.clearAndSetSemantics {}) {
            CompositionLocalProvider(
                LocalAetherHaptics provides NoOpAetherHaptics,
                LocalAetherSoundEffects provides NoOpAetherSoundEffects,
            ) {
                AetherCrystalSwitch(
                    checked = checked,
                    onCheckedChange = onCheckedChange,
                    enabled = enabled,
                )
            }
        }
    }
}

/** One option of a single-choice group (place inside a `selectableGroup()` container) with a 3D turquoise gem bead. */
@Composable
fun SettingsRadioRow(
    label: String,
    selected: Boolean,
    onSelect: () -> Unit,
    modifier: Modifier = Modifier,
    summary: String? = null,
) {
    val colors = AetherTheme.colors
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = rowMinHeight())
            .aetherTactilePress(
                enabled = true,
                spec = RadioRowTactileSpec,
                causticColor = colors.causticGlow,
            )
            .selectable(
                selected = selected,
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                role = Role.RadioButton,
                onClick = onSelect,
            )
            .padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        CrystalRadioGem(selected = selected)
        RowTexts(label, summary)
    }
}

/** Sculpted 3D Nishapur turquoise cabochon radio bead seated inside a carved ceramic well. */
@Composable
private fun CrystalRadioGem(selected: Boolean) {
    val colors = AetherTheme.colors
    val eco = AetherTheme.ecoMode
    val highContrast = LocalAetherHighContrast.current || LocalSettingsVisuals.current.highContrastOutlines
    Canvas(modifier = Modifier.size(22.dp)) {
        val radius = size.minDimension / 2f
        val center = Offset(size.width / 2f, size.height / 2f)
        val wellColor = if (colors.isDark) lerp(colors.canvas, colors.surface, 0.4f) else lerp(colors.surface, colors.hairline, 0.35f)
        drawCircle(color = wellColor, radius = radius, center = center)

        val ringColor = when {
            highContrast -> colors.ink
            selected -> colors.specularHighlight
            else -> colors.hairline
        }
        val ringWidth = if (selected || highContrast) 1.5.dp.toPx() else 1.dp.toPx()
        drawCircle(
            color = ringColor,
            radius = (radius - ringWidth / 2f).coerceAtLeast(1f),
            center = center,
            style = Stroke(width = ringWidth),
        )

        if (selected) {
            if (!eco) {
                drawCircle(
                    brush = Brush.radialGradient(
                        0.0f to colors.causticGlow.copy(alpha = 0.42f),
                        0.65f to colors.causticGlow.copy(alpha = 0.12f),
                        1.0f to Color.Transparent,
                        center = center,
                        radius = radius * 1.35f,
                    ),
                    radius = radius * 1.35f,
                    center = center,
                )
            }
            val beadRadius = radius * 0.56f
            drawCircle(
                brush = Brush.radialGradient(
                    0.0f to lerp(colors.causticGlow, Color.White, 0.46f),
                    0.55f to colors.accent,
                    1.0f to colors.outgoingBubbleStart,
                    center = Offset(center.x - beadRadius * 0.25f, center.y - beadRadius * 0.28f),
                    radius = beadRadius * 1.45f,
                ),
                radius = beadRadius,
                center = center,
            )
            if (!eco) {
                drawCircle(
                    color = Color.White.copy(alpha = 0.72f),
                    radius = (beadRadius * 0.26f).coerceAtLeast(0.8f),
                    center = Offset(center.x - beadRadius * 0.28f, center.y - beadRadius * 0.30f),
                )
            }
        }
    }
}

/** Labelled recessed optical-crystal slider; [valueLabel] is both shown and announced as the state description. */
@Composable
fun SettingsSliderRow(
    title: String,
    value: Float,
    onValueChange: (Float) -> Unit,
    valueRange: ClosedFloatingPointRange<Float>,
    valueLabel: String,
    modifier: Modifier = Modifier,
    steps: Int = 0,
    onValueChangeFinished: (() -> Unit)? = null,
) {
    val colors = AetherTheme.colors
    val readoutColor = if (colors.isDark) colors.specularHighlight else colors.accent
    Column(modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, style = AetherTheme.typography.bodyEmphasis, color = colors.ink, modifier = Modifier.weight(1f))
            Text(valueLabel, style = AetherTheme.typography.telemetry, color = readoutColor)
        }
        AetherCrystalSlider(
            value = value,
            onValueChange = onValueChange,
            valueRange = valueRange,
            steps = steps,
            onValueChangeFinished = onValueChangeFinished,
            modifier = Modifier
                .fillMaxWidth()
                .settingsTouchTarget()
                .semantics {
                    contentDescription = title
                    stateDescription = valueLabel
                },
        )
    }
}

/** Static label/value pair (e.g. a status). Merged into one announcement; stacks vertically at large font scales. */
@Composable
fun SettingsInfoRow(title: String, value: String, modifier: Modifier = Modifier, valueColor: Color = AetherTheme.colors.inkSecondary) {
    val announcement = "$title, $value"
    val baseModifier = modifier
        .fillMaxWidth()
        .heightIn(min = rowMinHeight())
        .clearAndSetSemantics { contentDescription = announcement }
        .padding(horizontal = 16.dp, vertical = 8.dp)
    if (LocalDensity.current.fontScale >= LARGE_FONT_SCALE) {
        Column(modifier = baseModifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, style = AetherTheme.typography.bodyEmphasis, color = AetherTheme.colors.ink)
            Text(value, style = AetherTheme.typography.body, color = valueColor)
        }
    } else {
        Row(
            modifier = baseModifier,
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(title, style = AetherTheme.typography.bodyEmphasis, color = AetherTheme.colors.ink, modifier = Modifier.weight(1f))
            Text(value, style = AetherTheme.typography.body, color = valueColor)
        }
    }
}

private const val LARGE_FONT_SCALE = 1.5f

/** Primary hand-cut Nishapur turquoise optical-crystal button respecting the active minimum touch target. */
@Composable
fun SettingsPrimaryButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true) {
    AetherCrystalButton(
        text = text,
        onClick = onClick,
        modifier = modifier.settingsTouchTarget(),
        enabled = enabled,
    )
}

/** Secondary carved matte ceramic button with brushed champagne-gold rim respecting the active minimum touch target. */
@Composable
fun SettingsSecondaryButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true) {
    AetherSecondaryCeramicButton(
        text = text,
        onClick = onClick,
        modifier = modifier.settingsTouchTarget(),
        enabled = enabled,
    )
}

/** Stable test tags shared by UI and screenshot tests. */
object SettingsTestTags {
    const val LIST = "settings-list"
    const val BACK = "settings-back"
}

/**
 * Text field with its label rendered as a separate caption: Material's floating label interpolates between the
 * Material type scale entries, which the Aether type ramp defines with mixed sp/em letter spacing.
 */
@Composable
fun SettingsTextField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    singleLine: Boolean = true,
    isError: Boolean = false,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    textStyle: TextStyle = AetherTheme.typography.body,
    fieldTag: String = "",
) {
    val colors = AetherTheme.colors
    val containerColor = if (colors.isDark) colors.canvas.copy(alpha = 0.56f) else colors.canvas.copy(alpha = 0.72f)
    Column(modifier) {
        Text(label, style = AetherTheme.typography.labelSmall, color = colors.inkSecondary, modifier = Modifier.padding(bottom = 6.dp))
        OutlinedTextField(
            value = value,
            onValueChange = onValueChange,
            singleLine = singleLine,
            isError = isError,
            shape = FieldShape,
            keyboardOptions = keyboardOptions,
            visualTransformation = visualTransformation,
            textStyle = textStyle.copy(color = colors.ink),
            colors = OutlinedTextFieldDefaults.colors(
                focusedContainerColor = containerColor,
                unfocusedContainerColor = containerColor,
                errorContainerColor = containerColor,
                focusedBorderColor = colors.accent,
                unfocusedBorderColor = colors.hairline,
                errorBorderColor = colors.error,
                cursorColor = colors.accent,
            ),
            modifier = Modifier.fillMaxWidth().testTag(fieldTag).semantics { contentDescription = label },
        )
    }
}
