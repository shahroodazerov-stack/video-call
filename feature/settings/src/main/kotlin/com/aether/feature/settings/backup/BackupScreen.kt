package com.aether.feature.settings.backup

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.os.Build
import android.view.WindowManager
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.credentials.exceptions.GetCredentialUnsupportedException
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aether.core.crypto.secure.SecureWindowHost
import com.aether.core.database.prefs.BackupFrequency
import com.aether.core.database.prefs.BackupMethod
import com.aether.core.database.prefs.BackupRunStatus
import com.aether.core.database.prefs.BackupVerificationStatus
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.feature.settings.R
import com.aether.feature.settings.security.formatTime
import com.aether.feature.settings.storage.formatBytes
import com.aether.feature.settings.ui.SettingsInfoRow
import com.aether.feature.settings.ui.SettingsNavigationRow
import com.aether.feature.settings.ui.SettingsPrimaryButton
import com.aether.feature.settings.ui.SettingsRadioRow
import com.aether.feature.settings.ui.SettingsScreenScaffold
import com.aether.feature.settings.ui.SettingsSecondaryButton
import com.aether.feature.settings.ui.SettingsSection
import com.aether.feature.settings.ui.SettingsSwitchRow
import com.aether.feature.settings.ui.settingsTouchTarget

@Composable
fun BackupRoute(onBack: () -> Unit, viewModel: BackupViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val request = state.pendingPasskeyRequestJson
    LaunchedEffect(request) {
        if (request != null) {
            val result = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                runCatching { viewModel.prfClient.assert(context, request) }
            } else {
                Result.failure(GetCredentialUnsupportedException())
            }
            viewModel.onPasskeyResult(result)
        }
    }
    SecureWindow(enabled = state.recoverySetup != null)
    BackupScreen(
        state = state,
        onBack = onBack,
        actions = BackupActions(
            onCreateRecoveryKey = viewModel::startRecoverySetup,
            onUsePasskey = viewModel::startPasskeySetup,
            setup = RecoverySetupActions(
                onAcknowledge = viewModel::acknowledgeSaved,
                onNext = viewModel::proceedToConfirm,
                onBackToReveal = viewModel::backToReveal,
                onConfirmKey = viewModel::confirmRecoveryKey,
                onCopied = viewModel::onKeyCopied,
                onCancel = viewModel::cancelRecoverySetup,
            ),
            onBackUpNow = viewModel::backUpNow,
            onVerify = viewModel::verify,
            onCheckKey = viewModel::checkRecoveryKey,
            onWifiOnly = viewModel::setWifiOnly,
            onRequireCharging = viewModel::setRequireCharging,
            onFrequency = viewModel::setFrequency,
            onDisable = viewModel::disable,
            onDismissMessage = viewModel::dismissMessage,
        ),
    )
}

/** Blocks screenshots and the recents thumbnail while the recovery key is on screen. */
@Composable
internal fun SecureWindow(enabled: Boolean) {
    val activity = LocalContext.current.findActivity()
    DisposableEffect(enabled, activity) {
        val host = activity as? SecureWindowHost
        when {
            !enabled -> onDispose { }
            host != null -> {
                // The activity owns FLAG_SECURE: hold it through the controller so leaving never clears another reason.
                val release = host.secureWindow.holdSecure()
                host.secureWindow.apply(activity)
                onDispose {
                    release()
                    host.secureWindow.apply(activity)
                }
            }
            else -> {
                val window = activity?.window
                window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                onDispose { window?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE) }
            }
        }
    }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

/** Callbacks of the two-step recovery-key dialog. */
@Stable
class RecoverySetupActions(
    val onAcknowledge: (Boolean) -> Unit,
    val onNext: () -> Unit,
    val onBackToReveal: () -> Unit,
    val onConfirmKey: (String) -> Unit,
    val onCopied: () -> Unit,
    val onCancel: () -> Unit,
)

@Stable
class BackupActions(
    val onCreateRecoveryKey: () -> Unit,
    val onUsePasskey: () -> Unit,
    val setup: RecoverySetupActions,
    val onBackUpNow: () -> Unit,
    val onVerify: () -> Unit,
    val onCheckKey: (String) -> Unit,
    val onWifiOnly: (Boolean) -> Unit,
    val onRequireCharging: (Boolean) -> Unit,
    val onFrequency: (BackupFrequency) -> Unit,
    val onDisable: () -> Unit,
    val onDismissMessage: () -> Unit,
)

