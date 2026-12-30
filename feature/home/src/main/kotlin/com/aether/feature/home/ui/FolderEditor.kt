package com.aether.feature.home.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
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
    val colors = AetherTheme.colors
    AlertDialog(
        onDismissRequest = events.onDismissEditor,
        modifier = Modifier.testTag(HomeTestTags.FOLDER_EDITOR),
        shape = RoundedCornerShape(28.dp),
        containerColor = colors.surfaceElevated,
        titleContentColor = homeTitleColor(colors),
        textContentColor = colors.inkSecondary,
        title = {
            Text(
                text = stringResource(if (editor.id == null) R.string.home_folder_new else R.string.home_folder_edit),
                style = AetherTheme.typography.title,
                color = homeTitleColor(colors),
            )
        },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                CaptionTextField(
                    value = editor.name,
                    onValueChange = { events.onEditorChange(editor.copy(name = it.take(MAX_NAME))) },
                    label = stringResource(R.string.home_folder_name),
                    tag = HomeTestTags.FOLDER_NAME,
                )
                CaptionTextField(
                    value = editor.emoji,
                    onValueChange = { events.onEditorChange(editor.copy(emoji = it.take(MAX_EMOJI))) },
                    label = stringResource(R.string.home_folder_emoji),
                    tag = HomeTestTags.FOLDER_EMOJI,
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
            TextButton(onClick = events.onSaveFolder, enabled = editor.canSave, modifier = Modifier.testTag(HomeTestTags.FOLDER_SAVE)) {
                Text(
                    text = stringResource(R.string.home_folder_save),
                    style = AetherTheme.typography.label,
                    color = if (editor.canSave) colors.accent else colors.inkTertiary,
                )
            }
        },
        dismissButton = {
            if (editor.id != null) {
                TextButton(onClick = events.onDeleteFolder, modifier = Modifier.testTag(HomeTestTags.FOLDER_DELETE)) {
                    Text(stringResource(R.string.home_folder_delete), style = AetherTheme.typography.label, color = colors.error)
                }
            } else {
                TextButton(onClick = events.onDismissEditor) {
                    Text(stringResource(R.string.home_folder_cancel), style = AetherTheme.typography.label, color = colors.inkSecondary)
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
    val colors = AetherTheme.colors
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            text = title,
            style = AetherTheme.typography.label,
            color = colors.inkSecondary,
            modifier = Modifier.semantics { heading() },
        )
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            rules.forEach { rule ->
                val isSelected = rule in chosen
                FilterChip(
                    selected = isSelected,
                    onClick = { onToggle(rule) },
                    label = { Text(ruleLabel(rule), style = AetherTheme.typography.labelSmall) },
                    shape = CircleShape,
                    colors = FilterChipDefaults.filterChipColors(
                        containerColor = colors.surface,
                        labelColor = colors.ink,
                        selectedContainerColor = colors.outgoingBubbleEnd,
                        selectedLabelColor = colors.onOutgoingBubble,
                    ),
                    border = FilterChipDefaults.filterChipBorder(
                        enabled = true,
                        selected = isSelected,
                        borderColor = colors.hairline,
                        selectedBorderColor = colors.specularHighlight.copy(alpha = 0.45f),
                    ),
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
