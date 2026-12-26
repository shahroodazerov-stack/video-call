package com.aether.feature.settings.security

import android.content.Context
import android.os.Build
import android.text.format.DateUtils
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Phone
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.credentials.exceptions.CreateCredentialUnsupportedException
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aether.core.crypto.keystore.KeySecurityLevel
import com.aether.core.crypto.transparency.AuditEventType
import com.aether.core.database.model.DevicePlatform
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.feature.settings.R
import com.aether.feature.settings.ui.SettingsInfoRow
import com.aether.feature.settings.ui.SettingsNavigationRow
import com.aether.feature.settings.ui.SettingsPrimaryButton
import com.aether.feature.settings.ui.SettingsScreenScaffold
import com.aether.feature.settings.ui.SettingsSecondaryButton
import com.aether.feature.settings.ui.SettingsSection
import com.aether.feature.settings.ui.SettingsSwitchRow
import com.aether.feature.settings.ui.SettingsTextField
import com.aether.feature.settings.ui.settingsTouchTarget

@Composable
fun SecurityCenterRoute(
    onBack: () -> Unit,
    onManageDevices: () -> Unit,
    viewModel: SecurityViewModel = hiltViewModel(),
    deletion: DeleteAccountViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val deletionState by deletion.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val request = state.pendingPasskeyRequestJson
    LaunchedEffect(request) {
        if (request != null) {
            val result = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                runCatching { viewModel.passkeyCreator.create(context, request) }
            } else {
                Result.failure(CreateCredentialUnsupportedException())
            }
            viewModel.onPasskeyResult(result)
        }
    }
    SecurityCenterScreen(
        state = state,
        onBack = onBack,
        actions = SecurityActions(
            onCreatePasskey = viewModel::startPasskeyCreation,
            onRemovePasskey = viewModel::removePasskey,
            onEnablePin = viewModel::enablePin,
            onChangePin = viewModel::changePin,
            onDisablePin = viewModel::disablePin,
            onPinReminders = viewModel::setPinReminders,
            onSafetyAlerts = viewModel::setSafetyNumberAlerts,
            onBlockOnVerifiedChange = viewModel::setBlockSendOnVerifiedChange,
            onIncognitoKeyboard = viewModel::setIncognitoKeyboard,
            onAppLock = viewModel::setAppLock,
            onManageDevices = onManageDevices,
            onVerifyAudit = viewModel::refreshAudit,
            onMessageShown = viewModel::consumeMessage,
            onDeleteAccount = deletion::start,
        ),
    )
    DeleteAccountDialogs(
        state = deletionState,
        actions = DeleteAccountActions(onCancel = deletion::cancel, onProceed = deletion::proceed, onConfirm = deletion::confirm),
    )
}

@androidx.compose.runtime.Stable
class SecurityActions(
    val onCreatePasskey: () -> Unit,
    val onRemovePasskey: (String) -> Unit,
    val onEnablePin: (CharArray) -> Unit,
    val onChangePin: (CharArray, CharArray) -> Unit,
    val onDisablePin: (CharArray) -> Unit,
    val onPinReminders: (Boolean) -> Unit,
    val onSafetyAlerts: (Boolean) -> Unit,
    val onBlockOnVerifiedChange: (Boolean) -> Unit,
    val onManageDevices: () -> Unit,
    val onVerifyAudit: () -> Unit,
    val onMessageShown: () -> Unit,
    val onDeleteAccount: () -> Unit,
    val onIncognitoKeyboard: (Boolean) -> Unit = {},
    val onAppLock: (Boolean) -> Unit = {},
)

private enum class PinDialogMode { Create, Change, Disable }