@Composable
fun BackupScreen(state: BackupUiState, onBack: () -> Unit, actions: BackupActions) {
    var checkingKey by rememberSaveable { mutableStateOf(false) }
    var confirmingDisable by rememberSaveable { mutableStateOf(false) }
    SettingsScreenScaffold(
        title = stringResource(R.string.settings_backup_title),
        onBack = onBack,
        overlay = {
            state.recoverySetup?.let { setup ->
                RecoverySetupDialog(setup = setup, actions = actions.setup)
            }
            if (checkingKey) KeyCheckDialog(onCheck = actions.onCheckKey, onDismiss = { checkingKey = false })
            if (confirmingDisable) DisableBackupDialog(onConfirm = actions.onDisable, onDismiss = { confirmingDisable = false })
        },
    ) {
        state.message?.let { message -> item { MessageBanner(message, actions.onDismissMessage) } }
        item { StatusSection(state) }
        if (!state.loaded) return@SettingsScreenScaffold
        if (state.enabled) {
            item {
                ActionsSection(
                    state = state,
                    actions = actions,
                    onTestKey = { checkingKey = true },
                    onTurnOff = { confirmingDisable = true },
                )
            }
        } else {
            item { SetupSection(actions) }
        }
        item { ScheduleSection(state, actions) }
    }
}

@Composable
private fun MessageBanner(message: BackupMessage, onDismiss: () -> Unit) {
    val negative = message in setOf(BackupMessage.PasskeyFailed, BackupMessage.PasskeyUnsupported, BackupMessage.KeyMismatch)
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp)
            .semantics { liveRegion = LiveRegionMode.Polite }
            .testTag(BackupTestTags.MESSAGE),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            stringResource(message.textRes()),
            style = AetherTheme.typography.bodyEmphasis,
            color = if (negative) AetherTheme.colors.error else AetherTheme.colors.online,
            modifier = Modifier.weight(1f),
        )
        IconButton(onClick = onDismiss, modifier = Modifier.settingsTouchTarget()) {
            Icon(Icons.Filled.Close, contentDescription = stringResource(R.string.settings_action_dismiss))
        }
    }
}

@Composable
private fun StatusSection(state: BackupUiState) {
    val context = LocalContext.current
    SettingsSection(title = stringResource(R.string.settings_backup_status)) {
        SettingsInfoRow(
            title = stringResource(R.string.settings_backup_protection),
            value = stringResource(state.method.labelRes()),
        )
        val lastBackup = when {
            state.activity == BackupActivity.BackingUp -> stringResource(R.string.settings_backup_running)
            state.lastRunStatus == BackupRunStatus.Failed -> stringResource(R.string.settings_backup_last_failed)
            state.lastBackupAtMillis != null -> formatTime(context, state.lastBackupAtMillis)
            else -> stringResource(R.string.settings_backup_never)
        }
        SettingsInfoRow(
            title = stringResource(R.string.settings_backup_last),
            value = lastBackup,
            valueColor = if (state.lastRunStatus == BackupRunStatus.Failed) AetherTheme.colors.error else AetherTheme.colors.inkSecondary,
        )
        if (state.lastBackupAtMillis != null) {
            SettingsInfoRow(
                title = stringResource(R.string.settings_backup_uploaded),
                value = pluralStringResource(
                    R.plurals.settings_backup_uploaded_value,
                    state.lastReusedChunks,
                    formatBytes(state.lastUploadedBytes),
                    state.lastReusedChunks,
                ),
            )
        }
        val health = when {
            state.activity == BackupActivity.Verifying -> stringResource(R.string.settings_backup_verifying)
            state.lastVerifiedAtMillis != null -> stringResource(
                R.string.settings_backup_health_value,
                stringResource(state.lastVerification.labelRes()),
                formatTime(context, state.lastVerifiedAtMillis),
            )
            else -> stringResource(R.string.settings_backup_health_never)
        }
        SettingsInfoRow(
            title = stringResource(R.string.settings_backup_health),
            value = health,
            valueColor = state.lastVerification.color(),
        )
    }
}

@Composable
private fun SetupSection(actions: BackupActions) {
    SettingsSection(
        title = stringResource(R.string.settings_backup_setup),
        footer = stringResource(R.string.settings_backup_setup_footer),
    ) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            SettingsPrimaryButton(
                text = stringResource(R.string.settings_backup_create_key),
                onClick = actions.onCreateRecoveryKey,
                modifier = Modifier.fillMaxWidth().testTag(BackupTestTags.CREATE_KEY),
            )
            SettingsSecondaryButton(
                text = stringResource(R.string.settings_backup_use_passkey),
                onClick = actions.onUsePasskey,
                modifier = Modifier.fillMaxWidth().testTag(BackupTestTags.USE_PASSKEY),
            )
        }
    }
}

