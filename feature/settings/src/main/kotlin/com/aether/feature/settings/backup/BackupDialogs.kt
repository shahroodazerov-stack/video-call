package com.aether.feature.settings.backup

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.PersistableBundle
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.feature.settings.R
import com.aether.feature.settings.ui.SettingsPrimaryButton
import com.aether.feature.settings.ui.SettingsSecondaryButton
import com.aether.feature.settings.ui.SettingsSwitchRow
import com.aether.feature.settings.ui.SettingsTextField

private const val KEY_GROUPS_PER_LINE = 4

/** Two-step recovery-key setup: reveal (copy + acknowledge) then confirm by re-typing. */
@Composable
internal fun RecoverySetupDialog(setup: RecoverySetupUi, actions: RecoverySetupActions) {
    var typed by remember(setup.formattedKey) { mutableStateOf("") }
    val reveal = setup.step == RecoverySetupStep.Reveal
    AlertDialog(
        onDismissRequest = actions.onCancel,
        shape = RoundedCornerShape(28.dp),
        containerColor = AetherTheme.colors.surfaceElevated,
        title = {
            Text(
                stringResource(if (reveal) R.string.settings_backup_key_title else R.string.settings_backup_confirm_title),
                style = AetherTheme.typography.title,
                color = AetherTheme.colors.ink,
            )
        },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (reveal) {
                    RevealStep(setup, actions.onAcknowledge, actions.onCopied)
                } else {
                    ConfirmStep(typed, { typed = it }, setup.confirmError)
                }
            }
        },
        confirmButton = {
            if (reveal) {
                SettingsPrimaryButton(
                    text = stringResource(R.string.settings_backup_next),
                    onClick = actions.onNext,
                    enabled = setup.savedAcknowledged,
                    modifier = Modifier.testTag(BackupTestTags.NEXT),
                )
            } else {
                SettingsPrimaryButton(
                    text = stringResource(R.string.settings_backup_turn_on),
                    onClick = { actions.onConfirmKey(typed) },
                    enabled = typed.isNotBlank(),
                    modifier = Modifier.testTag(BackupTestTags.CONFIRM_KEY),
                )
            }
        },
        dismissButton = {
            SettingsSecondaryButton(
                text = stringResource(if (reveal) R.string.settings_action_cancel else R.string.settings_backup_back),
                onClick = if (reveal) actions.onCancel else actions.onBackToReveal,
            )
        },
    )
}

@Composable
private fun RevealStep(setup: RecoverySetupUi, onAcknowledge: (Boolean) -> Unit, onCopied: () -> Unit) {
    val context = LocalContext.current
    Text(
        stringResource(R.string.settings_backup_key_body),
        style = AetherTheme.typography.body,
        color = AetherTheme.colors.inkSecondary,
    )
    val groups = setup.formattedKey.split(' ')
    val description = stringResource(R.string.settings_backup_key_description, groups.joinToString(", "))
    Column(
        Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp)
            .semantics { contentDescription = description }
            .testTag(BackupTestTags.KEY_GRID),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        groups.chunked(KEY_GROUPS_PER_LINE).forEach { line ->
            Text(line.joinToString("  "), style = AetherTheme.typography.safetyNumber, color = AetherTheme.colors.ink)
        }
    }
    SettingsSecondaryButton(
        text = stringResource(R.string.settings_backup_copy),
        onClick = {
            copySensitive(context, context.getString(R.string.settings_backup_key_clip_label), setup.formattedKey)
            onCopied()
        },
        modifier = Modifier.fillMaxWidth(),
    )
    SettingsSwitchRow(
        title = stringResource(R.string.settings_backup_saved_ack),
        checked = setup.savedAcknowledged,
        onCheckedChange = onAcknowledge,
        modifier = Modifier.testTag(BackupTestTags.ACK),
    )
}

