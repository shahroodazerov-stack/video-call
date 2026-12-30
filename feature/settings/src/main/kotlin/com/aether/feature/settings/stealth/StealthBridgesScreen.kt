package com.aether.feature.settings.stealth

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aether.core.database.prefs.EcoMode
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.network.stealth.BridgeMode
import com.aether.feature.settings.R
import com.aether.feature.settings.ui.SettingsInfoRow
import com.aether.feature.settings.ui.SettingsPrimaryButton
import com.aether.feature.settings.ui.SettingsRadioRow
import com.aether.feature.settings.ui.SettingsRowDivider
import com.aether.feature.settings.ui.SettingsScreenScaffold
import com.aether.feature.settings.ui.SettingsSecondaryButton
import com.aether.feature.settings.ui.SettingsSection
import com.aether.feature.settings.ui.SettingsSwitchRow
import com.aether.feature.settings.ui.SettingsTextField
import com.aether.feature.settings.ui.settingsTouchTarget
import kotlinx.collections.immutable.ImmutableList

@Composable
fun StealthBridgesRoute(onBack: () -> Unit, viewModel: StealthBridgesViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    StealthBridgesScreen(
        state = state,
        onToggleStealth = viewModel::setStealthEnabled,
        onToggleIranBlackout = viewModel::setIranBlackoutMode,
        onToggleSealedSender = viewModel::setUnauthenticatedSealedSender,
        onToggleKeepalive = viewModel::setForegroundKeepalive,
        onUriInputChange = viewModel::onUriInputChange,
        onImportBridge = viewModel::importBridge,
        onRemoveBridge = viewModel::removeBridge,
        onResetCooldowns = viewModel::resetCooldowns,
        onBack = onBack,
        onToggleTalkingHead = viewModel::setPreferTalkingHeadVideo,
        onToggleSemanticTts = viewModel::setAutoPlaySemanticTts,
        onToggleConstantCover = viewModel::setConstantCadenceCover,
        onSelectEcoMode = viewModel::setEcoMode,
    )
}

@Composable
@Suppress("LongParameterList")
fun StealthBridgesScreen(
    state: StealthBridgesUiState,
    onToggleStealth: (Boolean) -> Unit,
    onToggleIranBlackout: (Boolean) -> Unit,
    onToggleSealedSender: (Boolean) -> Unit,
    onToggleKeepalive: (Boolean) -> Unit,
    onUriInputChange: (String) -> Unit,
    onImportBridge: () -> Unit,
    onRemoveBridge: (id: String, uri: String) -> Unit,
    onResetCooldowns: () -> Unit,
    onBack: () -> Unit,
    onToggleTalkingHead: (Boolean) -> Unit = {},
    onToggleSemanticTts: (Boolean) -> Unit = {},
    onToggleConstantCover: (Boolean) -> Unit = {},
    onSelectEcoMode: (EcoMode) -> Unit = {},
) {
    SettingsScreenScaffold(title = stringResource(R.string.settings_stealth_title), onBack = onBack) {
        item(key = "modes") {
            StealthModesSection(
                state = state,
                onToggleIranBlackout = onToggleIranBlackout,
                onToggleStealth = onToggleStealth,
                onToggleSealedSender = onToggleSealedSender,
                onToggleKeepalive = onToggleKeepalive,
            )
        }
        item(key = "pool") {
            ConfiguredBridgesSection(
                bridges = state.bridges,
                onRemoveBridge = onRemoveBridge,
                onResetCooldowns = onResetCooldowns,
            )
        }
        item(key = "import") {
            ImportBridgeSection(
                state = state,
                onUriInputChange = onUriInputChange,
                onImportBridge = onImportBridge,
            )
        }
        item(key = "eco_mode") {
            EcoModeSection(
                selected = state.ecoMode,
                onSelect = onSelectEcoMode,
            )
        }
        item(key = "ultralow") {
            UltraLowCallingSection(
                state = state,
                onToggleTalkingHead = onToggleTalkingHead,
                onToggleSemanticTts = onToggleSemanticTts,
                onToggleConstantCover = onToggleConstantCover,
            )
        }
        item(key = "offline_packs") {
            OfflineAiPacksSection(state = state)
        }
    }
}

