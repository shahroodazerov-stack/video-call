package com.aether.feature.calls.active

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.icon.image
import com.aether.core.designsystem.sheet.AetherBottomSheet
import com.aether.core.designsystem.sheet.AetherSheetState
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.webrtc.audio.AudioRoute
import com.aether.core.webrtc.audio.ns.NoiseSuppressionMode
import com.aether.feature.calls.R
import com.aether.feature.calls.ui.CallGlyphIcon

/** Which bottom sheet of the 1:1 call screen is open. */
enum class CallSheet { NONE, ROUTES, TELEMETRY, NOISE }

@Composable
internal fun CallSheets(
    sheet: CallSheet,
    state: AetherSheetState,
    model: CallScreenUiModel,
    onDismiss: () -> Unit,
    onSelectRoute: (AudioRoute) -> Unit,
    onSelectNoise: (NoiseSuppressionMode) -> Unit,
) {
    if (sheet == CallSheet.NONE) return
    AetherBottomSheet(state = state, onDismissRequest = onDismiss, modifier = Modifier.testTag(CallTestTags.SHEET)) {
        when (sheet) {
            CallSheet.ROUTES -> RouteSheet(model, onSelectRoute)
            CallSheet.TELEMETRY -> TelemetrySheet(model)
            CallSheet.NOISE -> NoiseSheet(model.noiseMode, onSelectNoise)
            CallSheet.NONE -> Unit
        }
    }
}

@Composable
private fun SheetTitle(text: String) {
    Text(
        text = text,
        style = AetherTheme.typography.title,
        color = AetherTheme.colors.ink,
        modifier = Modifier.padding(horizontal = 24.dp, vertical = 12.dp).semantics { heading() },
    )
}

@Composable
private fun RouteSheet(model: CallScreenUiModel, onSelect: (AudioRoute) -> Unit) {
    SheetTitle(stringResource(R.string.call_route_title))
    model.audioRoutes.forEach { route ->
        val name = if (route == model.audioRoute && route == AudioRoute.BLUETOOTH) model.audioRouteName else null
        ChoiceRow(
            title = name ?: stringResource(routeLabel(route)),
            summary = null,
            selected = route == model.audioRoute,
            onClick = { onSelect(route) },
            leading = { CallGlyphIcon(routeGlyph(route), tint = AetherTheme.colors.ink) },
            tag = CallTestTags.route(route),
        )
    }
}

@Composable
private fun NoiseSheet(selected: NoiseSuppressionMode, onSelect: (NoiseSuppressionMode) -> Unit) {
    SheetTitle(stringResource(R.string.call_noise_title))
    NoiseSuppressionMode.entries.forEach { mode ->
        ChoiceRow(
            title = stringResource(noiseLabel(mode)),
            summary = stringResource(noiseSummary(mode)),
            selected = mode == selected,
            onClick = { onSelect(mode) },
            tag = CallTestTags.noise(mode),
        )
    }
    Spacer(Modifier.size(12.dp))
}

@Composable
private fun TelemetrySheet(model: CallScreenUiModel) {
    SheetTitle(stringResource(R.string.call_telemetry_title))
    val t = model.telemetry
    val unknown = stringResource(R.string.call_telemetry_unknown)
    Column(Modifier.padding(horizontal = 24.dp).testTag(CallTestTags.TELEMETRY), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        StatRow(stringResource(R.string.call_telemetry_audio_codec), t?.audioCodec ?: unknown)
        StatRow(stringResource(R.string.call_telemetry_video_codec), t?.videoCodec ?: unknown)
        StatRow(
            stringResource(R.string.call_telemetry_rtt),
            t?.roundTripTimeMs?.let { stringResource(R.string.call_telemetry_ms, it) } ?: unknown,
        )
        StatRow(
            stringResource(R.string.call_telemetry_loss),
            t?.let { stringResource(R.string.call_telemetry_percent, it.packetLossPercent) } ?: unknown,
        )
        StatRow(
            stringResource(R.string.call_telemetry_send),
            t?.let { stringResource(R.string.call_telemetry_kbps, it.sendKbps) } ?: unknown,
        )
        StatRow(
            stringResource(R.string.call_telemetry_receive),
            t?.let { stringResource(R.string.call_telemetry_kbps, it.receiveKbps) } ?: unknown,
        )
        StatRow(
            stringResource(R.string.call_telemetry_path),
            when (t?.relayed) {
                true -> stringResource(R.string.call_telemetry_relayed)
                false -> stringResource(R.string.call_telemetry_direct)
                null -> unknown
            },
        )
        Spacer(Modifier.size(16.dp))
    }
}

@Composable
private fun StatRow(label: String, value: String) {
    Row(Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}, verticalAlignment = Alignment.CenterVertically) {
        Text(label, style = AetherTheme.typography.body, color = AetherTheme.colors.inkSecondary, modifier = Modifier.weight(1f))
        Text(value, style = AetherTheme.typography.telemetry, color = AetherTheme.colors.ink)
    }
}

@Composable
private fun ChoiceRow(
    title: String,
    summary: String?,
    selected: Boolean,
    onClick: () -> Unit,
    tag: String,
    leading: (@Composable () -> Unit)? = null,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .selectable(selected = selected, role = Role.RadioButton, onClick = onClick)
            .testTag(tag)
            .padding(horizontal = 24.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        leading?.invoke()
        Column(Modifier.weight(1f)) {
            Text(title, style = AetherTheme.typography.bodyEmphasis, color = AetherTheme.colors.ink)
            if (summary != null) Text(summary, style = AetherTheme.typography.bodySmall, color = AetherTheme.colors.inkSecondary)
        }
        if (selected) {
            Icon(
                AetherIcon.Check.image,
                contentDescription = stringResource(R.string.call_route_selected),
                tint = AetherTheme.colors.accent,
            )
        }
    }
}

internal fun routeLabel(route: AudioRoute): Int = when (route) {
    AudioRoute.EARPIECE -> R.string.call_route_earpiece
    AudioRoute.SPEAKER -> R.string.call_route_speaker
    AudioRoute.WIRED_HEADSET -> R.string.call_route_wired
    AudioRoute.BLUETOOTH -> R.string.call_route_bluetooth
}

internal fun noiseLabel(mode: NoiseSuppressionMode): Int = when (mode) {
    NoiseSuppressionMode.STANDARD -> R.string.call_noise_standard
    NoiseSuppressionMode.VOICE_ISOLATION -> R.string.call_noise_voice_isolation
    NoiseSuppressionMode.STUDIO_WIDE -> R.string.call_noise_studio_wide
}

private fun noiseSummary(mode: NoiseSuppressionMode): Int = when (mode) {
    NoiseSuppressionMode.STANDARD -> R.string.call_noise_standard_summary
    NoiseSuppressionMode.VOICE_ISOLATION -> R.string.call_noise_voice_isolation_summary
    NoiseSuppressionMode.STUDIO_WIDE -> R.string.call_noise_studio_wide_summary
}

/** Next mode of the 1-tap noise chip: Standard → Voice Isolation → Studio Wide → Standard. */
fun NoiseSuppressionMode.next(): NoiseSuppressionMode = NoiseSuppressionMode.entries[(ordinal + 1) % NoiseSuppressionMode.entries.size]
