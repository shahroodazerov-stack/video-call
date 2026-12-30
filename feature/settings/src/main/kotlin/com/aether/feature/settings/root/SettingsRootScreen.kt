package com.aether.feature.settings.root

import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.aether.core.common.navigation.AetherDestination
import com.aether.core.database.dao.UserDao
import com.aether.core.designsystem.avatar.AetherAvatar
import com.aether.core.designsystem.avatar.AvatarUiModel
import com.aether.core.designsystem.controls.AetherTray
import com.aether.core.designsystem.controls.BubbleSatellites
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.icon.image
import com.aether.core.designsystem.matter.Give
import com.aether.core.designsystem.matter.rememberPress
import com.aether.core.designsystem.matter.soapBubble
import com.aether.core.designsystem.matter.squish
import com.aether.core.designsystem.theme.AetherColorScheme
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
    SettingsEntry.Privacy -> AetherIcon.Eye
    SettingsEntry.Security -> AetherIcon.Shield
    SettingsEntry.LinkedDevices -> AetherIcon.QrCode
    SettingsEntry.ChangeNumber -> AetherIcon.Hash
    SettingsEntry.Theme -> AetherIcon.Palette
    SettingsEntry.Notifications -> AetherIcon.Bell
    SettingsEntry.Language -> AetherIcon.Globe
    SettingsEntry.Accessibility -> AetherIcon.Smile
    SettingsEntry.Storage -> AetherIcon.Photo
    SettingsEntry.Backup -> AetherIcon.Archive
    SettingsEntry.NetworkLab -> AetherIcon.Wave
    SettingsEntry.Diagnostics -> AetherIcon.Checklist
}.image

@Composable
fun SettingsRootScreen(state: SettingsRootUiState, onNavigate: (AetherDestination) -> Unit, onBack: () -> Unit) {
    SettingsScreenScaffold(title = stringResource(R.string.settings_title), onBack = onBack) {
        item(key = "profile") { ProfileHero(state.profile) { onNavigate(AetherDestination.EditProfile) } }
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
    SettingsNavigationRow(
        title = stringResource(R.string.settings_privacy_policy_title),
        summary = stringResource(
            if (url.isBlank()) R.string.settings_privacy_policy_unset else R.string.settings_privacy_policy_summary,
        ),
        icon = AetherIcon.Info.image,
        onClick = { if (url.isNotBlank()) uriHandler.openUri(url) },
        modifier = Modifier.testTag("settings-privacy-policy"),
    )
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

/** You, in your own bubble. Pressing it opens your profile. */
@Composable
private fun ProfileHero(profile: SettingsProfileUi?, onEdit: () -> Unit) {
    val colors = AetherTheme.colors
    val press = rememberPress()
    Column(
        Modifier
            .fillMaxWidth()
            .squish(press, give = Give.Soft)
            .clickable(remember { MutableInteractionSource() }, indication = null, role = Role.Button, onClick = onEdit)
            .testTag("settings-profile")
            .padding(top = 18.dp, bottom = 10.dp, start = 24.dp, end = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(contentAlignment = Alignment.Center) {
            BubbleSatellites(around = HERO)
            if (profile == null) {
                Box(Modifier.size(HERO).soapBubble(flowing = true, seed = 3.1f, press = press), contentAlignment = Alignment.Center) {
                    Icon(AetherIcon.Person.image, contentDescription = null, tint = colors.ink, modifier = Modifier.size(48.dp))
                }
            } else {
                AetherAvatar(
                    model = AvatarUiModel(profile.id, profile.displayName, imageUrl = profile.avatarPath?.let { "file://$it" }),
                    size = HERO,
                    contentDescription = null,
                    press = press,
                )
            }
        }
        Spacer(Modifier.height(18.dp))
        if (profile == null) {
            Text(
                text = stringResource(R.string.settings_root_profile_missing),
                style = AetherTheme.typography.body,
                color = colors.inkSecondary,
                textAlign = TextAlign.Center,
            )
            return@Column
        }
        Text(
            text = profile.displayName,
            style = AetherTheme.typography.headline,
            color = colors.ink,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.semantics { heading() },
        )
        profile.username?.let {
            Text(stringResource(R.string.settings_username_format, it), style = AetherTheme.typography.label, color = colors.inkSecondary)
        }
        profile.about?.takeIf { it.isNotBlank() }?.let {
            Text(
                text = it,
                style = AetherTheme.typography.body,
                color = colors.inkSecondary,
                textAlign = TextAlign.Center,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 6.dp),
            )
        }
    }
}

private val HERO = 136.dp
