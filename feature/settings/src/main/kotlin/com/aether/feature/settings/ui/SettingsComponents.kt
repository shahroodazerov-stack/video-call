package com.aether.feature.settings.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.glass.AetherGlassSurface
import com.aether.core.designsystem.scaffold.AetherScaffold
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

private val SectionShape = RoundedCornerShape(24.dp)
private val RowMinHeight = 56.dp

/** Border used by cards: a hairline normally, a 2dp ink outline when high-contrast outlines are on. */
@Composable
fun settingsBorder(): BorderStroke {
    val colors = AetherTheme.colors
    return if (LocalSettingsVisuals.current.highContrastOutlines) BorderStroke(2.dp, colors.ink) else BorderStroke(1.dp, colors.hairline)
}

/**
 * Edge-to-edge settings screen: glass top bar with a back button, scrolling content on the canvas. [content] is a
 * [LazyListScope] so long lists stay virtualised.
 */
@Composable
fun SettingsScreenScaffold(
    title: String,
    onBack: (() -> Unit)?,
    modifier: Modifier = Modifier,
    overlay: @Composable () -> Unit = {},
    content: LazyListScope.() -> Unit,
) {
    AetherScaffold(
        modifier = modifier.fillMaxSize(),
        topBar = { SettingsTopBar(title = title, onBack = onBack) },
        overlay = overlay,
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().testTag(SettingsTestTags.LIST),
            contentPadding = PaddingValues(
                start = 16.dp,
                end = 16.dp,
                top = padding.calculateTopPadding() + 8.dp,
                bottom = padding.calculateBottomPadding() + 24.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(16.dp),
            content = content,
        )
    }
}

@Composable
fun SettingsTopBar(title: String, onBack: (() -> Unit)?) {
    AetherGlassSurface(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
        shape = RoundedCornerShape(28.dp),
        border = if (LocalSettingsVisuals.current.highContrastOutlines) AetherTheme.colors.ink else null,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (onBack != null) {
                IconButton(onClick = onBack, modifier = Modifier.settingsTouchTarget().testTag(SettingsTestTags.BACK)) {
                    Icon(
                        Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = stringResource(R.string.settings_navigate_back),
                        tint = AetherTheme.colors.ink,
                    )
                }
            } else {
                Spacer(Modifier.width(12.dp))
            }
            Text(
                text = title,
                style = AetherTheme.typography.title,
                color = AetherTheme.colors.ink,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f).padding(horizontal = 8.dp).semantics { heading() },
            )
        }
    }
}

/** Rounded card grouping related rows under an optional heading and footer. */
@Composable
fun SettingsSection(
    title: String?,
    modifier: Modifier = Modifier,
    footer: String? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val colors = AetherTheme.colors
    Column(modifier.fillMaxWidth()) {
        if (title != null) {
            Text(
                text = title,
                style = AetherTheme.typography.label,
                color = colors.accent,
                modifier = Modifier.padding(start = 8.dp, bottom = 8.dp, end = 8.dp).semantics { heading() },
            )
        }
        Column(
            Modifier
                .fillMaxWidth()
                .clip(SectionShape)
                .background(colors.surface)
                .border(settingsBorder(), SectionShape)
                .padding(vertical = 4.dp),
            content = content,
        )
        if (footer != null) {
            Text(
                text = footer,
                style = AetherTheme.typography.bodySmall,
                color = colors.inkSecondary,
                modifier = Modifier.padding(start = 8.dp, top = 8.dp, end = 8.dp),
            )
        }
    }
}

@Composable
private fun RowScope.RowTexts(title: String, summary: String?) {
    Column(Modifier.weight(1f).padding(vertical = 10.dp)) {
        Text(title, style = AetherTheme.typography.bodyEmphasis, color = AetherTheme.colors.ink)
        if (summary != null) {
            Text(summary, style = AetherTheme.typography.bodySmall, color = AetherTheme.colors.inkSecondary)
        }
    }
}

@Composable
private fun LeadingIcon(icon: ImageVector?, tint: Color) {
    if (icon == null) return
    Box(
        Modifier.size(36.dp).clip(CircleShape).background(tint.copy(alpha = 0.14f)),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(20.dp))
    }
}

/** A row that opens another screen or dialog. */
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
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = rowMinHeight())
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .then(if (customActions.isEmpty()) Modifier else Modifier.semantics { this.customActions = customActions })
            .padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        LeadingIcon(icon, iconTint)
        RowTexts(title, summary)
        if (showChevron) {
            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null, tint = AetherTheme.colors.inkTertiary)
        }
    }
}

