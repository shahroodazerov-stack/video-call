package com.aether.feature.home.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.controls.AetherChip
import com.aether.core.designsystem.controls.AetherDialog
import com.aether.core.designsystem.controls.AetherTextButton
import com.aether.core.designsystem.controls.AetherTextField
import com.aether.core.designsystem.controls.TextButtonRole
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.feature.home.R
import com.aether.feature.home.model.FolderEditorUi
import com.aether.feature.home.model.FolderRule
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.toImmutableList

/**
 * Create / edit a custom folder: a name, an optional emoji and automatic assignment rules. Chats matching any
 * "include" rule are listed unless they match an "exclude" rule (e.g. all groups except muted ones).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun FolderEditor(editor: FolderEditorUi, events: HomeEvents) {
    AetherDialog(
        onDismissRequest = events.onDismissEditor,
        modifier = Modifier.testTag(HomeTestTags.FOLDER_EDITOR),
        title = {
            Text(stringResource(if (editor.id == null) R.string.home_folder_new else R.string.home_folder_edit))
        },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                AetherTextField(
                    value = editor.name,
                    onValueChange = { events.onEditorChange(editor.copy(name = it.take(MAX_NAME))) },
                    label = stringResource(R.string.home_folder_name),
                    modifier = Modifier.testTag(HomeTestTags.FOLDER_NAME),
                )
                AetherTextField(
                    value = editor.emoji,
                    onValueChange = { events.onEditorChange(editor.copy(emoji = it.take(MAX_EMOJI))) },
                    label = stringResource(R.string.home_folder_emoji),
                    modifier = Modifier.testTag(HomeTestTags.FOLDER_EMOJI),
                )
                RuleSection(stringResource(R.string.home_folder_include), INCLUDE_RULES, editor.include, "include") {
                    events.onEditorChange(editor.toggleInclude(it))
                }
                RuleSection(
                    stringResource(R.string.home_folder_exclude),
                    EXCLUDE_RULES,
                    editor.exclude,
                    "exclude",
                ) { events.onEditorChange(editor.toggleExclude(it)) }
            }
        },
        confirmButton = {
            AetherTextButton(
                onClick = events.onSaveFolder,
                enabled = editor.canSave,
                modifier = Modifier.testTag(HomeTestTags.FOLDER_SAVE),
            ) {
                Text(stringResource(R.string.home_folder_save))
            }
        },
        dismissButton = {
            if (editor.id != null) {
                AetherTextButton(
                    onClick = events.onDeleteFolder,
                    modifier = Modifier.testTag(HomeTestTags.FOLDER_DELETE),
                    role = TextButtonRole.Danger,
                ) {
                    Text(stringResource(R.string.home_folder_delete))
                }
            } else {
                AetherTextButton(onClick = events.onDismissEditor) {
                    Text(stringResource(R.string.home_folder_cancel))
                }
            }
        },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RuleSection(
    title: String,
    rules: ImmutableList<FolderRule>,
    chosen: ImmutableList<FolderRule>,
    kind: String,
    onToggle: (FolderRule) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = title,
            style = AetherTheme.typography.label,
            color = AetherTheme.colors.inkSecondary,
            modifier = Modifier.semantics { heading() },
        )
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            rules.forEach { rule ->
                AetherChip(
                    label = ruleLabel(rule),
                    selected = rule in chosen,
                    onClick = { onToggle(rule) },
                    role = Role.Checkbox,
                    modifier = Modifier.testTag(HomeTestTags.rule(kind, rule)),
                )
            }
        }
    }
}

@Composable
private fun ruleLabel(rule: FolderRule): String = stringResource(
    when (rule) {
        FolderRule.Contacts -> R.string.home_rule_contacts
        FolderRule.NonContacts -> R.string.home_rule_non_contacts
        FolderRule.Groups -> R.string.home_rule_groups
        FolderRule.Channels -> R.string.home_rule_channels
        FolderRule.Muted -> R.string.home_rule_muted
        FolderRule.Unread -> R.string.home_rule_unread
        FolderRule.Archived -> R.string.home_rule_archived
    },
)

private const val MAX_NAME = 24
private const val MAX_EMOJI = 4

private val INCLUDE_RULES: ImmutableList<FolderRule> = FolderRule.entries.toImmutableList()
private val EXCLUDE_RULES: ImmutableList<FolderRule> = FolderRule.entries.filterNot { it.includeOnly }.toImmutableList()