@Composable
fun SecurityCenterScreen(state: SecurityUiState, onBack: () -> Unit, actions: SecurityActions) {
    var pinDialog by rememberSaveable { mutableStateOf<PinDialogMode?>(null) }
    val context = LocalContext.current
    SettingsScreenScaffold(title = stringResource(R.string.settings_security_title), onBack = onBack) {
        state.message?.let { message ->
            item(key = "message") { MessageBanner(message, actions.onMessageShown) }
        }
        item(key = "keystore") { KeystoreSection(state.keystoreLevel) }
        item(key = "passkeys") { PasskeySection(state, actions, context) }
        item(key = "pin") {
            SettingsSection(
                title = stringResource(R.string.settings_security_two_step),
                footer = stringResource(R.string.settings_security_two_step_footer),
            ) {
                if (state.pin.enabled) {
                    SettingsInfoRow(stringResource(R.string.settings_security_pin_status), stringResource(R.string.settings_state_on))
                    SettingsNavigationRow(
                        title = stringResource(R.string.settings_security_change_pin),
                        onClick = { pinDialog = PinDialogMode.Change },
                    )
                    SettingsNavigationRow(
                        title = stringResource(R.string.settings_security_disable_pin),
                        onClick = { pinDialog = PinDialogMode.Disable },
                    )
                    SettingsSwitchRow(
                        title = stringResource(R.string.settings_security_pin_reminders),
                        checked = state.preferences.twoStepPinReminders,
                        onCheckedChange = actions.onPinReminders,
                    )
                } else {
                    SettingsNavigationRow(
                        title = stringResource(R.string.settings_security_enable_pin),
                        summary = stringResource(R.string.settings_security_enable_pin_summary),
                        icon = Icons.Filled.Lock,
                        onClick = { pinDialog = PinDialogMode.Create },
                        modifier = Modifier.testTag(SecurityTestTags.ENABLE_PIN),
                    )
                }
            }
        }
        item(key = "alerts") {
            SettingsSection(
                title = stringResource(R.string.settings_security_alerts_section),
                footer = pluralStringResource(
                    R.plurals.settings_security_code_changes,
                    state.securityCodeChanges,
                    state.securityCodeChanges,
                ),
            ) {
                SettingsSwitchRow(
                    title = stringResource(R.string.settings_security_alerts),
                    summary = stringResource(R.string.settings_security_alerts_summary),
                    checked = state.preferences.safetyNumberChangeAlerts,
                    onCheckedChange = actions.onSafetyAlerts,
                )
                SettingsSwitchRow(
                    title = stringResource(R.string.settings_security_block_verified),
                    summary = stringResource(R.string.settings_security_block_verified_summary),
                    checked = state.preferences.blockSendOnVerifiedChange,
                    onCheckedChange = actions.onBlockOnVerifiedChange,
                )
            }
        }
        item(key = "app_lock") { AppLockSection(state.preferences.appLock, actions.onAppLock) }
        item(key = "keyboard") {
            SettingsSection(title = stringResource(R.string.settings_security_keyboard_section)) {
                SettingsSwitchRow(
                    title = stringResource(R.string.settings_security_incognito_keyboard),
                    summary = stringResource(R.string.settings_security_incognito_keyboard_summary),
                    checked = state.preferences.incognitoKeyboard,
                    onCheckedChange = actions.onIncognitoKeyboard,
                    modifier = Modifier.testTag(SecurityTestTags.INCOGNITO_KEYBOARD),
                )
            }
        }
        item(key = "sessions") {
            SettingsSection(title = stringResource(R.string.settings_security_sessions)) {
                state.sessions.forEach { session -> SessionRow(session, context) }
                SettingsNavigationRow(
                    title = stringResource(R.string.settings_root_linked_devices),
                    icon = Icons.Filled.Phone,
                    onClick = actions.onManageDevices,
                )
            }
        }
        item(key = "audit") { AuditSection(state, actions, context) }
        item(key = "delete_account") { DeleteAccountSection(actions.onDeleteAccount) }
    }
    pinDialog?.let { mode ->
        PinDialog(
            mode = mode,
            onDismiss = { pinDialog = null },
            onConfirm = { current, new ->
                when (mode) {
                    PinDialogMode.Create -> actions.onEnablePin(new)
                    PinDialogMode.Change -> actions.onChangePin(current, new)
                    PinDialogMode.Disable -> actions.onDisablePin(current)
                }
                pinDialog = null
            },
        )
    }
}

