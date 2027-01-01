package com.aether.feature.settings.privacy

import android.content.Context
import android.content.Intent
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.ViewModel
import com.aether.core.designsystem.controls.AetherDialog
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.icon.image
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.network.server.ServerCodeStore
import com.aether.feature.settings.R
import com.aether.feature.settings.ui.SettingsPrimaryButton
import com.aether.feature.settings.ui.SettingsSecondaryButton
import com.aether.feature.settings.ui.SettingsSection
import com.aether.feature.settings.ui.SettingsSwitchRow
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject

/** The maximum privacy switch as the screen shows it: [on] now, and what to do once the person has agreed. */
@Immutable
data class MaximumPrivacyUi(val on: Boolean, val onConfirmed: (Boolean) -> Unit)

/**
 * The setting is read while the network stack is built, so it takes effect in a new process. It is offered only when
 * the laptop's code carries a Tor address: without one the phone would have no way out at all.
 */
@HiltViewModel
class MaximumPrivacyViewModel @Inject constructor(private val servers: ServerCodeStore) : ViewModel() {
    val available: Boolean = servers.maxPrivacy || servers.load()?.onionHost != null
    val on: Boolean = servers.maxPrivacy

    fun save(on: Boolean) {
        servers.maxPrivacy = on
    }
}

/** Starts the app again in a new process. */
internal fun restartApp(context: Context) {
    val launch = context.packageManager.getLaunchIntentForPackage(context.packageName) ?: return
    context.startActivity(Intent.makeRestartActivityTask(launch.component))
    Runtime.getRuntime().exit(0)
}

@Composable
internal fun MaximumPrivacySection(ui: MaximumPrivacyUi) {
    var asking by rememberSaveable { mutableStateOf<Boolean?>(null) }
    SettingsSection(
        title = stringResource(R.string.settings_privacy_maximum_section),
        footer = stringResource(R.string.settings_privacy_maximum_footer),
    ) {
        SettingsSwitchRow(
            title = stringResource(R.string.settings_privacy_maximum),
            summary = stringResource(R.string.settings_privacy_maximum_summary),
            checked = ui.on,
            onCheckedChange = { asking = it },
            icon = AetherIcon.Shield.image,
            modifier = Modifier.testTag(PrivacyTestTags.MAXIMUM),
        )
    }
    val turningOn = asking ?: return
    val colors = AetherTheme.colors
    val title = if (turningOn) R.string.settings_privacy_maximum_on_title else R.string.settings_privacy_maximum_off_title
    val body = if (turningOn) R.string.settings_privacy_maximum_on_body else R.string.settings_privacy_maximum_off_body
    AetherDialog(
        onDismissRequest = { asking = null },
        title = { Text(stringResource(title), style = AetherTheme.typography.title, color = colors.ink) },
        text = { Text(stringResource(body), style = AetherTheme.typography.body, color = colors.inkSecondary) },
        confirmButton = {
            SettingsPrimaryButton(
                text = stringResource(R.string.settings_privacy_maximum_confirm),
                onClick = {
                    asking = null
                    ui.onConfirmed(turningOn)
                },
                modifier = Modifier.testTag(PrivacyTestTags.MAXIMUM_CONFIRM),
            )
        },
        dismissButton = {
            SettingsSecondaryButton(text = stringResource(R.string.settings_action_close), onClick = { asking = null })
        },
    )
}
