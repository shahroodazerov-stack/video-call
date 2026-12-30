package com.aether.feature.settings.notifications

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.aether.core.database.prefs.VibrationPattern
import com.aether.core.designsystem.controls.AetherChip
import com.aether.core.designsystem.controls.AetherDialog
import com.aether.core.designsystem.controls.AetherIconButton
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.icon.image
import com.aether.core.designsystem.matter.MatterShape
import com.aether.core.designsystem.matter.drawMatter
import com.aether.core.designsystem.matter.matter
import com.aether.core.designsystem.matter.rememberStudioLight
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.feature.settings.R
import com.aether.feature.settings.ui.SettingsPrimaryButton
import com.aether.feature.settings.ui.SettingsSecondaryButton
import com.aether.feature.settings.ui.SettingsSliderRow
import com.aether.feature.settings.ui.settingsTouchTarget
import kotlin.math.roundToInt

/** One buzz followed by a pause. */
data class Pulse(val onMillis: Long, val gapMillis: Long)

/** Conversions between the `[delay, on, off, on, …]` waveform and editable pulses. */
object PatternMath {
    const val MIN_PULSE = 20L
    const val MAX_PULSE = 1_000L
    const val MAX_GAP = 1_000L
    const val MAX_PULSES = 7

    fun pulses(pattern: VibrationPattern): List<Pulse> {
        val body = pattern.timings.drop(1)
        return body.chunked(2).filter { it.first() > 0 }.map { Pulse(it[0], it.getOrElse(1) { 0L }) }
    }

    fun fromPulses(pulses: List<Pulse>): VibrationPattern {
        if (pulses.isEmpty()) return VibrationPattern(emptyList())
        val timings = mutableListOf(0L)
        pulses.take(MAX_PULSES).forEachIndexed { index, pulse ->
            timings += pulse.onMillis.coerceIn(MIN_PULSE, MAX_PULSE)
            if (index < pulses.lastIndex) timings += pulse.gapMillis.coerceIn(0L, MAX_GAP)
        }
        return VibrationPattern(timings).sanitized()
    }

    fun addPulse(pulses: List<Pulse>): List<Pulse> =
        if (pulses.size >= MAX_PULSES) pulses else pulses + Pulse(DEFAULT_PULSE, DEFAULT_GAP)

    private const val DEFAULT_PULSE = 150L
    private const val DEFAULT_GAP = 120L
}

/** Named starting points offered above the editor. */
internal enum class PatternPreset(val pattern: VibrationPattern) {
    Default(VibrationPattern.DEFAULT),
    Short(VibrationPattern.SHORT),
    Long(VibrationPattern.LONG),
    Heartbeat(VibrationPattern.HEARTBEAT),
    Off(VibrationPattern(emptyList())),
}

private fun PatternPreset.labelRes() = when (this) {
    PatternPreset.Default -> R.string.settings_vibration_default
    PatternPreset.Short -> R.string.settings_vibration_short
    PatternPreset.Long -> R.string.settings_vibration_long
    PatternPreset.Heartbeat -> R.string.settings_vibration_heartbeat
    PatternPreset.Off -> R.string.settings_vibration_off
}

@Composable
internal fun vibrationSummary(pattern: VibrationPattern): String {
    val preset = PatternPreset.entries.firstOrNull { it.pattern == pattern }
    return if (preset != null) {
        stringResource(preset.labelRes())
    } else {
        val count = PatternMath.pulses(pattern).size
        pluralStringResource(R.plurals.settings_vibration_custom, count, count)
    }
}

