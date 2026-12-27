package com.aether.feature.settings.root

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccountCircle
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Face
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Phone
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.aether.core.common.navigation.AetherDestination
import com.aether.core.database.dao.UserDao
import com.aether.core.designsystem.avatar.AetherAvatar
import com.aether.core.designsystem.avatar.AvatarUiModel
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.feature.settings.R
import com.aether.feature.settings.ui.SettingsNavigationRow
import com.aether.feature.settings.ui.SettingsScreenScaffold
import com.aether.feature.settings.ui.SettingsSection
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

@Immutable
data class SettingsProfileUi(
    val id: String,
    val displayName: String,
    val about: String?,
    val username: String?,
    val avatarPath: String? = null,
)

@Immutable
data class SettingsRootUiState(val profile: SettingsProfileUi? = null)

@HiltViewModel
class SettingsRootViewModel @Inject constructor(userDao: UserDao) : ViewModel() {
    val state: StateFlow<SettingsRootUiState> = userDao.observeSelf()
        .map { self ->
            SettingsRootUiState(self?.let { SettingsProfileUi(it.id, it.displayName, it.about, it.username, it.avatarLocalPath) })
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS), SettingsRootUiState())

    private companion object {
        const val STOP_TIMEOUT_MILLIS = 5_000L
    }
}

@Composable
fun SettingsRootRoute(onNavigate: (AetherDestination) -> Unit, onBack: () -> Unit, viewModel: SettingsRootViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    SettingsRootScreen(state = state, onNavigate = onNavigate, onBack = onBack)
}

/** Every entry of the settings root, in display order, grouped by section. */
internal enum class SettingsEntry(val section: Int, val titleRes: Int, val summaryRes: Int, val destination: AetherDestination) {
    Privacy(0, R.string.settings_privacy_title, R.string.settings_root_privacy_summary, AetherDestination.PrivacyDashboard),
    Security(0, R.string.settings_security_title, R.string.settings_root_security_summary, AetherDestination.SecurityCenter),
    LinkedDevices(0, R.string.settings_root_linked_devices, R.string.settings_root_linked_devices_summary, AetherDestination.LinkedDevices),
    ChangeNumber(
        0,
        R.string.settings_root_change_number,
        R.string.settings_root_change_number_summary,
        AetherDestination.ChangeNumber,
    ),
    Theme(1, R.string.settings_theme_title, R.string.settings_root_theme_summary, AetherDestination.ThemeStudio),
    Notifications(1, R.string.settings_notifications_title, R.string.settings_root_notifications_summary, AetherDestination.Notifications),
    Language(1, R.string.settings_language_title, R.string.settings_root_language_summary, AetherDestination.Language),
    Accessibility(1, R.string.settings_accessibility_title, R.string.settings_root_accessibility_summary, AetherDestination.Accessibility),
    Storage(2, R.string.settings_storage_title, R.string.settings_root_storage_summary, AetherDestination.StorageAndData),
    Backup(2, R.string.settings_backup_title, R.string.settings_root_backup_summary, AetherDestination.Backup),
    NetworkLab(2, R.string.settings_root_network_lab, R.string.settings_root_network_lab_summary, AetherDestination.NetworkLab),
    Diagnostics(2, R.string.settings_diagnostics_title, R.string.settings_root_diagnostics_summary, AetherDestination.Diagnostics),
}

private val SectionTitles = intArrayOf(
    R.string.settings_root_section_account,
    R.string.settings_root_section_personalize,
    R.string.settings_root_section_data,
)

private fun SettingsEntry.icon() = when (this) {
    SettingsEntry.Privacy -> Icons.Filled.Lock
    SettingsEntry.Security -> Icons.Filled.Warning
    SettingsEntry.LinkedDevices -> Icons.Filled.Phone
    SettingsEntry.ChangeNumber -> Icons.Filled.Refresh
    SettingsEntry.Theme -> Icons.Filled.Star
    SettingsEntry.Notifications -> Icons.Filled.Notifications
    SettingsEntry.Language -> Icons.Filled.Info
    SettingsEntry.Accessibility -> Icons.Filled.Face
    SettingsEntry.Storage -> Icons.Filled.Settings
    SettingsEntry.Backup -> Icons.Filled.Refresh
    SettingsEntry.NetworkLab -> Icons.Filled.Build
    SettingsEntry.Diagnostics -> Icons.Filled.Warning
}

