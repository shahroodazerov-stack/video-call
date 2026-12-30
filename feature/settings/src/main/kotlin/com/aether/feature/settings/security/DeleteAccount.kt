package com.aether.feature.settings.security

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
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
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import com.aether.core.designsystem.controls.AetherDialog
import com.aether.core.designsystem.controls.BubbleLoader
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.icon.image
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.feature.settings.R
import com.aether.feature.settings.ui.SettingsNavigationRow
import com.aether.feature.settings.ui.SettingsPrimaryButton
import com.aether.feature.settings.ui.SettingsSecondaryButton
import com.aether.feature.settings.ui.SettingsSection
import com.aether.feature.settings.ui.settingsTouchTarget

/** The Security Center's last section: the entry point of account deletion. */
@Composable
internal fun DeleteAccountSection(onDelete: () -> Unit) {
    SettingsSection(
        title = stringResource(R.string.settings_delete_account_section),
        footer = stringResource(R.string.settings_delete_account_footer),
    ) {
        SettingsNavigationRow(
            title = stringResource(R.string.settings_delete_account_section),
            summary = stringResource(R.string.settings_delete_account_row_summary),
            icon = AetherIcon.Delete.image,
            iconTint = AetherTheme.colors.error,
            onClick = onDelete,
            modifier = Modifier.testTag(DeleteAccountTestTags.ENTRY),
        )
    }
}

/** Callbacks of [DeleteAccountDialogs]. */
@androidx.compose.runtime.Stable
class DeleteAccountActions(
    val onCancel: () -> Unit,
    val onProceed: () -> Unit,
    val onConfirm: (CharArray?) -> Unit,
)

/**
 * The two-step confirmation: step 1 lists what deletion removes and that it is permanent; step 2 asks for the final
 * confirmation (with the two-step PIN when the account has one) and shows progress and errors.
 */
@Composable
fun DeleteAccountDialogs(state: DeleteAccountUiState, actions: DeleteAccountActions) {
    when (state.step) {
        DeleteAccountStep.Idle -> Unit
        DeleteAccountStep.Explain -> ExplainDialog(actions)
        DeleteAccountStep.Confirm, DeleteAccountStep.Deleting, DeleteAccountStep.Deleted -> ConfirmDialog(state, actions)
    }
}

@Composable
private fun ExplainDialog(actions: DeleteAccountActions) {
    AetherDialog(
        onDismissRequest = actions.onCancel,
        title = { DialogTitle(stringResource(R.string.settings_delete_account_explain_title)) },
        text = {
            Text(
                stringResource(R.string.settings_delete_account_explain_body),
                style = AetherTheme.typography.body,
                color = AetherTheme.colors.ink,
                modifier = Modifier.verticalScroll(rememberScrollState()).testTag(DeleteAccountTestTags.EXPLANATION),
            )
        },
        confirmButton = {
            SettingsPrimaryButton(
                text = stringResource(R.string.settings_delete_account_continue),
                onClick = actions.onProceed,
                modifier = Modifier.testTag(DeleteAccountTestTags.CONTINUE),
            )
        },
        dismissButton = { SettingsSecondaryButton(text = stringResource(R.string.settings_action_cancel), onClick = actions.onCancel) },
    )
}

@Composable
private fun ConfirmDialog(state: DeleteAccountUiState, actions: DeleteAccountActions) {
    val busy = state.step != DeleteAccountStep.Confirm
    Dialog(onDismissRequest = { if (!busy) actions.onCancel() }) {
        Surface(shape = RoundedCornerShape(28.dp), color = AetherTheme.colors.surfaceElevated) {
            DeleteAccountConfirmContent(state, actions)
        }
    }
}

/**
 * Step 2 of the flow (the body of its dialog): final warning, the two-step PIN when required, errors, progress and
 * the destructive button.
 */
