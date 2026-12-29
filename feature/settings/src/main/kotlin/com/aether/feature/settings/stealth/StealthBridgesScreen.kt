package com.aether.feature.settings.stealth

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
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
import com.aether.feature.settings.ui.SettingsScreenScaffold
import com.aether.feature.settings.ui.SettingsSecondaryButton
import com.aether.feature.settings.ui.SettingsSection
import com.aether.feature.settings.ui.SettingsSwitchRow
import com.aether.feature.settings.ui.SettingsTextField
import com.aether.feature.settings.ui.settingsTouchTarget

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
            SettingsSection(
                title = stringResource(R.string.settings_stealth_section_modes),
                footer = stringResource(R.string.settings_stealth_footer),
            ) {
                SettingsSwitchRow(
                    title = stringResource(R.string.settings_stealth_blackout_mode),
                    summary = stringResource(R.string.settings_stealth_blackout_summary),
                    icon = Icons.Filled.Warning,
                    checked = state.iranBlackoutMode,
                    onCheckedChange = onToggleIranBlackout,
                    modifier = Modifier.testTag("stealth-blackout-toggle"),
                )
                SettingsSwitchRow(
                    title = stringResource(R.string.settings_stealth_enable),
                    summary = stringResource(R.string.settings_stealth_enable_summary),
                    icon = Icons.Filled.Lock,
                    checked = state.stealthEnabled,
                    onCheckedChange = onToggleStealth,
                    modifier = Modifier.testTag("stealth-enable-toggle"),
                )
                SettingsSwitchRow(
                    title = stringResource(R.string.settings_stealth_sealed_sender),
                    summary = stringResource(R.string.settings_stealth_sealed_summary),
                    checked = state.unauthenticatedSealedSender,
                    onCheckedChange = onToggleSealedSender,
                    modifier = Modifier.testTag("stealth-sealed-toggle"),
                )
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
        item(key = "import") {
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
                    state.importedBridgeId?.let { imported ->
                        Text(
                            text = stringResource(R.string.settings_stealth_uri_imported, imported),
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
        item(key = "pool") {
            SettingsSection(title = stringResource(R.string.settings_stealth_pool_title)) {
                if (state.bridges.isEmpty()) {
                    SettingsInfoRow(
                        title = stringResource(R.string.settings_stealth_pool_empty),
                        value = stringResource(R.string.settings_stealth_pool_count, 0),
                    )
                } else {
                    state.bridges.forEach { bridge ->
                        BridgePoolRow(
                            bridge = bridge,
                            onRemove = { onRemoveBridge(bridge.id, bridge.uri) },
                        )
                    }
                    SettingsSecondaryButton(
                        text = stringResource(R.string.settings_stealth_reset_cooldowns),
                        onClick = onResetCooldowns,
                        modifier = Modifier.fillMaxWidth().padding(16.dp).testTag("stealth-reset-cooldowns"),
                    )
                }
            }
        }
        item(key = "offline_packs") {
            OfflineAiPacksSection(state = state)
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
            SettingsRadioRow(
                label = stringResource(R.string.settings_stealth_eco_on),
                summary = stringResource(R.string.settings_stealth_eco_on_summary),
                selected = selected == EcoMode.ON,
                onSelect = { onSelect(EcoMode.ON) },
                modifier = Modifier.testTag("stealth-eco-on"),
            )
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
        SettingsSwitchRow(
            title = stringResource(R.string.settings_stealth_semantic_tts),
            summary = stringResource(R.string.settings_stealth_semantic_tts_summary),
            checked = state.autoPlaySemanticTts,
            onCheckedChange = onToggleSemanticTts,
            modifier = Modifier.testTag("stealth-semantic-tts-toggle"),
        )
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
        state.offlinePacks.forEach { pack ->
            SettingsInfoRow(
                title = pack.title,
                value = "${pack.categoryLabel} · ${stringResource(R.string.settings_stealth_pack_size_mb, pack.sizeMb)}",
            )
        }
    }
}

@Composable
private fun BridgePoolRow(bridge: BridgeItemUi, onRemove: () -> Unit) {
    val modeLabel = stringResource(
        if (bridge.mode == BridgeMode.REALITY) R.string.settings_stealth_mode_reality else R.string.settings_stealth_mode_cdn,
    )
    val statusText = when {
        bridge.isActive -> stringResource(R.string.settings_stealth_status_active)
        bridge.inCooldown -> stringResource(R.string.settings_stealth_status_cooldown, bridge.consecutiveFailures)
        else -> stringResource(R.string.settings_stealth_status_ready)
    }
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = "${bridge.id} · $modeLabel",
                style = AetherTheme.typography.body,
                color = AetherTheme.colors.ink,
            )
            Text(
                text = "${bridge.coverSni} (${bridge.endpointHost}:${bridge.port})",
                style = AetherTheme.typography.caption,
                color = AetherTheme.colors.inkSecondary,
            )
            Text(
                text = bridge.latencyMillis?.let { "$statusText · $it ms" } ?: statusText,
                style = AetherTheme.typography.caption,
                color = if (bridge.isActive) AetherTheme.colors.accent else AetherTheme.colors.inkTertiary,
            )
        }
        IconButton(onClick = onRemove, modifier = Modifier.settingsTouchTarget().testTag("stealth-remove-${bridge.id}")) {
            Icon(
                imageVector = Icons.Filled.Delete,
                contentDescription = stringResource(R.string.settings_stealth_remove_bridge),
                tint = AetherTheme.colors.inkSecondary,
            )
        }
    }
}