/** A row whose whole surface toggles a switch; exposes `Role.Switch` and an explicit on/off state description. */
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
            .toggleable(value = checked, enabled = enabled, role = Role.Switch, onValueChange = onCheckedChange)
            .semantics { stateDescription = state }
            .padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        LeadingIcon(icon, colors.accent)
        RowTexts(title, summary)
        Switch(
            checked = checked,
            onCheckedChange = null,
            enabled = enabled,
            colors = SwitchDefaults.colors(
                checkedTrackColor = colors.accent,
                checkedThumbColor = colors.onAccent,
                uncheckedBorderColor = if (LocalSettingsVisuals.current.highContrastOutlines) colors.ink else colors.inkTertiary,
            ),
        )
    }
}

/** One option of a single-choice group (place inside a `selectableGroup()` container). */
@Composable
fun SettingsRadioRow(
    label: String,
    selected: Boolean,
    onSelect: () -> Unit,
    modifier: Modifier = Modifier,
    summary: String? = null,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = rowMinHeight())
            .selectable(selected = selected, role = Role.RadioButton, onClick = onSelect)
            .padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        RadioButton(
            selected = selected,
            onClick = null,
            colors = RadioButtonDefaults.colors(selectedColor = AetherTheme.colors.accent),
        )
        RowTexts(label, summary)
    }
}

/** Labelled slider; [valueLabel] is both shown and announced as the state description. */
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
    Column(modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(title, style = AetherTheme.typography.bodyEmphasis, color = colors.ink, modifier = Modifier.weight(1f))
            Text(valueLabel, style = AetherTheme.typography.telemetry, color = colors.inkSecondary)
        }
        Slider(
            value = value,
            onValueChange = onValueChange,
            valueRange = valueRange,
            steps = steps,
            onValueChangeFinished = onValueChangeFinished,
            colors = SliderDefaults.colors(thumbColor = colors.accent, activeTrackColor = colors.accent),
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

/** Primary pill button in the accent colour with a 48dp minimum height. */
@Composable
fun SettingsPrimaryButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true) {
    val colors = AetherTheme.colors
    val shape = RoundedCornerShape(24.dp)
    Box(
        modifier = modifier
            .settingsTouchTarget()
            .clip(shape)
            .background(if (enabled) colors.accent else colors.inkTertiary.copy(alpha = 0.3f))
            .then(if (LocalSettingsVisuals.current.highContrastOutlines) Modifier.border(2.dp, colors.ink, shape) else Modifier)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 20.dp, vertical = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, style = AetherTheme.typography.label, color = if (enabled) colors.onAccent else colors.inkSecondary)
    }
}

/** Secondary outlined pill button. */
@Composable
fun SettingsSecondaryButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true) {
    val colors = AetherTheme.colors
    val shape = RoundedCornerShape(24.dp)
    val outline = settingsBorder()
    Box(
        modifier = modifier
            .settingsTouchTarget()
            .clip(shape)
            .border(outline, shape)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 20.dp, vertical = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, style = AetherTheme.typography.label, color = if (enabled) colors.ink else colors.inkTertiary)
    }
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
    keyboardOptions: androidx.compose.foundation.text.KeyboardOptions = androidx.compose.foundation.text.KeyboardOptions.Default,
    singleLine: Boolean = true,
    isError: Boolean = false,
    visualTransformation: androidx.compose.ui.text.input.VisualTransformation = androidx.compose.ui.text.input.VisualTransformation.None,
    textStyle: androidx.compose.ui.text.TextStyle = AetherTheme.typography.body,
    fieldTag: String = "",
) {
    val colors = AetherTheme.colors
    Column(modifier) {
        Text(label, style = AetherTheme.typography.labelSmall, color = colors.inkSecondary, modifier = Modifier.padding(bottom = 4.dp))
        androidx.compose.material3.OutlinedTextField(
            value = value,
            onValueChange = onValueChange,
            singleLine = singleLine,
            isError = isError,
            keyboardOptions = keyboardOptions,
            visualTransformation = visualTransformation,
            textStyle = textStyle.copy(color = colors.ink),
            modifier = Modifier.fillMaxWidth().testTag(fieldTag).semantics { contentDescription = label },
        )
    }
}