@Composable
private fun AppLockSection(checked: Boolean, onChange: (Boolean) -> Unit) {
    val context = LocalContext.current
    val available = remember { canUseAppLock(context) }
    SettingsSection(title = stringResource(R.string.settings_security_app_lock_section)) {
        SettingsSwitchRow(
            title = stringResource(R.string.settings_security_app_lock),
            summary = stringResource(
                if (available) R.string.settings_security_app_lock_summary else R.string.settings_security_app_lock_unavailable,
            ),
            checked = checked,
            onCheckedChange = onChange,
            enabled = available || checked,
            modifier = Modifier.testTag(SecurityTestTags.APP_LOCK),
        )
    }
}

@Composable
private fun MessageBanner(message: SecurityMessage, onShown: () -> Unit) {
    val context = LocalContext.current
    val text = when (message) {
        SecurityMessage.PinEnabled -> stringResource(R.string.settings_security_msg_pin_enabled)
        SecurityMessage.PinChanged -> stringResource(R.string.settings_security_msg_pin_changed)
        SecurityMessage.PinDisabled -> stringResource(R.string.settings_security_msg_pin_disabled)
        is SecurityMessage.PinWrong -> pluralStringResource(
            R.plurals.settings_security_msg_pin_wrong,
            message.attemptsRemaining,
            message.attemptsRemaining,
        )
        is SecurityMessage.PinLocked -> stringResource(R.string.settings_security_msg_pin_locked, formatTime(context, message.untilMillis))
        SecurityMessage.PasskeyAdded -> stringResource(R.string.settings_security_msg_passkey_added)
        SecurityMessage.PasskeyCancelled -> stringResource(R.string.settings_security_msg_passkey_cancelled)
        SecurityMessage.PasskeyFailed -> stringResource(R.string.settings_security_msg_passkey_failed)
        SecurityMessage.PasskeyRemoved -> stringResource(R.string.settings_security_msg_passkey_removed)
    }
    val colors = AetherTheme.colors
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .background(colors.accent.copy(alpha = 0.14f))
            .semantics { liveRegion = LiveRegionMode.Polite }
            .padding(start = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text,
            style = AetherTheme.typography.body,
            color = colors.ink,
            modifier = Modifier.weight(1f).testTag(SecurityTestTags.MESSAGE),
        )
        SettingsSecondaryButton(
            text = stringResource(R.string.settings_action_dismiss),
            onClick = onShown,
            modifier = Modifier.padding(8.dp),
        )
    }
}

@Composable
private fun KeystoreSection(level: KeySecurityLevel?) {
    val colors = AetherTheme.colors
    val (label, detail, tint) = when (level) {
        KeySecurityLevel.STRONGBOX -> Triple(
            R.string.settings_keystore_strongbox,
            R.string.settings_keystore_strongbox_detail,
            colors.online,
        )
        KeySecurityLevel.TRUSTED_ENVIRONMENT -> Triple(R.string.settings_keystore_tee, R.string.settings_keystore_tee_detail, colors.online)
        KeySecurityLevel.SOFTWARE -> Triple(R.string.settings_keystore_software, R.string.settings_keystore_software_detail, colors.alert)
        KeySecurityLevel.UNKNOWN -> Triple(R.string.settings_keystore_unknown, R.string.settings_keystore_unknown_detail, colors.alert)
        null -> Triple(R.string.settings_keystore_checking, R.string.settings_keystore_checking_detail, colors.inkTertiary)
    }
    val title = stringResource(R.string.settings_keystore_title)
    val labelText = stringResource(label)
    val detailText = stringResource(detail)
    val description = stringResource(R.string.settings_a11y_status, title, labelText, detailText)
    SettingsSection(title = title) {
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 56.dp)
                .clearAndSetSemantics { contentDescription = description }
                .padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            StatusDot(tint)
            Column(Modifier.weight(1f)) {
                Text(labelText, style = AetherTheme.typography.bodyEmphasis, color = colors.ink)
                Text(detailText, style = AetherTheme.typography.bodySmall, color = colors.inkSecondary)
            }
        }
    }
}

@Composable
private fun StatusDot(color: Color) {
    Box(Modifier.size(14.dp).clip(CircleShape).background(color))
}