@Composable
private fun ActionsSection(state: BackupUiState, actions: BackupActions, onTestKey: () -> Unit, onTurnOff: () -> Unit) {
    val idle = state.activity == BackupActivity.Idle
    SettingsSection(title = stringResource(R.string.settings_backup_manage)) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            SettingsPrimaryButton(
                text = stringResource(R.string.settings_backup_now),
                onClick = actions.onBackUpNow,
                enabled = idle,
                modifier = Modifier.fillMaxWidth().testTag(BackupTestTags.BACK_UP_NOW),
            )
            SettingsSecondaryButton(
                text = stringResource(R.string.settings_backup_verify),
                onClick = actions.onVerify,
                enabled = idle && state.lastBackupAtMillis != null,
                modifier = Modifier.fillMaxWidth().testTag(BackupTestTags.VERIFY),
            )
        }
        if (state.method == BackupMethod.RecoveryKey) {
            SettingsNavigationRow(
                title = stringResource(R.string.settings_backup_test_key),
                summary = stringResource(R.string.settings_backup_test_key_summary),
                icon = Icons.Filled.Lock,
                onClick = onTestKey,
            )
        }
        SettingsNavigationRow(
            title = stringResource(R.string.settings_backup_disable),
            iconTint = AetherTheme.colors.error,
            icon = Icons.Filled.Close,
            showChevron = false,
            onClick = onTurnOff,
            modifier = Modifier.testTag(BackupTestTags.DISABLE),
        )
    }
}

@Composable
private fun ScheduleSection(state: BackupUiState, actions: BackupActions) {
    SettingsSection(
        title = stringResource(R.string.settings_backup_schedule),
        footer = stringResource(R.string.settings_backup_schedule_footer),
    ) {
        SettingsSwitchRow(
            title = stringResource(R.string.settings_backup_wifi_only),
            summary = stringResource(R.string.settings_backup_wifi_only_summary),
            checked = state.wifiOnly,
            onCheckedChange = actions.onWifiOnly,
        )
        SettingsSwitchRow(
            title = stringResource(R.string.settings_backup_charging),
            summary = stringResource(R.string.settings_backup_charging_summary),
            checked = state.requireCharging,
            onCheckedChange = actions.onRequireCharging,
        )
        BackupFrequency.entries.forEach { frequency ->
            SettingsRadioRow(
                label = stringResource(frequency.labelRes()),
                selected = frequency == state.frequency,
                onSelect = { actions.onFrequency(frequency) },
            )
        }
    }
}

private fun BackupMethod.labelRes() = when (this) {
    BackupMethod.None -> R.string.settings_backup_method_none
    BackupMethod.RecoveryKey -> R.string.settings_backup_method_key
    BackupMethod.Passkey -> R.string.settings_backup_method_passkey
}

private fun BackupFrequency.labelRes() = when (this) {
    BackupFrequency.Daily -> R.string.settings_backup_daily
    BackupFrequency.Weekly -> R.string.settings_backup_weekly
}

private fun BackupVerificationStatus.labelRes() = when (this) {
    BackupVerificationStatus.Never -> R.string.settings_backup_health_never
    BackupVerificationStatus.Healthy -> R.string.settings_backup_health_ok
    BackupVerificationStatus.Corrupt -> R.string.settings_backup_health_corrupt
    BackupVerificationStatus.WrongKey -> R.string.settings_backup_health_wrong_key
    BackupVerificationStatus.Unreachable -> R.string.settings_backup_health_unreachable
}

@Composable
private fun BackupVerificationStatus.color() = when (this) {
    BackupVerificationStatus.Healthy -> AetherTheme.colors.online
    BackupVerificationStatus.Never -> AetherTheme.colors.inkSecondary
    else -> AetherTheme.colors.error
}

private fun BackupMessage.textRes() = when (this) {
    BackupMessage.Enabled -> R.string.settings_backup_msg_enabled
    BackupMessage.Disabled -> R.string.settings_backup_msg_disabled
    BackupMessage.Queued -> R.string.settings_backup_msg_queued
    BackupMessage.PasskeyCancelled -> R.string.settings_backup_msg_passkey_cancelled
    BackupMessage.PasskeyUnsupported -> R.string.settings_backup_msg_passkey_unsupported
    BackupMessage.PasskeyFailed -> R.string.settings_backup_msg_passkey_failed
    BackupMessage.KeyMatches -> R.string.settings_backup_msg_key_ok
    BackupMessage.KeyMismatch -> R.string.settings_backup_msg_key_bad
    BackupMessage.Copied -> R.string.settings_backup_msg_copied
}

object BackupTestTags {
    const val CREATE_KEY = "backup-create-key"
    const val USE_PASSKEY = "backup-use-passkey"
    const val KEY_GRID = "backup-key-grid"
    const val ACK = "backup-ack"
    const val NEXT = "backup-next"
    const val KEY_FIELD = "backup-key-field"
    const val CHECK_FIELD = "backup-check-field"
    const val CONFIRM_KEY = "backup-confirm-key"
    const val BACK_UP_NOW = "backup-now"
    const val VERIFY = "backup-verify"
    const val DISABLE = "backup-disable"
    const val CONFIRM_DISABLE = "backup-confirm-disable"
    const val MESSAGE = "backup-message"
}
