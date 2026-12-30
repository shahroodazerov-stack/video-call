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
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.controls.AetherButton
import com.aether.core.designsystem.controls.AetherPebble
import com.aether.core.designsystem.controls.AetherQuietButton
import com.aether.core.designsystem.controls.AetherRow
import com.aether.core.designsystem.controls.AetherSlider
import com.aether.core.designsystem.controls.AetherSwitch
import com.aether.core.designsystem.controls.AetherTextButton
import com.aether.core.designsystem.controls.AetherTextField
import com.aether.core.designsystem.controls.AetherTray
import com.aether.core.designsystem.controls.IconBead
import com.aether.core.designsystem.controls.LocalAetherHighContrast
import com.aether.core.designsystem.controls.SectionTitle
import com.aether.core.designsystem.controls.SelectionBead
import com.aether.core.designsystem.haptics.LocalAetherHaptics
import com.aether.core.designsystem.haptics.NoOpAetherHaptics
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.icon.image
import com.aether.core.designsystem.matter.MatterShape
import com.aether.core.designsystem.matter.squish
import com.aether.core.designsystem.scaffold.AetherPage
import com.aether.core.designsystem.scaffold.AetherScaffold
import com.aether.core.designsystem.tactile.LocalAetherSoundEffects
import com.aether.core.designsystem.tactile.NoOpAetherSoundEffects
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

/** Row height: never below the comfortable 60dp list height nor the active touch target. */
@Composable
private fun rowMinHeight(): Dp = maxOf(RowMinHeight, LocalSettingsVisuals.current.minTouchTarget)

private val RowMinHeight = 60.dp

/** A page of settings: words on the bare canvas under large lettering, with everything it shows in one lazy list. */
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
        AetherPage(
            title = title,
            onBack = onBack,
            subtitle = subtitle,
            modifier = modifier,
            listModifier = Modifier.testTag(SettingsTestTags.LIST),
            backModifier = Modifier.testTag(SettingsTestTags.BACK),
            spacing = 14.dp,
            overlay = overlay,
            content = content,
        )
    }
}

/** Rows that belong together, named above and explained below. Space keeps them apart, not a box. */
@Composable
fun SettingsSection(
    title: String?,
    modifier: Modifier = Modifier,
    footer: String? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(modifier.fillMaxWidth()) {
        if (title != null) SectionTitle(title)
        content()
        if (footer != null) {
            Text(
                text = footer,
                style = AetherTheme.typography.bodySmall,
                color = AetherTheme.colors.inkSecondary,
                modifier = Modifier.padding(start = 18.dp, top = 6.dp, end = 18.dp),
            )
        }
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
    danger: Boolean = false,
    showChevron: Boolean = true,
    enabled: Boolean = true,
    customActions: ImmutableList<CustomAccessibilityAction> = persistentListOf(),
) {
    val colors = AetherTheme.colors
    AetherRow(
        title = title,
        subtitle = summary,
        onClick = onClick,
        enabled = enabled,
        titleColor = if (danger) colors.error else colors.ink,
        leading = icon?.let { { IconBead(it, tint = if (danger) colors.error else colors.onControl) } },
        trailing = if (showChevron) ({ Chevron() }) else null,
        modifier = modifier
            .heightIn(min = rowMinHeight())
            .then(if (customActions.isEmpty()) Modifier else Modifier.semantics { this.customActions = customActions }),
    )
}

@Composable
private fun Chevron() {
    Icon(
        imageVector = AetherIcon.Next.image,
        contentDescription = null,
        tint = AetherTheme.colors.inkTertiary,
        modifier = Modifier.size(18.dp),
    )
}

/** A row whose whole surface throws the switch; the state is spoken once, by the row. */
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
    AetherRow(
        title = title,
        subtitle = summary,
        onClick = { onCheckedChange(!checked) },
        enabled = enabled,
        checked = checked,
        role = Role.Switch,
        leading = icon?.let { { IconBead(it) } },
        trailing = { AetherSwitch(checked = checked, onCheckedChange = null, enabled = enabled) },
        modifier = modifier.heightIn(min = rowMinHeight()).semantics { stateDescription = state },
    )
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
    AetherRow(
        title = label,
        subtitle = summary,
        onClick = onSelect,
        checked = selected,
        role = Role.RadioButton,
        trailing = { SelectionBead(selected) },
        modifier = modifier.heightIn(min = rowMinHeight()),
    )
}

