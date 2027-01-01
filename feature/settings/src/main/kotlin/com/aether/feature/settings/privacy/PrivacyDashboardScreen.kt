package com.aether.feature.settings.privacy

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aether.core.database.prefs.AudienceRule
import com.aether.core.database.prefs.PrivacySetting
import com.aether.core.designsystem.avatar.AetherAvatar
import com.aether.core.designsystem.avatar.AvatarUiModel
import com.aether.core.designsystem.controls.AetherRow
import com.aether.core.designsystem.controls.SelectionBead
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.icon.image
import com.aether.core.designsystem.sheet.AetherBottomSheet
import com.aether.core.designsystem.sheet.SheetDetent
import com.aether.core.designsystem.sheet.SheetTitle
import com.aether.core.designsystem.sheet.rememberAetherSheetState
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.feature.settings.R
import com.aether.feature.settings.ui.SettingsNavigationRow
import com.aether.feature.settings.ui.SettingsNote
import com.aether.feature.settings.ui.SettingsPrimaryButton
import com.aether.feature.settings.ui.SettingsRadioRow
import com.aether.feature.settings.ui.SettingsScreenScaffold
import com.aether.feature.settings.ui.SettingsSecondaryButton
import com.aether.feature.settings.ui.SettingsSection
import com.aether.feature.settings.ui.SettingsTextField
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.ImmutableSet
import kotlinx.coroutines.launch

@Composable
fun PrivacyDashboardRoute(
    onBack: () -> Unit,
    viewModel: PrivacyViewModel = hiltViewModel(),
    maximum: MaximumPrivacyViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    PrivacyDashboardScreen(
        state = state,
        onBack = onBack,
        actions = PrivacyActions(
            onRuleSelected = viewModel::setRule,
            onExceptionsSaved = viewModel::setExceptions,
            onSilenceUnknownCallers = viewModel::setSilenceUnknownCallers,
            onProtectIpAddress = viewModel::setProtectIpAddressInCalls,
            onSuspiciousLinkWarnings = viewModel::setSuspiciousLinkWarnings,
            onUnblock = viewModel::unblock,
        ),
        maximumPrivacy = MaximumPrivacyUi(maximum.on) { on ->
            maximum.save(on)
            restartApp(context)
        }.takeIf { maximum.available },
    )
}

/** Callbacks of the privacy screen, grouped so the composable stays skippable. */
@androidx.compose.runtime.Stable
class PrivacyActions(
    val onRuleSelected: (PrivacySetting, AudienceRule) -> Unit,
    val onExceptionsSaved: (PrivacySetting, Set<String>) -> Unit,
    val onSilenceUnknownCallers: (Boolean) -> Unit,
    val onProtectIpAddress: (Boolean) -> Unit,
    val onSuspiciousLinkWarnings: (Boolean) -> Unit,
    val onUnblock: (String) -> Unit = {},
)

@Composable
fun PrivacyDashboardScreen(
    state: PrivacyUiState,
    onBack: () -> Unit,
    actions: PrivacyActions,
    maximumPrivacy: MaximumPrivacyUi? = null,
) {
    var editing by rememberSaveable { mutableStateOf<PrivacySetting?>(null) }
    var pickingExceptions by rememberSaveable { mutableStateOf(false) }
    val sheetState = rememberAetherSheetState()
    val motion = AetherTheme.motion
    val scope = rememberCoroutineScope()
    LaunchedEffect(editing) {
        sheetState.animateTo(if (editing == null) SheetDetent.Hidden else SheetDetent.Expanded, motion.sheetDetent())
    }
    val dismiss: () -> Unit = {
        scope.launch {
            sheetState.animateTo(SheetDetent.Hidden, motion.sheetDetent())
            editing = null
            pickingExceptions = false
        }
    }
    SettingsScreenScaffold(
        title = stringResource(R.string.settings_privacy_title),
        onBack = onBack,
        overlay = {
            val current = editing
            AetherBottomSheet(state = sheetState, onDismissRequest = dismiss) {
                if (current != null) {
                    val row = state.audiences.firstOrNull { it.setting == current }
                    if (row != null && pickingExceptions) {
                        ExceptionPicker(
                            setting = current,
                            contacts = state.contacts,
                            initial = row.exceptions,
                            onSave = { ids ->
                                actions.onExceptionsSaved(current, ids)
                                dismiss()
                            },
                            onCancel = { pickingExceptions = false },
                        )
                    } else if (row != null) {
                        AudienceChooser(
                            row = row,
                            onRuleSelected = { rule ->
                                if (rule == AudienceRule.MyContactsExcept) {
                                    pickingExceptions = true
                                } else {
                                    actions.onRuleSelected(current, rule)
                                    dismiss()
                                }
                            },
                        )
                    }
                }
            }
        },
    ) {
        item(key = "intro") {
            SettingsNote(stringResource(R.string.settings_privacy_intro))
        }
        item(key = "audiences") {
            SettingsSection(title = stringResource(R.string.settings_privacy_who_can_see)) {
                state.audiences.forEach { row ->
                    SettingsNavigationRow(
                        title = stringResource(row.setting.titleRes()),
                        summary = audienceSummary(row),
                        icon = AetherIcon.Eye.image,
                        onClick = {
                            pickingExceptions = false
                            editing = row.setting
                        },
                        modifier = Modifier.testTag(PrivacyTestTags.row(row.setting)),
                    )
                }
            }
        }
        protectionSections(state, actions, maximumPrivacy)
    }
}

