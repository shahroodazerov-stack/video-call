package com.aether.feature.chat.sheets

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.controls.AetherRow
import com.aether.core.designsystem.controls.AetherSwitch
import com.aether.core.designsystem.controls.AetherTextField
import com.aether.core.designsystem.controls.SelectionBead
import com.aether.core.designsystem.sheet.SheetTitle
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.sync.chat.OutgoingContent
import com.aether.feature.chat.R

/** Editable poll (Phase 107); [toContent] is null until it is sendable. */
@Immutable
data class PollDraft(
    val question: String = "",
    val options: List<String> = listOf("", ""),
    val multipleChoice: Boolean = false,
    val anonymous: Boolean = false,
    val quiz: Boolean = false,
    val correctIndex: Int? = null,
    val explanation: String = "",
) {
    /** A trailing empty option is always offered while below [MAX_OPTIONS]. */
    fun withOption(index: Int, text: String): PollDraft {
        val updated = options.toMutableList().also { it[index] = text.take(MAX_OPTION_LENGTH) }
        if (updated.last().isNotBlank() && updated.size < MAX_OPTIONS) updated += ""
        return copy(options = updated)
    }

    fun toggleQuiz(): PollDraft = copy(quiz = !quiz, multipleChoice = false, correctIndex = null)

    fun toContent(): OutgoingContent.Poll? {
        val filled = options.withIndex().filter { it.value.isNotBlank() }
        if (question.isBlank() || filled.size < 2) return null
        val correct = if (quiz) filled.indexOfFirst { it.index == correctIndex }.takeIf { it >= 0 } ?: return null else null
        return OutgoingContent.Poll(
            question = question.trim(),
            options = filled.map { it.value.trim() },
            multipleChoice = multipleChoice && !quiz,
            anonymous = anonymous,
            correctOptionIndex = correct,
            explanation = explanation.trim().takeIf { quiz && it.isNotEmpty() },
        )
    }

    companion object {
        const val MAX_OPTIONS = 10
        const val MAX_OPTION_LENGTH = 100
    }
}

/** Editable checklist (Phase 108). */
@Immutable
data class ChecklistDraft(val title: String = "", val items: List<String> = listOf("")) {
    fun withItem(index: Int, text: String): ChecklistDraft {
        val updated = items.toMutableList().also { it[index] = text }
        if (updated.last().isNotBlank() && updated.size < MAX_ITEMS) updated += ""
        return copy(items = updated)
    }

    fun toContent(): OutgoingContent.Checklist? {
        val filled = items.map { it.trim() }.filter { it.isNotEmpty() }
        if (title.isBlank() || filled.isEmpty()) return null
        return OutgoingContent.Checklist(title.trim(), filled)
    }

    companion object {
        const val MAX_ITEMS = 50
    }
}

@Composable
fun ColumnScope.PollComposerContent(onCreate: (OutgoingContent.Poll) -> Unit) {
    var draft by remember { mutableStateOf(PollDraft()) }
    val colors = AetherTheme.colors
    SheetTitle(stringResource(R.string.chat_poll_new))
    Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
        SheetField(draft.question, stringResource(R.string.chat_poll_question), "poll-question") { draft = draft.copy(question = it) }
        if (draft.quiz) {
            Text(
                stringResource(R.string.chat_poll_quiz_hint),
                style = AetherTheme.typography.caption,
                color = colors.inkSecondary,
                modifier = Modifier.padding(horizontal = 20.dp),
            )
        }
        draft.options.forEachIndexed { index, option ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (draft.quiz) {
                    val correct = draft.correctIndex == index
                    val label = stringResource(R.string.chat_poll_correct)
                    SelectionBead(
                        correct,
                        Modifier
                            .padding(start = 16.dp)
                            .selectable(correct, role = Role.RadioButton) { draft = draft.copy(correctIndex = index) }
                            .semantics { contentDescription = label }
                            .testTag("poll-correct-$index"),
                    )
                }
                SheetField(option, stringResource(R.string.chat_poll_option, index + 1), "poll-option-$index", Modifier.weight(1f)) {
                    draft = draft.withOption(index, it)
                }
            }
        }
        ToggleRow(stringResource(R.string.chat_poll_anonymous), draft.anonymous, "poll-anonymous") { draft = draft.copy(anonymous = it) }
        if (!draft.quiz) {
            ToggleRow(
                stringResource(R.string.chat_poll_multiple),
                draft.multipleChoice,
                "poll-multiple",
            ) { draft = draft.copy(multipleChoice = it) }
        }
        ToggleRow(stringResource(R.string.chat_poll_quiz), draft.quiz, "poll-quiz") { draft = draft.toggleQuiz() }
        if (draft.quiz) {
            SheetField(
                draft.explanation,
                stringResource(R.string.chat_poll_explanation),
                "poll-explanation",
            ) { draft = draft.copy(explanation = it) }
        }
    }
    val content = draft.toContent()
    SheetButton(
        stringResource(R.string.chat_poll_create),
        enabled = content != null,
        onClick = { content?.let(onCreate) },
        modifier = Modifier.testTag("poll-create"),
    )
}

@Composable
fun ColumnScope.ChecklistComposerContent(onCreate: (OutgoingContent.Checklist) -> Unit) {
    var draft by remember { mutableStateOf(ChecklistDraft()) }
    SheetTitle(stringResource(R.string.chat_checklist_new))
    Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
        SheetField(draft.title, stringResource(R.string.chat_checklist_title), "checklist-title") { draft = draft.copy(title = it) }
        draft.items.forEachIndexed { index, item ->
            SheetField(
                item,
                stringResource(R.string.chat_checklist_item, index + 1),
                "checklist-item-$index",
            ) { draft = draft.withItem(index, it) }
        }
    }
    val content = draft.toContent()
    SheetButton(
        stringResource(R.string.chat_poll_create),
        enabled = content != null,
        onClick = { content?.let(onCreate) },
        modifier = Modifier.testTag("checklist-create"),
    )
}

/** One line to fill in on a composer sheet. */
@Composable
fun SheetField(value: String, hint: String, tag: String, modifier: Modifier = Modifier, onValueChange: (String) -> Unit) {
    AetherTextField(
        value = value,
        onValueChange = onValueChange,
        placeholder = hint,
        modifier = modifier.padding(horizontal = 16.dp, vertical = 5.dp).testTag(tag).semantics { contentDescription = hint },
    )
}

@Composable
private fun ToggleRow(label: String, checked: Boolean, tag: String, onChange: (Boolean) -> Unit) {
    AetherRow(
        title = label,
        checked = checked,
        role = Role.Switch,
        onClick = { onChange(!checked) },
        trailing = { AetherSwitch(checked, onCheckedChange = null) },
        modifier = Modifier.testTag(tag),
    )
}
