package com.aether.feature.chat.sheets

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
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
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aether.core.designsystem.avatar.AetherAvatar
import com.aether.core.designsystem.avatar.AvatarUiModel
import com.aether.core.designsystem.controls.AetherButton
import com.aether.core.designsystem.controls.AetherChip
import com.aether.core.designsystem.controls.AetherPebble
import com.aether.core.designsystem.controls.AetherQuietButton
import com.aether.core.designsystem.controls.AetherRow
import com.aether.core.designsystem.controls.ButtonRole
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.icon.image
import com.aether.core.designsystem.sheet.SheetTitle
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.sync.chat.ReminderPreset
import com.aether.feature.chat.R
import com.aether.feature.chat.conversation.EditVersionUi
import com.aether.feature.chat.conversation.ReactorUi
import com.aether.feature.chat.conversation.ReceiptUi
import com.aether.feature.chat.conversation.VoterUi
import com.aether.feature.chat.model.PollUi
import com.aether.feature.chat.ui.ChatFormatters
import java.time.Instant
import kotlinx.collections.immutable.ImmutableList

/** Phase 094 — who reacted, filterable by emoji; tapping your own row removes your reaction. */
@Composable
fun ReactorsContent(reactors: ImmutableList<ReactorUi>, onRemoveOwn: (String) -> Unit) {
    var filter by remember { mutableStateOf<String?>(null) }
    val colors = AetherTheme.colors
    val counts = remember(reactors) { reactors.groupingBy { it.emoji }.eachCount().toList() }
    SheetTitle(stringResource(R.string.chat_who_reacted))
    LazyRow(contentPadding = PaddingValues(horizontal = 16.dp)) {
        item { ReactionFilter(stringResource(R.string.chat_reaction_all, reactors.size), filter == null) { filter = null } }
        items(counts, key = { it.first }) { (emoji, count) -> ReactionFilter("$emoji $count", filter == emoji) { filter = emoji } }
    }
    LazyColumn(Modifier.fillMaxWidth().testTag("reactors-list")) {
        items(reactors.filter { filter == null || it.emoji == filter }, key = { it.userId + it.emoji }) { reactor ->
            val name = if (reactor.isSelf) stringResource(R.string.chat_you) else reactor.name
            AetherRow(
                title = name,
                subtitle = if (reactor.isSelf) stringResource(R.string.chat_reaction_tap_to_remove) else null,
                onClick = if (reactor.isSelf) ({ onRemoveOwn(reactor.emoji) }) else null,
                leading = { AetherAvatar(AvatarUiModel(id = reactor.userId, displayName = name), size = 44.dp) },
                trailing = { Text(reactor.emoji, fontSize = 26.sp) },
            )
        }
    }
}

@Composable
private fun ReactionFilter(label: String, selected: Boolean, onClick: () -> Unit) = AetherChip(label, selected, onClick, bare = true)

/** Phase 101 — local audit trail: the current text plus every superseded version with its edit time. */
@Composable
fun EditHistoryContent(current: String, versions: ImmutableList<EditVersionUi>, formatters: ChatFormatters) {
    val colors = AetherTheme.colors
    SheetTitle(stringResource(R.string.chat_edit_history_title))
    LazyColumn(Modifier.fillMaxWidth().testTag("edit-history")) {
        item {
            HistoryEntry(stringResource(R.string.chat_edit_history_current), current, colors.ink)
        }
        items(versions, key = { it.version }) { version ->
            HistoryEntry(
                stringResource(R.string.chat_edit_history_version, formatters.dateTime(version.editedAtMillis)),
                version.text,
                colors.inkSecondary,
            )
        }
    }
}

@Composable
private fun HistoryEntry(label: String, text: String, labelColor: androidx.compose.ui.graphics.Color) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 10.dp)) {
        Text(label, style = AetherTheme.typography.labelSmall, color = labelColor)
        Text(text, style = AetherTheme.typography.body, color = AetherTheme.colors.ink)
    }
}