@Composable
private fun PasskeySection(state: SecurityUiState, actions: SecurityActions, context: Context) {
    SettingsSection(
        title = stringResource(R.string.settings_security_passkeys),
        footer = stringResource(R.string.settings_security_passkeys_footer),
    ) {
        if (state.passkeys.isEmpty()) {
            Text(
                stringResource(R.string.settings_security_no_passkeys),
                style = AetherTheme.typography.body,
                color = AetherTheme.colors.inkSecondary,
                modifier = Modifier.padding(16.dp),
            )
        }
        state.passkeys.forEach { passkey ->
            val removeLabel = stringResource(R.string.settings_security_remove_passkey, passkey.label)
            val created = stringResource(R.string.settings_security_passkey_created, formatTime(context, passkey.createdAtMillis))
            Row(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 56.dp)
                    .semantics(mergeDescendants = true) {
                        customActions = listOf(
                            CustomAccessibilityAction(removeLabel) {
                                actions.onRemovePasskey(passkey.credentialId)
                                true
                            },
                        )
                    }
                    .padding(start = 16.dp, end = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(passkey.label, style = AetherTheme.typography.bodyEmphasis, color = AetherTheme.colors.ink)
                    Text(created, style = AetherTheme.typography.bodySmall, color = AetherTheme.colors.inkSecondary)
                }
                IconButton(onClick = { actions.onRemovePasskey(passkey.credentialId) }, modifier = Modifier.settingsTouchTarget()) {
                    Icon(Icons.Filled.Delete, contentDescription = removeLabel, tint = AetherTheme.colors.error)
                }
            }
        }
        SettingsPrimaryButton(
            text = stringResource(R.string.settings_security_create_passkey),
            onClick = actions.onCreatePasskey,
            enabled = !state.busy,
            modifier = Modifier.padding(16.dp).fillMaxWidth().testTag(SecurityTestTags.CREATE_PASSKEY),
        )
    }
}

@Composable
private fun SessionRow(session: SessionUi, context: Context) {
    val platform = stringResource(session.platform.labelRes())
    val name = session.name ?: platform
    val detail = buildList {
        if (session.isCurrent) add(stringResource(R.string.settings_security_this_device))
        session.lastActiveAtMillis?.let { add(stringResource(R.string.settings_security_last_active, formatTime(context, it))) }
        session.locationHint?.let { add(it) }
    }.joinToString(" · ")
    SettingsInfoRow(title = name, value = detail.ifEmpty { platform })
}

internal fun DevicePlatform.labelRes(): Int = when (this) {
    DevicePlatform.ANDROID -> R.string.settings_platform_android
    DevicePlatform.IOS -> R.string.settings_platform_ios
    DevicePlatform.DESKTOP -> R.string.settings_platform_desktop
    DevicePlatform.WEB -> R.string.settings_platform_web
    DevicePlatform.WEAR -> R.string.settings_platform_wear
    DevicePlatform.UNKNOWN -> R.string.settings_platform_unknown
}

private fun AuditEventType.labelRes(): Int = when (this) {
    AuditEventType.IDENTITY_KEY_CHANGED -> R.string.settings_audit_identity_changed
    AuditEventType.SAFETY_NUMBER_VERIFIED -> R.string.settings_audit_verified
    AuditEventType.DEVICE_LINKED -> R.string.settings_audit_device_linked
    AuditEventType.DEVICE_UNLINKED -> R.string.settings_audit_device_unlinked
    AuditEventType.KT_VERIFIED -> R.string.settings_audit_kt_verified
    AuditEventType.KT_FAILURE -> R.string.settings_audit_kt_failure
}

@Composable
private fun AuditSection(state: SecurityUiState, actions: SecurityActions, context: Context) {
    val colors = AetherTheme.colors
    SettingsSection(title = stringResource(R.string.settings_audit_title), footer = stringResource(R.string.settings_audit_footer)) {
        val (status, tint) = when (val integrity = state.auditIntegrity) {
            AuditIntegrity.Checking -> stringResource(R.string.settings_audit_checking) to colors.inkSecondary
            is AuditIntegrity.Intact -> pluralStringResource(
                R.plurals.settings_audit_intact,
                integrity.entries,
                integrity.entries,
            ) to colors.online
            is AuditIntegrity.Tampered -> stringResource(R.string.settings_audit_tampered, integrity.atSequence) to colors.error
        }
        SettingsInfoRow(title = stringResource(R.string.settings_audit_integrity), value = status, valueColor = tint)
        state.auditEntries.forEach { entry ->
            SettingsInfoRow(title = stringResource(entry.type.labelRes()), value = formatTime(context, entry.atMillis))
        }
        SettingsSecondaryButton(
            text = stringResource(R.string.settings_audit_verify),
            onClick = actions.onVerifyAudit,
            modifier = Modifier.padding(16.dp).fillMaxWidth(),
        )
    }
}