@Composable
private fun StealthModesSection(
    state: StealthBridgesUiState,
    onToggleIranBlackout: (Boolean) -> Unit,
    onToggleStealth: (Boolean) -> Unit,
    onToggleSealedSender: (Boolean) -> Unit,
    onToggleKeepalive: (Boolean) -> Unit,
) {
    SettingsSection(
        title = stringResource(R.string.settings_stealth_section_modes),
        footer = stringResource(R.string.settings_stealth_footer),
        icon = Icons.Filled.Lock,
    ) {
        SettingsSwitchRow(
            title = stringResource(R.string.settings_stealth_blackout_mode),
            summary = stringResource(R.string.settings_stealth_blackout_summary),
            icon = Icons.Filled.Warning,
            checked = state.iranBlackoutMode,
            onCheckedChange = onToggleIranBlackout,
            modifier = Modifier.testTag("stealth-blackout-toggle"),
        )
        SettingsRowDivider()
        SettingsSwitchRow(
            title = stringResource(R.string.settings_stealth_enable),
            summary = stringResource(R.string.settings_stealth_enable_summary),
            icon = Icons.Filled.Lock,
            checked = state.stealthEnabled,
            onCheckedChange = onToggleStealth,
            modifier = Modifier.testTag("stealth-enable-toggle"),
        )
        SettingsRowDivider()
        SettingsSwitchRow(
            title = stringResource(R.string.settings_stealth_sealed_sender),
            summary = stringResource(R.string.settings_stealth_sealed_summary),
            checked = state.unauthenticatedSealedSender,
            onCheckedChange = onToggleSealedSender,
            modifier = Modifier.testTag("stealth-sealed-toggle"),
        )
        SettingsRowDivider()
        SettingsSwitchRow(
            title = stringResource(R.string.settings_stealth_keepalive),
            summary = stringResource(R.string.settings_stealth_keepalive_summary),
            icon = Icons.Filled.Notifications,
            checked = state.foregroundKeepalive,
            onCheckedChange = onToggleKeepalive,
            modifier = Modifier.testTag("stealth-keepalive-toggle"),
        )
    }
}

@Composable
private fun ConfiguredBridgesSection(
    bridges: ImmutableList<BridgeItemUi>,
    onRemoveBridge: (id: String, uri: String) -> Unit,
    onResetCooldowns: () -> Unit,
) {
    SettingsSection(title = stringResource(R.string.settings_stealth_pool_title)) {
        if (bridges.isEmpty()) {
            SettingsInfoRow(
                title = stringResource(R.string.settings_stealth_pool_empty),
                value = stringResource(R.string.settings_stealth_pool_count, 0).toPersianDigits(),
            )
        } else {
            bridges.forEachIndexed { index, bridge ->
                if (index > 0) SettingsRowDivider()
                BridgePoolRow(
                    bridge = bridge,
                    onRemove = { onRemoveBridge(bridge.id, bridge.uri) },
                )
            }
            SettingsRowDivider()
            SettingsSecondaryButton(
                text = stringResource(R.string.settings_stealth_reset_cooldowns),
                onClick = onResetCooldowns,
                modifier = Modifier.fillMaxWidth().padding(16.dp).testTag("stealth-reset-cooldowns"),
            )
        }
    }
}

