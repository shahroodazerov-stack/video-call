package com.aether.feature.settings.report

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aether.core.designsystem.controls.AetherTray
import com.aether.core.designsystem.matter.MatterShape
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.network.report.ReportReason
import com.aether.feature.settings.R
import com.aether.feature.settings.ui.SettingsMargin
import com.aether.feature.settings.ui.SettingsPrimaryButton
import com.aether.feature.settings.ui.SettingsRadioRow
import com.aether.feature.settings.ui.SettingsScreenScaffold
import com.aether.feature.settings.ui.SettingsSection
import com.aether.feature.settings.ui.SettingsSwitchRow
import com.aether.feature.settings.ui.SettingsTextField

object ReportTestTags {
    const val NOTE = "report-note"
    const val INCLUDE = "report-include"
    const val BLOCK = "report-block"
    const val SEND = "report-send"
    const val ERROR = "report-error"
    const val DONE = "report-done"
    fun reason(reason: ReportReason) = "report-reason-${reason.name}"
}

@Stable
class ReportActions(
    val onReason: (ReportReason) -> Unit,
    val onNote: (String) -> Unit,
    val onIncludeMessages: (Boolean) -> Unit,
    val onBlock: (Boolean) -> Unit,
    val onSend: () -> Unit,
)

@Composable
fun ReportRoute(onBack: () -> Unit, viewModel: ReportViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val actions = remember(viewModel) {
        ReportActions(viewModel::onReason, viewModel::onNote, viewModel::onIncludeMessages, viewModel::onBlock, viewModel::send)
    }
    ReportScreen(state, actions, onBack)
}

@Composable
fun ReportScreen(state: ReportUiState, actions: ReportActions, onBack: () -> Unit) {
    SettingsScreenScaffold(title = stringResource(R.string.report_title, state.name), onBack = onBack) {
        if (state.sent) {
            item(key = "sent") {
                Note(stringResource(R.string.report_sent), Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            }
            item(key = "done") {
                SettingsPrimaryButton(
                    stringResource(R.string.report_done),
                    onBack,
                    Modifier.fillMaxWidth().padding(horizontal = SettingsMargin).testTag(ReportTestTags.DONE),
                )
            }
            return@SettingsScreenScaffold
        }
        item(key = "reasons") {
            SettingsSection(title = stringResource(R.string.report_reason_title), modifier = Modifier.selectableGroup()) {
                ReportReason.entries.forEach { reason ->
                    SettingsRadioRow(
                        label = stringResource(reason.label()),
                        selected = state.reason == reason,
                        onSelect = { actions.onReason(reason) },
                        modifier = Modifier.testTag(ReportTestTags.reason(reason)),
                    )
                }
            }
        }
        item(key = "note") {
            SettingsTextField(
                value = state.note,
                onValueChange = actions.onNote,
                label = stringResource(R.string.report_note),
                singleLine = false,
                modifier = Modifier.fillMaxWidth().padding(horizontal = SettingsMargin),
                fieldTag = ReportTestTags.NOTE,
            )
        }
        if (state.messages.isNotEmpty()) item(key = "messages") { MessagesSection(state, actions) }
        if (!state.alreadyBlocked) {
            item(key = "block") {
                SettingsSection(title = null) {
                    SettingsSwitchRow(
                        title = stringResource(R.string.report_block, state.name),
                        summary = stringResource(R.string.report_block_body),
                        checked = state.block,
                        onCheckedChange = actions.onBlock,
                        modifier = Modifier.testTag(ReportTestTags.BLOCK),
                    )
                }
            }
        }
        state.error?.let { error ->
            item(key = "error") {
                Text(
                    stringResource(error.message()),
                    style = AetherTheme.typography.body,
                    color = AetherTheme.colors.error,
                    modifier = Modifier.padding(horizontal = SettingsMargin).testTag(ReportTestTags.ERROR)
                        .semantics { liveRegion = LiveRegionMode.Polite },
                )
            }
        }
        item(key = "send") {
            SettingsPrimaryButton(
                text = stringResource(if (state.sending) R.string.report_sending else R.string.report_send),
                onClick = actions.onSend,
                enabled = state.canSend,
                modifier = Modifier.fillMaxWidth().padding(horizontal = SettingsMargin).testTag(ReportTestTags.SEND),
            )
        }
    }
}

@Composable
private fun MessagesSection(state: ReportUiState, actions: ReportActions) {
    SettingsSection(title = stringResource(R.string.report_messages_title)) {
        SettingsSwitchRow(
            title = stringResource(R.string.report_messages_include),
            summary = stringResource(R.string.report_messages_body),
            checked = state.includeMessages,
            onCheckedChange = actions.onIncludeMessages,
            modifier = Modifier.testTag(ReportTestTags.INCLUDE),
        )
        if (state.includeMessages) {
            state.messages.forEach { message ->
                AetherTray(
                    shape = MatterShape.Field,
                    matter = AetherTheme.matter.theirs,
                    modifier = Modifier.padding(horizontal = SettingsMargin, vertical = 4.dp),
                ) {
                    Text(
                        message.text ?: stringResource(R.string.report_message_media),
                        style = AetherTheme.typography.body,
                        color = AetherTheme.colors.onIncomingBubble,
                        maxLines = MESSAGE_LINES,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun Note(text: String, modifier: Modifier = Modifier) {
    Text(
        text,
        style = AetherTheme.typography.body,
        color = AetherTheme.colors.ink,
        modifier = modifier.padding(horizontal = SettingsMargin),
    )
}

@StringRes
private fun ReportReason.label(): Int = when (this) {
    ReportReason.Spam -> R.string.report_reason_spam
    ReportReason.Scam -> R.string.report_reason_scam
    ReportReason.Harassment -> R.string.report_reason_harassment
    ReportReason.Hate -> R.string.report_reason_hate
    ReportReason.Violence -> R.string.report_reason_violence
    ReportReason.Sexual -> R.string.report_reason_sexual
    ReportReason.ChildSafety -> R.string.report_reason_child_safety
    ReportReason.SelfHarm -> R.string.report_reason_self_harm
    ReportReason.Impersonation -> R.string.report_reason_impersonation
    ReportReason.Illegal -> R.string.report_reason_illegal
    ReportReason.Other -> R.string.report_reason_other
}

@StringRes
private fun ReportError.message(): Int = when (this) {
    ReportError.TooMany -> R.string.report_error_too_many
    ReportError.Unreachable -> R.string.report_error_unreachable
    ReportError.Refused -> R.string.report_error_refused
}

private const val MESSAGE_LINES = 3