@Composable
internal fun DeleteAccountConfirmContent(state: DeleteAccountUiState, actions: DeleteAccountActions) {
    var pin by rememberSaveable { mutableStateOf("") }
    val busy = state.step != DeleteAccountStep.Confirm
    val canConfirm = !busy && (!state.pinRequired || TwoStepPinManager.isValidPin(pin.toCharArray()))
    Column(
        Modifier.padding(24.dp).verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        DialogTitle(stringResource(R.string.settings_delete_account_confirm_title))
        Text(
            stringResource(R.string.settings_delete_account_confirm_body),
            style = AetherTheme.typography.body,
            color = AetherTheme.colors.ink,
        )
        if (state.pinRequired) {
            Text(
                stringResource(R.string.settings_delete_account_confirm_pin),
                style = AetherTheme.typography.bodySmall,
                color = AetherTheme.colors.inkSecondary,
            )
            PinField(
                pin,
                { input -> pin = input.filter(Char::isDigit).take(TwoStepPinManager.PIN_LENGTH) },
                stringResource(R.string.settings_delete_account_pin_label),
                DeleteAccountTestTags.PIN,
            )
        }
        state.error?.let { ErrorText(it) }
        if (busy) Progress()
        Row(
            Modifier.align(Alignment.End),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SettingsSecondaryButton(text = stringResource(R.string.settings_action_cancel), onClick = actions.onCancel, enabled = !busy)
            DestructiveButton(
                text = stringResource(R.string.settings_delete_account_confirm_button),
                enabled = canConfirm,
                onClick = {
                    val entered = if (state.pinRequired) pin.toCharArray() else null
                    pin = ""
                    actions.onConfirm(entered)
                },
                modifier = Modifier.testTag(DeleteAccountTestTags.CONFIRM),
            )
        }
    }
}

@Composable
private fun DialogTitle(text: String) {
    Text(text, style = AetherTheme.typography.title, color = AetherTheme.colors.ink)
}

@Composable
private fun ErrorText(error: DeleteAccountError) {
    val text = when (error) {
        DeleteAccountError.Network -> stringResource(R.string.settings_delete_account_error_network)
        DeleteAccountError.PinRequired -> stringResource(R.string.settings_delete_account_error_pin_required)
        is DeleteAccountError.WrongPin -> pluralStringResource(
            R.plurals.settings_security_msg_pin_wrong,
            error.attemptsRemaining,
            error.attemptsRemaining,
        )
        DeleteAccountError.PinRejected -> stringResource(R.string.settings_delete_account_error_pin_rejected)
        is DeleteAccountError.PinLocked -> stringResource(
            R.string.settings_security_msg_pin_locked,
            formatTime(LocalContext.current, error.untilMillis),
        )
        DeleteAccountError.RateLimited -> stringResource(R.string.settings_delete_account_error_rate_limited)
        DeleteAccountError.NotPrimary -> stringResource(R.string.settings_delete_account_error_not_primary)
    }
    Text(
        text,
        style = AetherTheme.typography.bodySmall,
        color = AetherTheme.colors.error,
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Assertive }.testTag(DeleteAccountTestTags.ERROR),
    )
}

@Composable
private fun Progress() {
    Row(
        Modifier.semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite }.testTag(DeleteAccountTestTags.PROGRESS),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        BubbleLoader()
        Text(
            stringResource(R.string.settings_delete_account_deleting),
            style = AetherTheme.typography.bodySmall,
            color = AetherTheme.colors.inkSecondary,
        )
    }
}

/** Filled pill button in the error colour for the irreversible action. */
@Composable
private fun DestructiveButton(text: String, enabled: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val colors = AetherTheme.colors
    val shape = RoundedCornerShape(24.dp)
    Box(
        modifier = modifier
            .settingsTouchTarget()
            .clip(shape)
            .background(if (enabled) colors.error else colors.inkTertiary.copy(alpha = 0.3f))
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 20.dp, vertical = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, style = AetherTheme.typography.label, color = if (enabled) Color.White else colors.inkSecondary)
    }
}

object DeleteAccountTestTags {
    const val ENTRY = "delete-account-entry"
    const val EXPLANATION = "delete-account-explanation"
    const val CONTINUE = "delete-account-continue"
    const val PIN = "delete-account-pin"
    const val CONFIRM = "delete-account-confirm"
    const val ERROR = "delete-account-error"
    const val PROGRESS = "delete-account-progress"
}