/** "Message info": who has read one of our messages, and who it has only reached so far. */
@Composable
fun MessageInfoContent(receipts: ImmutableList<ReceiptUi>, formatters: ChatFormatters) {
    val colors = AetherTheme.colors
    SheetTitle(stringResource(R.string.chat_message_info))
    if (receipts.isEmpty()) {
        Text(
            stringResource(R.string.chat_info_nobody),
            modifier = Modifier.padding(horizontal = 20.dp, vertical = 10.dp),
            style = AetherTheme.typography.body,
            color = colors.inkSecondary,
        )
    }
    LazyColumn(Modifier.fillMaxWidth().testTag("message-info")) {
        items(receipts, key = { it.userId }) { receipt ->
            AetherRow(
                title = receipt.name,
                subtitle = stringResource(
                    if (receipt.read) R.string.chat_info_read else R.string.chat_info_delivered,
                    formatters.dateTime(receipt.atMillis),
                ),
                leading = { AetherAvatar(AvatarUiModel(id = receipt.userId, displayName = receipt.name), size = 44.dp) },
            )
        }
    }
}

/** Phase 107 — voter breakdown per option of a non-anonymous poll. */
@Composable
fun VotersContent(poll: PollUi, voters: ImmutableList<VoterUi>) {
    val colors = AetherTheme.colors
    SheetTitle(stringResource(R.string.chat_poll_voters_title))
    LazyColumn(Modifier.fillMaxWidth().testTag("voters-list")) {
        poll.options.forEach { option ->
            val optionVoters = voters.filter { it.optionIndex == option.index }
            item(key = "option-${option.index}") {
                Text(
                    "${option.text} · ${optionVoters.size}",
                    style = AetherTheme.typography.labelSmall,
                    color = if (option.isCorrect && poll.isQuiz) colors.online else colors.inkSecondary,
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
                )
            }
            if (optionVoters.isEmpty()) {
                item(key = "empty-${option.index}") {
                    Text(
                        stringResource(R.string.chat_poll_no_voters),
                        style = AetherTheme.typography.caption,
                        color = colors.inkTertiary,
                        modifier = Modifier.padding(horizontal = 20.dp),
                    )
                }
            }
            items(optionVoters, key = { "${option.index}-${it.userId}" }) { voter ->
                val name = voter.name.ifEmpty { stringResource(R.string.chat_you) }
                AetherRow(
                    title = name,
                    leading = { AetherAvatar(AvatarUiModel(id = voter.userId, displayName = name), size = 40.dp) },
                )
            }
        }
    }
}

/** Phase 097 — reminder presets plus a custom date/time. */
@Composable
fun ReminderContent(now: () -> Instant, onPreset: (ReminderPreset) -> Unit, onCustom: (Instant) -> Unit) {
    var custom by remember { mutableStateOf(false) }
    SheetTitle(stringResource(R.string.chat_remind_title))
    if (custom) {
        DateTimePicker(stringResource(R.string.chat_confirm), now, onCustom)
    } else {
        SheetRow(
            AetherIcon.Clock.image,
            stringResource(R.string.chat_remind_hour),
            { onPreset(ReminderPreset.IN_ONE_HOUR) },
            tag = "remind-hour",
        )
        SheetRow(
            AetherIcon.Moon.image,
            stringResource(R.string.chat_remind_tonight),
            { onPreset(ReminderPreset.TONIGHT) },
            tag = "remind-tonight",
        )
        SheetRow(
            AetherIcon.Adjust.image,
            stringResource(R.string.chat_remind_tomorrow),
            { onPreset(ReminderPreset.TOMORROW_MORNING) },
            tag = "remind-tomorrow",
        )
        SheetRow(AetherIcon.Calendar.image, stringResource(R.string.chat_remind_custom), { custom = true }, tag = "remind-custom")
    }
}