/** Dialog editor: presets, a drawn timeline, per-pulse length/gap sliders, preview and save. */
@Composable
fun VibrationPatternDialog(
    initial: VibrationPattern,
    onPreview: (VibrationPattern) -> Unit,
    onSave: (VibrationPattern) -> Unit,
    onDismiss: () -> Unit,
) {
    var pulses by remember(initial) { mutableStateOf(PatternMath.pulses(initial)) }
    val pattern = PatternMath.fromPulses(pulses)
    AetherDialog(
        onDismissRequest = onDismiss,
        title = { Text(
            stringResource(R.string.settings_vibration_editor_title),
            style = AetherTheme.typography.title,
            color = AetherTheme.colors.ink,
        ) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    PatternPreset.entries.forEach { preset ->
                        AetherChip(
                            label = stringResource(preset.labelRes()),
                            selected = pattern == preset.pattern,
                            onClick = { pulses = PatternMath.pulses(preset.pattern) },
                            role = Role.RadioButton,
                        )
                    }
                }
                PatternTimeline(pattern)
                pulses.forEachIndexed { index, pulse ->
                    PulseEditor(
                        index = index,
                        pulse = pulse,
                        isLast = index == pulses.lastIndex,
                        onChange = { updated -> pulses = pulses.toMutableList().also { it[index] = updated } },
                        onRemove = { pulses = pulses.toMutableList().also { it.removeAt(index) } },
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SettingsSecondaryButton(
                        text = stringResource(R.string.settings_vibration_add_pulse),
                        onClick = { pulses = PatternMath.addPulse(pulses) },
                        enabled = pulses.size < PatternMath.MAX_PULSES,
                        modifier = Modifier.testTag(VIBRATION_ADD_TAG),
                    )
                    SettingsSecondaryButton(
                        text = stringResource(R.string.settings_vibration_preview),
                        onClick = { onPreview(pattern) },
                        enabled = pulses.isNotEmpty(),
                    )
                }
            }
        },
        confirmButton = {
            SettingsPrimaryButton(
                text = stringResource(R.string.settings_action_save),
                onClick = { onSave(pattern) },
                modifier = Modifier.testTag(VIBRATION_SAVE_TAG),
            )
        },
        dismissButton = { SettingsSecondaryButton(text = stringResource(R.string.settings_action_cancel), onClick = onDismiss) },
    )
}

@Composable
private fun PulseEditor(index: Int, pulse: Pulse, isLast: Boolean, onChange: (Pulse) -> Unit, onRemove: () -> Unit) {
    Column(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                stringResource(R.string.settings_vibration_pulse_number, index + 1),
                style = AetherTheme.typography.label,
                color = AetherTheme.colors.ink,
                modifier = Modifier.weight(1f),
            )
            AetherIconButton(onClick = onRemove, modifier = Modifier.settingsTouchTarget()) {
                Icon(
                    AetherIcon.Delete.image,
                    contentDescription = stringResource(R.string.settings_vibration_remove_pulse, index + 1),
                )
            }
        }
        SettingsSliderRow(
            title = stringResource(R.string.settings_vibration_pulse_length),
            value = pulse.onMillis.toFloat(),
            onValueChange = { onChange(pulse.copy(onMillis = it.roundToInt().toLong())) },
            valueRange = PatternMath.MIN_PULSE.toFloat()..PatternMath.MAX_PULSE.toFloat(),
            valueLabel = stringResource(R.string.settings_value_ms, pulse.onMillis),
        )
        if (!isLast) {
            SettingsSliderRow(
                title = stringResource(R.string.settings_vibration_pause_length),
                value = pulse.gapMillis.toFloat(),
                onValueChange = { onChange(pulse.copy(gapMillis = it.roundToInt().toLong())) },
                valueRange = 0f..PatternMath.MAX_GAP.toFloat(),
                valueLabel = stringResource(R.string.settings_value_ms, pulse.gapMillis),
            )
        }
    }
}

/** The pattern lying in a groove: every buzz is a pill as long as it lasts. Mirrored in RTL like reading order. */
@Composable
private fun PatternTimeline(pattern: VibrationPattern) {
    val matter = AetherTheme.matter
    val light = rememberStudioLight()
    val totalMillis = pattern.totalMillis
    val description = pluralStringResource(R.plurals.settings_vibration_timeline_description, totalMillis.toInt(), totalMillis)
    Spacer(
        Modifier
            .fillMaxWidth()
            .height(44.dp)
            .semantics { contentDescription = description }
            .matter(matter.well, MatterShape.Capsule)
            .padding(5.dp)
            .drawBehind {
                val total = VibrationPattern.MAX_TOTAL_MILLIS.toFloat()
                var cursor = 0L
                pattern.timings.forEachIndexed { index, millis ->
                    if (index % 2 == 1 && millis > 0) {
                        val start = cursor / total * size.width
                        val width = (millis / total * size.width).coerceAtLeast(6.dp.toPx())
                        val x = if (layoutDirection == LayoutDirection.Rtl) size.width - start - width else start
                        drawMatter(matter.mine, MatterShape.Capsule, light, Offset(x, 0f), Size(width, size.height))
                    }
                    cursor += millis
                }
            },
    )
}

const val VIBRATION_ADD_TAG = "vibration-add-pulse"
const val VIBRATION_SAVE_TAG = "vibration-save"