@Composable
private fun ImportBridgeSection(
    state: StealthBridgesUiState,
    onUriInputChange: (String) -> Unit,
    onImportBridge: () -> Unit,
) {
    SettingsSection(title = stringResource(R.string.settings_stealth_import_title)) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            SettingsTextField(
                value = state.uriInput,
                onValueChange = onUriInputChange,
                label = stringResource(R.string.settings_stealth_uri_label),
                isError = state.invalidUri,
                fieldTag = "stealth-uri-input",
            )
            if (state.invalidUri) {
                Text(
                    text = stringResource(R.string.settings_stealth_uri_invalid),
                    style = AetherTheme.typography.caption,
                    color = AetherTheme.colors.error,
                )
            }
            if (state.importedBridgeId != null) {
                Text(
                    text = stringResource(
                        R.string.settings_stealth_uri_imported,
                        stringResource(R.string.settings_stealth_hidden_route),
                    ),
                    style = AetherTheme.typography.caption,
                    color = AetherTheme.colors.accent,
                )
            }
            SettingsPrimaryButton(
                text = stringResource(R.string.settings_stealth_import_button),
                onClick = onImportBridge,
                enabled = state.uriInput.isNotBlank(),
                modifier = Modifier.fillMaxWidth().testTag("stealth-import-button"),
            )
        }
    }
}

@Composable
private fun EcoModeSection(selected: EcoMode, onSelect: (EcoMode) -> Unit) {
    SettingsSection(
        title = stringResource(R.string.settings_stealth_eco_section),
        footer = stringResource(R.string.settings_stealth_eco_footer),
    ) {
        Column(modifier = Modifier.selectableGroup()) {
            SettingsRadioRow(
                label = stringResource(R.string.settings_stealth_eco_auto),
                summary = stringResource(R.string.settings_stealth_eco_auto_summary),
                selected = selected == EcoMode.AUTO,
                onSelect = { onSelect(EcoMode.AUTO) },
                modifier = Modifier.testTag("stealth-eco-auto"),
            )
            SettingsRowDivider()
            SettingsRadioRow(
                label = stringResource(R.string.settings_stealth_eco_on),
                summary = stringResource(R.string.settings_stealth_eco_on_summary),
                selected = selected == EcoMode.ON,
                onSelect = { onSelect(EcoMode.ON) },
                modifier = Modifier.testTag("stealth-eco-on"),
            )
            SettingsRowDivider()
            SettingsRadioRow(
                label = stringResource(R.string.settings_stealth_eco_off),
                summary = stringResource(R.string.settings_stealth_eco_off_summary),
                selected = selected == EcoMode.OFF,
                onSelect = { onSelect(EcoMode.OFF) },
                modifier = Modifier.testTag("stealth-eco-off"),
            )
        }
    }
}

@Composable
private fun UltraLowCallingSection(
    state: StealthBridgesUiState,
    onToggleTalkingHead: (Boolean) -> Unit,
    onToggleSemanticTts: (Boolean) -> Unit,
    onToggleConstantCover: (Boolean) -> Unit,
) {
    SettingsSection(title = stringResource(R.string.settings_stealth_ultralow_section)) {
        SettingsSwitchRow(
            title = stringResource(R.string.settings_stealth_talking_head),
            summary = stringResource(R.string.settings_stealth_talking_head_summary),
            checked = state.preferTalkingHeadVideo,
            onCheckedChange = onToggleTalkingHead,
            modifier = Modifier.testTag("stealth-talking-head-toggle"),
        )
        SettingsRowDivider()
        SettingsSwitchRow(
            title = stringResource(R.string.settings_stealth_semantic_tts),
            summary = stringResource(R.string.settings_stealth_semantic_tts_summary),
            checked = state.autoPlaySemanticTts,
            onCheckedChange = onToggleSemanticTts,
            modifier = Modifier.testTag("stealth-semantic-tts-toggle"),
        )
        SettingsRowDivider()
        SettingsSwitchRow(
            title = stringResource(R.string.settings_stealth_constant_cover),
            summary = stringResource(R.string.settings_stealth_constant_cover_summary),
            checked = state.constantCadenceCover,
            onCheckedChange = onToggleConstantCover,
            modifier = Modifier.testTag("stealth-constant-cover-toggle"),
        )
    }
}

@Composable
private fun OfflineAiPacksSection(state: StealthBridgesUiState) {
    SettingsSection(
        title = stringResource(R.string.settings_stealth_packs_section),
        footer = stringResource(R.string.settings_stealth_packs_footer),
    ) {
        state.offlinePacks.forEachIndexed { index, pack ->
            if (index > 0) SettingsRowDivider()
            SettingsInfoRow(
                title = pack.title,
                value = "${pack.categoryLabel} · ${stringResource(R.string.settings_stealth_pack_size_mb, pack.sizeMb).toPersianDigits()}",
            )
        }
    }
}

