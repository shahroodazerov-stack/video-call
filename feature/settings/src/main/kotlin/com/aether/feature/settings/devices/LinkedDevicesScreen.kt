package com.aether.feature.settings.devices

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aether.core.database.model.DevicePlatform
import com.aether.core.designsystem.controls.AetherTextButton
import com.aether.core.designsystem.controls.BubbleLoader
import com.aether.core.designsystem.controls.TextButtonRole
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.icon.image
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.feature.settings.R
import com.aether.feature.settings.security.labelRes
import com.aether.feature.settings.ui.SettingsPrimaryButton
import com.aether.feature.settings.ui.SettingsScreenScaffold
import com.aether.feature.settings.ui.SettingsSection
import com.aether.feature.settings.ui.settingsTouchTarget
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

object LinkedDevicesTestTags {
    const val LINK = "linked-devices-link"
    const val OFFLINE = "linked-devices-offline"
    const val EMPTY = "linked-devices-empty"
    fun device(id: Int) = "linked-device-$id"
    fun logOut(id: Int) = "linked-device-logout-$id"
}

@Composable
fun LinkedDevicesRoute(onBack: () -> Unit, onLinkDevice: () -> Unit, viewModel: LinkedDevicesViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    LinkedDevicesScreen(state, onBack = onBack, onLinkDevice = onLinkDevice, onLogOut = viewModel::logOut)
}

/** Phase 164 — the account's devices: platform, last activity, approximate city, one-tap remote logout. */
@Composable
fun LinkedDevicesScreen(state: LinkedDevicesUiState, onBack: () -> Unit, onLinkDevice: () -> Unit, onLogOut: (Int) -> Unit) {
    val others = state.devices.filterNot { it.isCurrent }
    SettingsScreenScaffold(title = stringResource(R.string.linked_devices_title), onBack = onBack) {
        item(key = "link") {
            SettingsSection(
                title = null,
                footer = stringResource(
                    if (state.isPrimary) R.string.linked_devices_link_footer else R.string.linked_devices_companion_footer,
                ),
            ) {
                if (state.isPrimary) {
                    SettingsPrimaryButton(
                        text = stringResource(R.string.linked_devices_link),
                        onClick = onLinkDevice,
                        modifier = Modifier.padding(16.dp).fillMaxWidth().testTag(LinkedDevicesTestTags.LINK),
                    )
                }
            }
        }
        if (state.offline) {
            item(key = "offline") {
                Text(
                    stringResource(R.string.linked_devices_offline),
                    style = AetherTheme.typography.bodySmall,
                    color = AetherTheme.colors.inkSecondary,
                    modifier = Modifier.padding(horizontal = 8.dp).testTag(LinkedDevicesTestTags.OFFLINE),
                )
            }
        }
        item(key = "devices") {
            SettingsSection(title = stringResource(R.string.linked_devices_section)) {
                state.devices.firstOrNull { it.isCurrent }?.let { DeviceRow(it, state, onLogOut) }
                others.forEach { DeviceRow(it, state, onLogOut) }
                if (others.isEmpty()) {
                    Text(
                        stringResource(if (state.refreshing) R.string.linked_devices_loading else R.string.linked_devices_empty),
                        style = AetherTheme.typography.bodySmall,
                        color = AetherTheme.colors.inkSecondary,
                        modifier = Modifier.padding(16.dp).testTag(LinkedDevicesTestTags.EMPTY),
                    )
                }
            }
        }
    }
}

@Composable
private fun DeviceRow(device: LinkedDeviceUi, state: LinkedDevicesUiState, onLogOut: (Int) -> Unit) {
    val colors = AetherTheme.colors
    val name = device.name ?: stringResource(device.platform.labelRes())
    val detail = buildList {
        add(if (device.isCurrent) stringResource(R.string.linked_devices_this_device) else stringResource(device.platform.labelRes()))
        add(activity(device, state.nowMillis))
        device.city?.let(::add)
    }.joinToString(" · ")
    val linked = stringResource(R.string.linked_devices_linked, date(device.linkedAtMillis))
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp).testTag(LinkedDevicesTestTags.device(device.deviceId)),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(device.platform.icon(), contentDescription = null, tint = colors.accent, modifier = Modifier.size(24.dp))
        Column(Modifier.weight(1f)) {
            Text(name, style = AetherTheme.typography.bodyEmphasis, color = colors.ink)
            Text(detail, style = AetherTheme.typography.bodySmall, color = colors.inkSecondary)
            Text(linked, style = AetherTheme.typography.bodySmall, color = colors.inkTertiary)
        }
        if (!device.isCurrent && state.isPrimary) {
            if (state.removing == device.deviceId) {
                BubbleLoader()
            } else {
                val description = stringResource(R.string.linked_devices_log_out_description, name)
                AetherTextButton(
                    onClick = { onLogOut(device.deviceId) },
                    enabled = state.removing == null,
                    modifier = Modifier
                        .settingsTouchTarget()
                        .semantics { contentDescription = description }
                        .testTag(LinkedDevicesTestTags.logOut(device.deviceId)),
                    role = TextButtonRole.Danger,
                ) {
                    Text(stringResource(R.string.linked_devices_log_out))
                }
            }
        }
    }
}

@Composable
private fun activity(device: LinkedDeviceUi, nowMillis: Long): String {
    val last = device.lastActiveAtMillis
    val minutes = last?.let { (nowMillis - it) / MINUTE }
    return when {
        device.isCurrent || (minutes != null && minutes < 2) -> stringResource(R.string.linked_devices_active_now)
        minutes == null -> stringResource(R.string.linked_devices_never_active)
        minutes < MINUTES_PER_HOUR -> stringResource(R.string.linked_devices_active_minutes, minutes.toInt())
        minutes < MINUTES_PER_DAY -> stringResource(R.string.linked_devices_active_hours, (minutes / MINUTES_PER_HOUR).toInt())
        else -> stringResource(R.string.linked_devices_active_on, date(last))
    }
}

@Composable
private fun date(millis: Long): String {
    val locale: Locale = LocalConfiguration.current.locales[0]
    val formatter = DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(locale)
    return formatter.format(Instant.ofEpochMilli(millis).atZone(ZoneId.systemDefault()))
}

private fun DevicePlatform.icon() = when (this) {
    DevicePlatform.ANDROID, DevicePlatform.IOS -> AetherIcon.Calls.image
    else -> AetherIcon.ContactCard.image
}

private const val MINUTE = 60_000L
private const val MINUTES_PER_HOUR = 60L
private const val MINUTES_PER_DAY = 24 * 60L
