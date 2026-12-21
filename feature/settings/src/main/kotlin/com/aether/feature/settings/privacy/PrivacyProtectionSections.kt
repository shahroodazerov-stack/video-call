package com.aether.feature.settings.privacy

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.aether.core.common.links.LinkAssessment
import com.aether.core.common.links.SuspiciousLinkDetector
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.feature.settings.R
import com.aether.feature.settings.ui.SettingsNavigationRow
import com.aether.feature.settings.ui.SettingsPrimaryButton
import com.aether.feature.settings.ui.SettingsSecondaryButton
import com.aether.feature.settings.ui.SettingsSection
import com.aether.feature.settings.ui.SettingsSwitchRow
import com.aether.feature.settings.ui.SettingsTextField

/** Phase 168: calls privacy and anti-spam sections of the Privacy Control Center. */
internal fun LazyListScope.protectionSections(state: PrivacyUiState, actions: PrivacyActions) {
    item(key = "calls") {
        SettingsSection(
            title = stringResource(R.string.settings_privacy_calls_section),
            footer = stringResource(R.string.settings_privacy_protect_ip_footer),
        ) {
            SettingsSwitchRow(
                title = stringResource(R.string.settings_privacy_silence_unknown),
                summary = stringResource(R.string.settings_privacy_silence_unknown_summary),
                checked = state.silenceUnknownCallers,
                onCheckedChange = actions.onSilenceUnknownCallers,
                icon = Icons.Filled.Call,
                modifier = Modifier.testTag(PrivacyTestTags.SILENCE_UNKNOWN),
            )
            SettingsSwitchRow(
                title = stringResource(R.string.settings_privacy_protect_ip),
                summary = stringResource(R.string.settings_privacy_protect_ip_summary),
                checked = state.protectIpAddressInCalls,
                onCheckedChange = actions.onProtectIpAddress,
                icon = Icons.Filled.Lock,
                modifier = Modifier.testTag(PrivacyTestTags.PROTECT_IP),
            )
        }
    }
    item(key = "spam") {
        var checking by rememberSaveable { mutableStateOf(false) }
        SettingsSection(title = stringResource(R.string.settings_privacy_spam_section)) {
            SettingsSwitchRow(
                title = stringResource(R.string.settings_privacy_link_warnings),
                summary = stringResource(R.string.settings_privacy_link_warnings_summary),
                checked = state.suspiciousLinkWarnings,
                onCheckedChange = actions.onSuspiciousLinkWarnings,
                icon = Icons.Filled.Warning,
            )
            SettingsNavigationRow(
                title = stringResource(R.string.settings_privacy_check_link),
                summary = stringResource(R.string.settings_privacy_check_link_summary),
                icon = Icons.Filled.Search,
                onClick = { checking = true },
                modifier = Modifier.testTag(PrivacyTestTags.CHECK_LINK),
            )
        }
        if (checking) LinkCheckDialog(onDismiss = { checking = false })
    }
    item(key = "blocked") {
        var unblocking by remember { mutableStateOf<ContactOption?>(null) }
        SettingsSection(
            title = stringResource(R.string.settings_privacy_blocked_section),
            footer = stringResource(R.string.settings_privacy_blocked_footer),
        ) {
            if (state.blocked.isEmpty()) {
                Text(
                    stringResource(R.string.settings_privacy_blocked_empty),
                    style = AetherTheme.typography.body,
                    color = AetherTheme.colors.inkSecondary,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp).testTag(PrivacyTestTags.BLOCKED_EMPTY),
                )
            }
            state.blocked.forEach { contact ->
                SettingsNavigationRow(
                    title = contact.displayName,
                    summary = stringResource(R.string.settings_privacy_blocked_unblock),
                    icon = Icons.Filled.Person,
                    showChevron = false,
                    onClick = { unblocking = contact },
                    modifier = Modifier.testTag(PrivacyTestTags.blocked(contact.id)),
                )
            }
        }
        unblocking?.let { contact ->
            UnblockDialog(contact.displayName, onDismiss = { unblocking = null }) {
                actions.onUnblock(contact.id)
                unblocking = null
            }
        }
    }
}

@Composable
private fun UnblockDialog(name: String, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    val colors = AetherTheme.colors
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(28.dp),
        containerColor = colors.surfaceElevated,
        title = {
            Text(stringResource(R.string.settings_privacy_unblock_title, name), style = AetherTheme.typography.title, color = colors.ink)
        },
        text = {
            Text(stringResource(R.string.settings_privacy_unblock_body), style = AetherTheme.typography.body, color = colors.inkSecondary)
        },
        confirmButton = {
            SettingsPrimaryButton(
                text = stringResource(R.string.settings_privacy_blocked_unblock),
                onClick = onConfirm,
                modifier = Modifier.testTag(PrivacyTestTags.UNBLOCK_CONFIRM),
            )
        },
        dismissButton = { SettingsSecondaryButton(text = stringResource(R.string.settings_action_close), onClick = onDismiss) },
    )
}

/** Lets the user paste a link and see exactly what the in-chat link protection would say about it. */
@Composable
private fun LinkCheckDialog(onDismiss: () -> Unit) {
    var url by rememberSaveable { mutableStateOf("") }
    var assessment by remember { mutableStateOf<LinkAssessment?>(null) }
    val uriHandler = LocalUriHandler.current
    val colors = AetherTheme.colors
    val result = assessment
    if (result != null && result.isSuspicious) {
        LinkWarningDialog(
            assessment = result,
            onOpenAnyway = {
                assessment = null
                onDismiss()
                uriHandler.openUri(result.url.withWebScheme())
            },
            onDismiss = { assessment = null },
        )
        return
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(28.dp),
        containerColor = colors.surfaceElevated,
        title = { Text(stringResource(R.string.settings_privacy_check_link), style = AetherTheme.typography.title, color = colors.ink) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                SettingsTextField(
                    value = url,
                    onValueChange = {
                        url = it
                        assessment = null
                    },
                    label = stringResource(R.string.settings_privacy_check_link_hint),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    fieldTag = PrivacyTestTags.LINK_INPUT,
                )
                if (result != null) {
                    val host = result.host
                    val verdict = when {
                        host == null -> stringResource(R.string.settings_privacy_check_link_invalid)
                        result.risks.isEmpty() -> stringResource(R.string.settings_privacy_check_link_safe, host)
                        else -> stringResource(R.string.settings_privacy_check_link_insecure, host)
                    }
                    Text(
                        verdict,
                        style = AetherTheme.typography.body,
                        color = colors.ink,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }.testTag(PrivacyTestTags.LINK_VERDICT),
                    )
                }
            }
        },
        confirmButton = {
            SettingsPrimaryButton(
                text = stringResource(R.string.settings_privacy_check_link_action),
                enabled = url.isNotBlank(),
                onClick = { assessment = SuspiciousLinkDetector.assess(url) },
                modifier = Modifier.testTag(PrivacyTestTags.LINK_CHECK_ACTION),
            )
        },
        dismissButton = { SettingsSecondaryButton(text = stringResource(R.string.settings_action_close), onClick = onDismiss) },
    )
}

private fun String.withWebScheme(): String = if (contains("://")) trim() else "https://${trim()}"
