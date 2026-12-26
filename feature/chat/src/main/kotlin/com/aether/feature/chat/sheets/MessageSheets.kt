package com.aether.feature.chat.sheets

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AccessTime
import androidx.compose.material.icons.rounded.CameraAlt
import androidx.compose.material.icons.rounded.Checklist
import androidx.compose.material.icons.rounded.DeleteForever
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.Event
import androidx.compose.material.icons.rounded.NightsStay
import androidx.compose.material.icons.rounded.NotificationsOff
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.PhotoLibrary
import androidx.compose.material.icons.rounded.Place
import androidx.compose.material.icons.rounded.Poll
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.WbSunny
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aether.core.designsystem.avatar.AetherAvatar
import com.aether.core.designsystem.avatar.AvatarUiModel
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
    LazyRow(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        item { FilterChip(stringResource(R.string.chat_reaction_all, reactors.size), filter == null) { filter = null } }
        items(counts, key = { it.first }) { (emoji, count) -> FilterChip("$emoji $count", filter == emoji) { filter = emoji } }
    }
    LazyColumn(Modifier.fillMaxWidth().testTag("reactors-list")) {
        items(reactors.filter { filter == null || it.emoji == filter }, key = { it.userId + it.emoji }) { reactor ->
            Row(
                Modifier
                    .fillMaxWidth()
                    .clickable(enabled = reactor.isSelf, role = Role.Button) { onRemoveOwn(reactor.emoji) }
                    .padding(horizontal = 20.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                AetherAvatar(AvatarUiModel(id = reactor.userId, displayName = reactor.name), size = 36.dp)
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        if (reactor.isSelf) stringResource(R.string.chat_you) else reactor.name,
                        style = AetherTheme.typography.body,
                        color = colors.ink,
                    )
                    if (reactor.isSelf) {
                        Text(
                            stringResource(R.string.chat_reaction_tap_to_remove),
                            style = AetherTheme.typography.caption,
                            color = colors.inkSecondary,
                        )
                    }
                }
                Text(reactor.emoji, fontSize = 22.sp)
            }
        }
    }
}

@Composable
private fun FilterChip(label: String, selected: Boolean, onClick: () -> Unit) {
    val colors = AetherTheme.colors
    Text(
        label,
        style = AetherTheme.typography.labelSmall,
        color = if (selected) colors.onAccent else colors.ink,
        modifier = Modifier
            .clip(RoundedCornerShape(14.dp))
            .background(if (selected) colors.accent else colors.surfaceElevated)
            .clickable(role = Role.Tab, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 6.dp),
    )
}

/** Phase 101 — local audit trail: the current text plus every superseded version with its edit time. */
@Composable
fun EditHistoryContent(current: String, versions: ImmutableList<EditVersionUi>, formatters: ChatFormatters) {
    val colors = AetherTheme.colors
    SheetTitle(stringResource(R.string.chat_edit_history_title))
    LazyColumn(Modifier.fillMaxWidth().testTag("edit-history")) {
        item {
            HistoryEntry(stringResource(R.string.chat_edit_history_current), current, colors.accent)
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
            Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                AetherAvatar(AvatarUiModel(id = receipt.userId, displayName = receipt.name), size = 36.dp)
                Spacer(Modifier.width(12.dp))
                Column {
                    Text(receipt.name, style = AetherTheme.typography.body, color = colors.ink)
                    Text(
                        stringResource(
                            if (receipt.read) R.string.chat_info_read else R.string.chat_info_delivered,
                            formatters.dateTime(receipt.atMillis),
                        ),
                        style = AetherTheme.typography.caption,
                        color = colors.inkSecondary,
                    )
                }
            }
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
                    color = if (option.isCorrect && poll.isQuiz) colors.online else colors.accent,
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
                Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    AetherAvatar(AvatarUiModel(id = voter.userId, displayName = voter.name), size = 30.dp)
                    Spacer(Modifier.width(12.dp))
                    Text(voter.name.ifEmpty { stringResource(R.string.chat_you) }, style = AetherTheme.typography.body, color = colors.ink)
                }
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
            Icons.Rounded.AccessTime,
            stringResource(R.string.chat_remind_hour),
            { onPreset(ReminderPreset.IN_ONE_HOUR) },
            tag = "remind-hour",
        )
        SheetRow(
            Icons.Rounded.NightsStay,
            stringResource(R.string.chat_remind_tonight),
            { onPreset(ReminderPreset.TONIGHT) },
            tag = "remind-tonight",
        )
        SheetRow(
            Icons.Rounded.WbSunny,
            stringResource(R.string.chat_remind_tomorrow),
            { onPreset(ReminderPreset.TOMORROW_MORNING) },
            tag = "remind-tomorrow",
        )
        SheetRow(Icons.Rounded.Event, stringResource(R.string.chat_remind_custom), { custom = true }, tag = "remind-custom")
    }
}

/** Phase 102 — delete for me / for everyone (the latter only while every selected message is revocable). */
@Composable
fun DeleteContent(canRevoke: Boolean, onDeleteForMe: () -> Unit, onDeleteForEveryone: () -> Unit) {
    SheetTitle(stringResource(R.string.chat_delete_title))
    if (canRevoke) {
        SheetRow(
            Icons.Rounded.DeleteForever,
            stringResource(R.string.chat_delete_for_everyone),
            onDeleteForEveryone,
            destructive = true,
            tag = "delete-everyone",
        )
    }
    SheetRow(Icons.Rounded.DeleteOutline, stringResource(R.string.chat_delete_for_me), onDeleteForMe, destructive = true, tag = "delete-me")
}

/** Phase 104 — long-press Send power menu. */
@Composable
fun SendOptionsContent(onSilent: () -> Unit, onSchedule: () -> Unit, onViewOnce: () -> Unit) {
    SheetTitle(stringResource(R.string.chat_send_options))
    SheetRow(Icons.Rounded.NotificationsOff, stringResource(R.string.chat_send_silently), onSilent, tag = "send-silent")
    SheetRow(Icons.Rounded.Schedule, stringResource(R.string.chat_schedule_send), onSchedule, tag = "send-schedule")
    SheetRow(Icons.Rounded.Visibility, stringResource(R.string.chat_send_view_once), onViewOnce, tag = "send-view-once")
}

/** Attachment sheet entries: camera and location (other features, by route), poll and checklist composers. */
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
) {
    SheetTitle(stringResource(R.string.chat_attach))
    SheetRow(Icons.Rounded.PhotoLibrary, stringResource(R.string.chat_attach_gallery), onGallery, tag = "attach-gallery")
    SheetRow(Icons.Rounded.CameraAlt, stringResource(R.string.chat_attach_camera), onCamera, tag = "attach-camera")
    SheetRow(Icons.Rounded.Description, stringResource(R.string.chat_attach_document), onDocument, tag = "attach-document")
    SheetRow(Icons.Rounded.Place, stringResource(R.string.chat_location), onLocation, tag = "attach-location")
    SheetRow(Icons.Rounded.Person, stringResource(R.string.chat_contact), onContact, tag = "attach-contact")
    SheetRow(Icons.Rounded.Event, stringResource(R.string.chat_event), onEvent, tag = "attach-event")
    if (!canPoll) return
    SheetRow(Icons.Rounded.Poll, stringResource(R.string.chat_attach_poll), onPoll, tag = "attach-poll")
    SheetRow(Icons.Rounded.Checklist, stringResource(R.string.chat_attach_checklist), onChecklist, tag = "attach-checklist")
}