@Composable
internal fun audienceSummary(row: AudienceRowUi): String {
    val rule = stringResource(row.rule.labelRes())
    return if (row.rule == AudienceRule.MyContactsExcept) {
        pluralStringResource(R.plurals.settings_audience_except_count, row.exceptions.size, rule, row.exceptions.size)
    } else {
        rule
    }
}

@Composable
private fun AudienceChooser(row: AudienceRowUi, onRuleSelected: (AudienceRule) -> Unit) {
    Column(Modifier.fillMaxWidth().padding(bottom = 24.dp)) {
        SheetTitle(stringResource(row.setting.titleRes()))
        Text(
            text = stringResource(row.setting.descriptionRes()),
            style = AetherTheme.typography.bodySmall,
            color = AetherTheme.colors.inkSecondary,
            modifier = Modifier.padding(horizontal = 20.dp),
        )
        Column(Modifier.padding(top = 8.dp).selectableGroup()) {
            AudienceRule.entries.forEach { rule ->
                SettingsRadioRow(
                    label = stringResource(rule.labelRes()),
                    selected = row.rule == rule,
                    onSelect = { onRuleSelected(rule) },
                    summary = if (rule == AudienceRule.MyContactsExcept && row.exceptions.isNotEmpty()) {
                        pluralStringResource(R.plurals.settings_privacy_excluded_count, row.exceptions.size, row.exceptions.size)
                    } else {
                        null
                    },
                    modifier = Modifier.testTag(PrivacyTestTags.rule(rule)),
                )
            }
        }
    }
}

@Composable
private fun ExceptionPicker(
    setting: PrivacySetting,
    contacts: ImmutableList<ContactOption>,
    initial: ImmutableSet<String>,
    onSave: (Set<String>) -> Unit,
    onCancel: () -> Unit,
) {
    var selected by remember(setting, initial) { mutableStateOf(initial.toSet()) }
    var query by rememberSaveable { mutableStateOf("") }
    val filtered = remember(contacts, query) {
        val needle = query.trim()
        if (needle.isEmpty()) {
            contacts
        } else {
            contacts.filter { it.displayName.contains(needle, ignoreCase = true) || it.username?.contains(needle, true) == true }
        }
    }
    Column(Modifier.fillMaxWidth()) {
        SheetTitle(stringResource(R.string.settings_privacy_exceptions_title, stringResource(setting.titleRes())))
        SettingsTextField(
            value = query,
            onValueChange = { query = it },
            label = stringResource(R.string.settings_privacy_search_contacts),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
        )
        if (contacts.isEmpty()) {
            Text(
                text = stringResource(R.string.settings_privacy_no_contacts),
                style = AetherTheme.typography.body,
                color = AetherTheme.colors.inkSecondary,
                modifier = Modifier.padding(20.dp),
            )
        }
        LazyColumn(Modifier.weight(1f, fill = false).heightIn(max = 420.dp)) {
            items(filtered, key = { it.id }) { contact ->
                val checked = contact.id in selected
                ContactCheckRow(contact, checked) { now -> selected = if (now) selected + contact.id else selected - contact.id }
            }
        }
        Row(
            Modifier.fillMaxWidth().padding(16.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.End),
        ) {
            SettingsSecondaryButton(text = stringResource(R.string.settings_action_cancel), onClick = onCancel)
            SettingsPrimaryButton(
                text = pluralStringResource(R.plurals.settings_privacy_exclude_action, selected.size, selected.size),
                onClick = { onSave(selected) },
                modifier = Modifier.testTag(PrivacyTestTags.SAVE_EXCEPTIONS),
            )
        }
    }
}

@Composable
private fun ContactCheckRow(contact: ContactOption, checked: Boolean, onChange: (Boolean) -> Unit) {
    val state = stringResource(if (checked) R.string.settings_state_excluded else R.string.settings_state_included)
    AetherRow(
        title = contact.displayName,
        subtitle = contact.username?.let { stringResource(R.string.settings_username_format, it) },
        onClick = { onChange(!checked) },
        checked = checked,
        leading = {
            AetherAvatar(AvatarUiModel(id = contact.id, displayName = contact.displayName), size = 44.dp, contentDescription = null)
        },
        trailing = { SelectionBead(checked) },
        modifier = Modifier.semantics { stateDescription = state },
    )
}

object PrivacyTestTags {
    const val SAVE_EXCEPTIONS = "privacy-save-exceptions"
    const val SILENCE_UNKNOWN = "privacy-silence-unknown"
    const val PROTECT_IP = "privacy-protect-ip"
    const val MAXIMUM = "privacy-maximum"
    const val MAXIMUM_CONFIRM = "privacy-maximum-confirm"
    const val CHECK_LINK = "privacy-check-link"
    const val LINK_INPUT = "privacy-link-input"
    const val LINK_CHECK_ACTION = "privacy-link-check-action"
    const val LINK_VERDICT = "privacy-link-verdict"
    const val BLOCKED_EMPTY = "privacy-blocked-empty"
    const val UNBLOCK_CONFIRM = "privacy-unblock-confirm"
    fun blocked(userId: String) = "privacy-blocked-$userId"
    fun row(setting: PrivacySetting) = "privacy-row-${setting.name}"
    fun rule(rule: AudienceRule) = "privacy-rule-${rule.name}"
}