@Composable
fun SettingsRootScreen(state: SettingsRootUiState, onNavigate: (AetherDestination) -> Unit, onBack: () -> Unit) {
    SettingsScreenScaffold(title = stringResource(R.string.settings_title), onBack = onBack) {
        item(key = "profile") { ProfileHeader(state.profile) { onNavigate(AetherDestination.EditProfile) } }
        SettingsEntry.entries.groupBy { it.section }.forEach { (section, entries) ->
            item(key = "section-$section") {
                SettingsSection(title = stringResource(SectionTitles[section])) {
                    entries.forEach { entry ->
                        SettingsNavigationRow(
                            title = stringResource(entry.titleRes),
                            summary = stringResource(entry.summaryRes),
                            icon = entry.icon(),
                            onClick = { onNavigate(entry.destination) },
                            modifier = Modifier.testTag("settings-entry-${entry.name}"),
                        )
                    }
                }
            }
        }
        item(key = "privacy-policy") { PrivacyPolicyRow() }
        item(key = "version") { AppVersion() }
    }
}

/** The policy's address is the build's `aether.privacyPolicyUrl`; until one is set the row says so and opens nothing. */
@Composable
private fun PrivacyPolicyRow() {
    val url = stringResource(com.aether.core.designsystem.R.string.aether_privacy_policy_url)
    val uriHandler = LocalUriHandler.current
    SettingsSection(title = null) {
        SettingsNavigationRow(
            title = stringResource(R.string.settings_privacy_policy_title),
            summary = stringResource(
                if (url.isBlank()) R.string.settings_privacy_policy_unset else R.string.settings_privacy_policy_summary,
            ),
            icon = Icons.Filled.Info,
            onClick = { if (url.isNotBlank()) uriHandler.openUri(url) },
            modifier = Modifier.testTag("settings-privacy-policy"),
        )
    }
}

/** What to quote when reporting a problem. */
@Composable
private fun AppVersion() {
    val context = LocalContext.current
    val version = remember(context) { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.orEmpty()
    Text(
        stringResource(R.string.settings_version, version),
        style = AetherTheme.typography.caption,
        color = AetherTheme.colors.inkTertiary,
        modifier = Modifier.fillMaxWidth().padding(16.dp),
        textAlign = TextAlign.Center,
    )
}

@Composable
private fun ProfileHeader(profile: SettingsProfileUi?, onEdit: () -> Unit) {
    val colors = AetherTheme.colors
    SettingsSection(title = null) {
        Row(
            Modifier
                .fillMaxWidth()
                .clickable(role = Role.Button, onClickLabel = stringResource(R.string.settings_root_profile_edit), onClick = onEdit)
                .padding(16.dp)
                .testTag("settings-profile"),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            if (profile == null) {
                androidx.compose.material3.Icon(Icons.Filled.AccountCircle, contentDescription = null, tint = colors.inkTertiary)
                Text(
                    stringResource(R.string.settings_root_profile_missing),
                    style = AetherTheme.typography.body,
                    color = colors.inkSecondary,
                )
            } else {
                AetherAvatar(
                    AvatarUiModel(profile.id, profile.displayName, imageUrl = profile.avatarPath?.let { "file://$it" }),
                    size = 64.dp,
                    contentDescription = null,
                )
                Column(Modifier.weight(1f)) {
                    Text(
                        profile.displayName,
                        style = AetherTheme.typography.headline,
                        color = colors.ink,
                        modifier = Modifier.semantics { heading() },
                    )
                    profile.username?.let {
                        Text(
                            stringResource(R.string.settings_username_format, it),
                            style = AetherTheme.typography.bodySmall,
                            color = colors.inkSecondary,
                        )
                    }
                    profile.about?.takeIf { it.isNotBlank() }?.let {
                        Text(it, style = AetherTheme.typography.bodySmall, color = colors.inkSecondary, maxLines = 2)
                    }
                }
            }
        }
    }
}