/**
 * Neutral Pure Persian bridge row: displays only a sculpted emerald/gold status gem, the generic hidden route
 * label, and latency in Persian numerals — never server IPs, hostnames, ports, or technical endpoints.
 */
@Composable
private fun BridgePoolRow(bridge: BridgeItemUi, onRemove: () -> Unit) {
    val colors = AetherTheme.colors
    val modeLabel = stringResource(
        if (bridge.mode == BridgeMode.REALITY) R.string.settings_stealth_mode_reality else R.string.settings_stealth_mode_cdn,
    )
    val statusText = when {
        bridge.isActive -> stringResource(R.string.settings_stealth_status_active)
        bridge.inCooldown -> stringResource(R.string.settings_stealth_status_cooldown, bridge.consecutiveFailures).toPersianDigits()
        else -> stringResource(R.string.settings_stealth_status_ready)
    }
    val gemColor = when {
        bridge.inCooldown -> colors.alert
        bridge.isActive -> colors.online
        else -> lerp(colors.online, colors.specularHighlight, 0.25f)
    }
    val latencyColor = if (colors.isDark) colors.specularHighlight else colors.inkSecondary

    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        BridgeStatusGem(color = gemColor)
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = stringResource(R.string.settings_stealth_hidden_route),
                style = AetherTheme.typography.bodyEmphasis,
                color = colors.ink,
            )
            Text(
                text = "$modeLabel · $statusText",
                style = AetherTheme.typography.caption,
                color = if (bridge.isActive) colors.accent else colors.inkSecondary,
            )
        }
        bridge.latencyMillis?.let { latencyMs ->
            Text(
                text = stringResource(R.string.settings_stealth_latency_ms, latencyMs.toPersianDigits()),
                style = AetherTheme.typography.telemetry,
                color = latencyColor,
            )
        }
        IconButton(onClick = onRemove, modifier = Modifier.settingsTouchTarget().testTag("stealth-remove-${bridge.id}")) {
            Icon(
                imageVector = Icons.Filled.Delete,
                contentDescription = stringResource(R.string.settings_stealth_remove_bridge),
                tint = colors.inkSecondary,
            )
        }
    }
}

@Composable
private fun BridgeStatusGem(color: Color) {
    val eco = AetherTheme.ecoMode
    Canvas(modifier = Modifier.size(14.dp)) {
        val center = Offset(size.width / 2f, size.height / 2f)
        val gemRadius = size.minDimension * 0.34f
        if (!eco) {
            drawCircle(
                brush = Brush.radialGradient(
                    0.0f to color.copy(alpha = 0.48f),
                    0.55f to color.copy(alpha = 0.16f),
                    1.0f to Color.Transparent,
                    center = center,
                    radius = size.minDimension * 0.56f,
                ),
                radius = size.minDimension * 0.56f,
                center = center,
            )
        }
        drawCircle(
            brush = Brush.radialGradient(
                0.0f to lerp(color, Color.White, 0.52f),
                0.55f to color,
                1.0f to lerp(color, Color.Black, 0.48f),
                center = Offset(center.x - gemRadius * 0.28f, center.y - gemRadius * 0.30f),
                radius = gemRadius * 1.45f,
            ),
            radius = gemRadius,
            center = center,
        )
        if (!eco) {
            drawCircle(
                color = Color.White.copy(alpha = 0.80f),
                radius = (gemRadius * 0.26f).coerceAtLeast(0.7f),
                center = Offset(center.x - gemRadius * 0.30f, center.y - gemRadius * 0.32f),
            )
        }
    }
}

internal fun Long.toPersianDigits(): String = toString().toPersianDigits()

internal fun String.toPersianDigits(): String = buildString(length) {
    for (ch in this@toPersianDigits) {
        append(if (ch in '0'..'9') ('\u06F0'.code + (ch - '0')).toChar() else ch)
    }
}
