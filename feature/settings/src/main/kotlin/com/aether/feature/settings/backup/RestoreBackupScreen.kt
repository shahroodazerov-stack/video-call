package com.aether.feature.settings.backup

import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.credentials.exceptions.GetCredentialUnsupportedException
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aether.core.designsystem.controls.AetherDialog
import com.aether.core.designsystem.controls.AetherMeter
import com.aether.core.designsystem.controls.PlayBubble
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.icon.image
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.feature.settings.R
import com.aether.feature.settings.ui.SettingsMargin
import com.aether.feature.settings.ui.SettingsPrimaryButton
import com.aether.feature.settings.ui.SettingsScreenScaffold
import com.aether.feature.settings.ui.SettingsSecondaryButton
import com.aether.feature.settings.ui.SettingsSection

/** The restore step of sign-up. [onDone] runs at once when the account has no backup. */
@Composable
fun RestoreBackupRoute(onDone: () -> Unit, viewModel: RestoreBackupViewModel = hiltViewModel()) {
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
    val done by rememberUpdatedState(onDone)
    LaunchedEffect(state.step) { if (state.step == RestoreStep.Done) done() }
    SecureWindow(enabled = state.step == RestoreStep.Offer && !state.withPasskey)
    BackHandler(enabled = state.step == RestoreStep.Restoring) {}
    RestoreBackupScreen(
        state = state,
        onRestoreWithKey = viewModel::restoreWithKey,
        onUsePasskey = viewModel::startPasskey,
        onRetry = viewModel::check,
        onSkip = viewModel::skip,
    )
}

@Composable
fun RestoreBackupScreen(
    state: RestoreUiState,
    onRestoreWithKey: (String) -> Unit,
    onUsePasskey: () -> Unit,
    onRetry: () -> Unit,
    onSkip: () -> Unit,
) {
    var confirmSkip by rememberSaveable { mutableStateOf(false) }
    SettingsScreenScaffold(title = stringResource(R.string.settings_restore_title), onBack = null) {
        item {
            Column(
                Modifier.fillMaxWidth().padding(horizontal = SettingsMargin, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                    when (state.step) {
                        RestoreStep.Checking, RestoreStep.Done ->
                            Waiting(stringResource(R.string.settings_restore_checking), progress = null)
                        RestoreStep.Restoring -> Waiting(stringResource(R.string.settings_restore_running), state.progress)
                        RestoreStep.Unreachable -> Unreachable(onRetry)
                        RestoreStep.Offer -> Offer(state, onRestoreWithKey, onUsePasskey)
                    }
                    if (state.step == RestoreStep.Offer || state.step == RestoreStep.Unreachable) {
                        SettingsSecondaryButton(
                            text = stringResource(R.string.settings_restore_skip),
                            onClick = { confirmSkip = true },
                            modifier = Modifier.fillMaxWidth().testTag(RestoreTestTags.SKIP),
                        )
                    }
            }
        }
    }
    if (confirmSkip) SkipDialog(onConfirm = onSkip, onDismiss = { confirmSkip = false })
}

@Composable
private fun Waiting(text: String, progress: Float?) {
    Column(
        Modifier.fillMaxWidth().padding(vertical = 40.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(28.dp),
    ) {
        PlayBubble(size = 196.dp, seed = 6.3f) {
            Icon(AetherIcon.Archive.image, contentDescription = null, tint = AetherTheme.colors.ink, modifier = Modifier.size(56.dp))
        }
        Text(text, style = AetherTheme.typography.body, color = AetherTheme.colors.ink, textAlign = TextAlign.Center)
        AetherMeter(progress, Modifier.fillMaxWidth().testTag(RestoreTestTags.PROGRESS))
    }
}

@Composable
private fun Unreachable(onRetry: () -> Unit) {
    Text(stringResource(R.string.settings_restore_unreachable), style = AetherTheme.typography.body, color = AetherTheme.colors.ink)
    SettingsPrimaryButton(
        text = stringResource(R.string.settings_restore_retry),
        onClick = onRetry,
        modifier = Modifier.fillMaxWidth().testTag(RestoreTestTags.RETRY),
    )
}

@Composable
private fun Offer(state: RestoreUiState, onRestoreWithKey: (String) -> Unit, onUsePasskey: () -> Unit) {
    // Not saveable: the key must not end up in the saved instance state.
    var typed by remember { mutableStateOf("") }
    Text(
        stringResource(if (state.withPasskey) R.string.settings_restore_body_passkey else R.string.settings_restore_body_key),
        style = AetherTheme.typography.body,
        color = AetherTheme.colors.ink,
    )
    if (!state.withPasskey) {
        RecoveryKeyField(typed, { typed = it }, error = state.error?.isAboutTheKey == true, tag = RestoreTestTags.KEY_FIELD)
    }
    state.error?.let {
        Text(
            stringResource(it.text),
            style = AetherTheme.typography.bodySmall,
            color = AetherTheme.colors.error,
            modifier = Modifier.testTag(RestoreTestTags.ERROR).semantics { liveRegion = LiveRegionMode.Assertive },
        )
    }
    SettingsPrimaryButton(
        text = stringResource(if (state.withPasskey) R.string.settings_backup_use_passkey else R.string.settings_restore_action),
        onClick = { if (state.withPasskey) onUsePasskey() else onRestoreWithKey(typed) },
        enabled = state.withPasskey || typed.isNotBlank(),
        modifier = Modifier.fillMaxWidth().testTag(RestoreTestTags.RESTORE),
    )
}

@Composable
private fun SkipDialog(onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AetherDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                stringResource(R.string.settings_restore_skip_title),
                style = AetherTheme.typography.title,
                color = AetherTheme.colors.ink,
            )
        },
        text = {
            Text(
                stringResource(R.string.settings_restore_skip_body),
                style = AetherTheme.typography.body,
                color = AetherTheme.colors.inkSecondary,
            )
        },
        confirmButton = {
            SettingsPrimaryButton(
                text = stringResource(R.string.settings_restore_skip),
                onClick = {
                    onDismiss()
                    onConfirm()
                },
                modifier = Modifier.testTag(RestoreTestTags.CONFIRM_SKIP),
            )
        },
        dismissButton = { SettingsSecondaryButton(text = stringResource(R.string.settings_action_cancel), onClick = onDismiss) },
    )
}

private val RestoreError.isAboutTheKey: Boolean get() = this == RestoreError.WrongKey || this == RestoreError.NotAKey

private val RestoreError.text: Int
    get() = when (this) {
        RestoreError.WrongKey -> R.string.settings_restore_error_wrong
        RestoreError.NotAKey -> R.string.settings_restore_error_format
        RestoreError.Damaged -> R.string.settings_restore_error_damaged
        RestoreError.Connection -> R.string.settings_restore_error_connection
        RestoreError.PasskeyUnsupported -> R.string.settings_restore_error_passkey
        RestoreError.PasskeyFailed -> R.string.settings_backup_msg_passkey_failed
    }

object RestoreTestTags {
    const val KEY_FIELD = "restore-key-field"
    const val RESTORE = "restore-action"
    const val SKIP = "restore-skip"
    const val CONFIRM_SKIP = "restore-confirm-skip"
    const val RETRY = "restore-retry"
    const val PROGRESS = "restore-progress"
    const val ERROR = "restore-error"
}