@Composable
private fun ConfirmStep(typed: String, onTyped: (String) -> Unit, error: Boolean) {
    Text(
        stringResource(R.string.settings_backup_confirm_body),
        style = AetherTheme.typography.body,
        color = AetherTheme.colors.inkSecondary,
    )
    RecoveryKeyField(typed, onTyped, error, BackupTestTags.KEY_FIELD)
    if (error) {
        Text(
            stringResource(R.string.settings_backup_confirm_error),
            style = AetherTheme.typography.bodySmall,
            color = AetherTheme.colors.error,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Assertive },
        )
    }
}

@Composable
internal fun RecoveryKeyField(value: String, onValueChange: (String) -> Unit, error: Boolean, tag: String) {
    SettingsTextField(
        value = value,
        onValueChange = onValueChange,
        label = stringResource(R.string.settings_backup_key_field),
        singleLine = false,
        isError = error,
        textStyle = AetherTheme.typography.safetyNumber,
        keyboardOptions = KeyboardOptions(
            capitalization = KeyboardCapitalization.None,
            autoCorrectEnabled = false,
            keyboardType = KeyboardType.Password,
            imeAction = ImeAction.Done,
        ),
        fieldTag = tag,
    )
}

/** "Test my recovery key": re-entry compared in constant time against the stored key. */
@Composable
internal fun KeyCheckDialog(onCheck: (String) -> Unit, onDismiss: () -> Unit) {
    var typed by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(28.dp),
        containerColor = AetherTheme.colors.surfaceElevated,
        title = { Text(
            stringResource(R.string.settings_backup_test_key),
            style = AetherTheme.typography.title,
            color = AetherTheme.colors.ink,
        ) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    stringResource(R.string.settings_backup_test_key_body),
                    style = AetherTheme.typography.body,
                    color = AetherTheme.colors.inkSecondary,
                )
                RecoveryKeyField(typed, { typed = it }, error = false, tag = BackupTestTags.CHECK_FIELD)
            }
        },
        confirmButton = {
            SettingsPrimaryButton(
                text = stringResource(R.string.settings_backup_check),
                onClick = {
                    onCheck(typed)
                    onDismiss()
                },
                enabled = typed.isNotBlank(),
            )
        },
        dismissButton = { SettingsSecondaryButton(text = stringResource(R.string.settings_action_cancel), onClick = onDismiss) },
    )
}

@Composable
internal fun DisableBackupDialog(onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(28.dp),
        containerColor = AetherTheme.colors.surfaceElevated,
        title = { Text(
            stringResource(R.string.settings_backup_disable_title),
            style = AetherTheme.typography.title,
            color = AetherTheme.colors.ink,
        ) },
        text = {
            Text(
                stringResource(R.string.settings_backup_disable_body),
                style = AetherTheme.typography.body,
                color = AetherTheme.colors.inkSecondary,
            )
        },
        confirmButton = {
            SettingsPrimaryButton(
                text = stringResource(R.string.settings_backup_disable),
                onClick = {
                    onConfirm()
                    onDismiss()
                },
                modifier = Modifier.testTag(BackupTestTags.CONFIRM_DISABLE),
            )
        },
        dismissButton = { SettingsSecondaryButton(text = stringResource(R.string.settings_action_cancel), onClick = onDismiss) },
    )
}

/** Copies with the "sensitive" flag so keyboards and the clipboard preview do not display the key. */
private fun copySensitive(context: Context, label: String, text: String) {
    val clipboard = context.getSystemService(ClipboardManager::class.java) ?: return
    val clip = ClipData.newPlainText(label, text)
    val key = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) ClipDescription.EXTRA_IS_SENSITIVE else LEGACY_SENSITIVE_EXTRA
    clip.description.extras = PersistableBundle().apply { putBoolean(key, true) }
    clipboard.setPrimaryClip(clip)
}

private const val LEGACY_SENSITIVE_EXTRA = "android.content.extra.IS_SENSITIVE"