/** Phase 102 — delete for me / for everyone (the latter only while every selected message is revocable). */
@Composable
fun DeleteContent(canRevoke: Boolean, onDeleteForMe: () -> Unit, onDeleteForEveryone: () -> Unit) {
    SheetTitle(stringResource(R.string.chat_delete_title))
    Column(Modifier.padding(horizontal = 20.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (canRevoke) {
            AetherButton(
                stringResource(R.string.chat_delete_for_everyone),
                onDeleteForEveryone,
                Modifier.fillMaxWidth().testTag("delete-everyone"),
                role = ButtonRole.Danger,
            )
            AetherQuietButton(stringResource(R.string.chat_delete_for_me), onDeleteForMe, Modifier.fillMaxWidth().testTag("delete-me"))
        } else {
            AetherButton(
                stringResource(R.string.chat_delete_for_me),
                onDeleteForMe,
                Modifier.fillMaxWidth().testTag("delete-me"),
                role = ButtonRole.Danger,
            )
        }
    }
}

/** Phase 104 — long-press Send power menu. */
@Composable
fun SendOptionsContent(onSilent: () -> Unit, onSchedule: () -> Unit, onViewOnce: () -> Unit) {
    SheetTitle(stringResource(R.string.chat_send_options))
    SheetRow(AetherIcon.BellOff.image, stringResource(R.string.chat_send_silently), onSilent, tag = "send-silent")
    SheetRow(AetherIcon.Clock.image, stringResource(R.string.chat_schedule_send), onSchedule, tag = "send-schedule")
    SheetRow(AetherIcon.Eye.image, stringResource(R.string.chat_send_view_once), onViewOnce, tag = "send-view-once")
}

/** What can be sent besides words, as a cluster of bubbles to pick from. */
@Composable
fun AttachContent(
    onCamera: () -> Unit,
    onPoll: () -> Unit,
    onChecklist: () -> Unit,
    onLocation: () -> Unit = {},
    onContact: () -> Unit = {},
    onEvent: () -> Unit = {},
    onGallery: () -> Unit = {},
    onDocument: () -> Unit = {},
    /** Polls and checklists need answers everyone sees, which a broadcast list has not. */
    canPoll: Boolean = true,
    onCheckIn: (() -> Unit)? = null,
    onLanguages: (() -> Unit)? = null,
    onNearby: (() -> Unit)? = null,
) {
    val choices = buildList {
        add(AttachChoice(AetherIcon.Photo, R.string.chat_attach_gallery, "attach-gallery", onGallery))
        add(AttachChoice(AetherIcon.Camera, R.string.chat_attach_camera, "attach-camera", onCamera))
        add(AttachChoice(AetherIcon.Document, R.string.chat_attach_document, "attach-document", onDocument))
        add(AttachChoice(AetherIcon.Location, R.string.chat_location, "attach-location", onLocation))
        add(AttachChoice(AetherIcon.Person, R.string.chat_contact, "attach-contact", onContact))
        add(AttachChoice(AetherIcon.Calendar, R.string.chat_event, "attach-event", onEvent))
        if (canPoll) {
            add(AttachChoice(AetherIcon.Poll, R.string.chat_attach_poll, "attach-poll", onPoll))
            add(AttachChoice(AetherIcon.Checklist, R.string.chat_attach_checklist, "attach-checklist", onChecklist))
        }
        onCheckIn?.let { add(AttachChoice(AetherIcon.CheckRing, R.string.check_in, "attach-check-in", it)) }
        onNearby?.let { add(AttachChoice(AetherIcon.Bluetooth, R.string.nearby_title, "attach-nearby", it)) }
        onLanguages?.let { add(AttachChoice(AetherIcon.Caption, R.string.speech_packs, "attach-languages", it)) }
    }
    SheetTitle(stringResource(R.string.chat_attach))
    Column(
        Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        choices.chunked(ATTACH_COLUMNS).forEach { line ->
            Row(Modifier.fillMaxWidth()) {
                line.forEachIndexed { column, choice ->
                    // Every other column hangs lower, so the bubbles nest instead of standing in rank and file.
                    AttachBubble(choice, Modifier.weight(1f).padding(top = if (column % 2 == 1) 20.dp else 0.dp))
                }
                repeat(ATTACH_COLUMNS - line.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}

@Immutable
private class AttachChoice(val icon: AetherIcon, @StringRes val label: Int, val tag: String, val onClick: () -> Unit)

@Composable
private fun AttachBubble(choice: AttachChoice, modifier: Modifier) {
    val label = stringResource(choice.label)
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        AetherPebble(choice.onClick, label, Modifier.testTag(choice.tag), size = 70.dp) {
            Icon(choice.icon.image, contentDescription = null, modifier = Modifier.size(27.dp))
        }
        Text(
            label,
            style = AetherTheme.typography.labelSmall,
            color = AetherTheme.colors.inkSecondary,
            textAlign = TextAlign.Center,
            maxLines = 2,
            modifier = Modifier.clearAndSetSemantics {},
        )
    }
}

private const val ATTACH_COLUMNS = 4