/** A slider with its name and value; [valueLabel] is both shown and announced as the state description. */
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
    Column(modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, style = AetherTheme.typography.bodyEmphasis, color = colors.ink, modifier = Modifier.weight(1f))
            Text(valueLabel, style = AetherTheme.typography.body, color = colors.inkSecondary)
        }
        AetherSlider(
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
        .heightIn(min = InfoMinHeight)
        .clearAndSetSemantics { contentDescription = announcement }
        .padding(horizontal = 18.dp, vertical = 6.dp)
    if (LocalDensity.current.fontScale >= LARGE_FONT_SCALE) {
        Column(modifier = baseModifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, style = AetherTheme.typography.body, color = AetherTheme.colors.ink)
            Text(value, style = AetherTheme.typography.body, color = valueColor)
        }
    } else {
        Row(
            modifier = baseModifier,
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(title, style = AetherTheme.typography.body, color = AetherTheme.colors.ink, modifier = Modifier.weight(1f))
            Text(value, style = AetherTheme.typography.body, color = valueColor, textAlign = TextAlign.End, modifier = Modifier.weight(1f, false))
        }
    }
}

/** A remark on the page itself: an explanation, or that there is nothing here. */
@Composable
fun SettingsNote(text: String, modifier: Modifier = Modifier, color: Color = AetherTheme.colors.inkSecondary) {
    Text(
        text,
        style = AetherTheme.typography.body,
        color = color,
        modifier = modifier.padding(horizontal = 18.dp, vertical = 8.dp),
    )
}

/** Something that just happened, on a raised slab, until it is dismissed. */
@Composable
fun SettingsNotice(text: String, onDismiss: () -> Unit, modifier: Modifier = Modifier, textTag: String = "", failed: Boolean = false) {
    AetherTray(
        modifier = modifier.padding(horizontal = 14.dp).fillMaxWidth(),
        shape = MatterShape.Field,
        matter = AetherTheme.matter.raised,
    ) {
        Row(
            Modifier.semantics { liveRegion = LiveRegionMode.Polite }.padding(start = 18.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text,
                style = AetherTheme.typography.body,
                color = if (failed) AetherTheme.colors.error else AetherTheme.colors.ink,
                modifier = Modifier.weight(1f).testTag(textTag),
            )
            AetherTextButton(onClick = onDismiss) { Text(stringResource(R.string.settings_action_dismiss)) }
        }
    }
}

/** The margin that whatever is not a row keeps from the edge of the page. */
val SettingsMargin: Dp = 18.dp
private val InfoMinHeight = 44.dp
private const val LARGE_FONT_SCALE = 1.5f

/** What the page is for. */
@Composable
fun SettingsPrimaryButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true) {
    AetherButton(text = text, onClick = onClick, modifier = modifier.settingsTouchTarget(), enabled = enabled)
}

/** What one could also do. */
@Composable
fun SettingsSecondaryButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true) {
    AetherQuietButton(text = text, onClick = onClick, modifier = modifier.settingsTouchTarget(), enabled = enabled)
}

/** Stable test tags shared by UI and screenshot tests. */
object SettingsTestTags {
    const val LIST = "settings-list"
    const val BACK = "settings-back"
}

/** A well to write in, named above. */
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
    Box(modifier) {
        AetherTextField(
            value = value,
            onValueChange = onValueChange,
            label = label,
            singleLine = singleLine,
            isError = isError,
            keyboardOptions = keyboardOptions,
            visualTransformation = visualTransformation,
            textStyle = textStyle,
            modifier = Modifier.fillMaxWidth().testTag(fieldTag).semantics { contentDescription = label },
        )
    }
}