@Composable
private fun PinDialog(mode: PinDialogMode, onDismiss: () -> Unit, onConfirm: (CharArray, CharArray) -> Unit) {
    var current by rememberSaveable { mutableStateOf("") }
    var new by rememberSaveable { mutableStateOf("") }
    var confirm by rememberSaveable { mutableStateOf("") }
    val needsCurrent = mode != PinDialogMode.Create
    val needsNew = mode != PinDialogMode.Disable
    val valid = (!needsCurrent || TwoStepPinManager.isValidPin(current.toCharArray())) &&
        (!needsNew || (TwoStepPinManager.isValidPin(new.toCharArray()) && new == confirm))
    val digitsOnly: (String) -> String = { input -> input.filter(Char::isDigit).take(TwoStepPinManager.PIN_LENGTH) }
    val title = when (mode) {
        PinDialogMode.Create -> R.string.settings_security_enable_pin
        PinDialogMode.Change -> R.string.settings_security_change_pin
        PinDialogMode.Disable -> R.string.settings_security_disable_pin
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(28.dp),
        containerColor = AetherTheme.colors.surfaceElevated,
        title = { Text(stringResource(title), style = AetherTheme.typography.title, color = AetherTheme.colors.ink) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    stringResource(R.string.settings_security_pin_hint),
                    style = AetherTheme.typography.bodySmall,
                    color = AetherTheme.colors.inkSecondary,
                )
                if (needsCurrent) PinField(
                    current,
                    { current = digitsOnly(it) },
                    stringResource(R.string.settings_security_current_pin),
                    SecurityTestTags.PIN_CURRENT,
                )
                if (needsNew) {
                    PinField(new, { new = digitsOnly(it) }, stringResource(R.string.settings_security_new_pin), SecurityTestTags.PIN_NEW)
                    PinField(
                        confirm,
                        { confirm = digitsOnly(it) },
                        stringResource(R.string.settings_security_confirm_pin),
                        SecurityTestTags.PIN_CONFIRM,
                    )
                    if (confirm.length == TwoStepPinManager.PIN_LENGTH && confirm != new) {
                        Text(
                            stringResource(R.string.settings_security_pin_mismatch),
                            style = AetherTheme.typography.bodySmall,
                            color = AetherTheme.colors.error,
                        )
                    }
                }
            }
        },
        confirmButton = {
            SettingsPrimaryButton(
                text = stringResource(R.string.settings_action_save),
                enabled = valid,
                onClick = { onConfirm(current.toCharArray(), new.toCharArray()) },
                modifier = Modifier.testTag(SecurityTestTags.PIN_SAVE),
            )
        },
        dismissButton = { SettingsSecondaryButton(text = stringResource(R.string.settings_action_cancel), onClick = onDismiss) },
    )
}

@Composable
internal fun PinField(value: String, onChange: (String) -> Unit, label: String, tag: String) {
    SettingsTextField(
        value = value,
        onValueChange = onChange,
        label = label,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
        visualTransformation = PasswordVisualTransformation(),
        textStyle = AetherTheme.typography.safetyNumber,
        fieldTag = tag,
    )
}

internal fun formatTime(context: Context, millis: Long): String = DateUtils.formatDateTime(
    context,
    millis,
    DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_ABBREV_MONTH,
)

object SecurityTestTags {
    const val ENABLE_PIN = "security-enable-pin"
    const val CREATE_PASSKEY = "security-create-passkey"
    const val PIN_CURRENT = "security-pin-current"
    const val PIN_NEW = "security-pin-new"
    const val PIN_CONFIRM = "security-pin-confirm"
    const val PIN_SAVE = "security-pin-save"
    const val INCOGNITO_KEYBOARD = "security-incognito-keyboard"
    const val MESSAGE = "security-message"
    const val APP_LOCK = "security-app-lock"
}
