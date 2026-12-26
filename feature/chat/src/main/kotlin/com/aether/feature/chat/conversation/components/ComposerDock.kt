package com.aether.feature.chat.conversation.components

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Reply
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.AddCircleOutline
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.EmojiEmotions
import androidx.compose.material.icons.rounded.Keyboard
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.glass.AetherGlassSurface
import com.aether.core.designsystem.scaffold.LocalImeAnimationState
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.feature.chat.R
import com.aether.feature.chat.conversation.ComposerUi
import com.aether.feature.chat.conversation.MentionUi
import kotlinx.collections.immutable.ImmutableList

/** What the trailing button records when the field is empty (tap the button long to switch, like mainstream apps). */
enum class RecordMode { VOICE, VIDEO_CIRCLE }

/** What the dock shows under the input row. */
enum class ComposerDrawer { NONE, EMOJI }

/** Composer callbacks. */
class ComposerCallbacks(
    val onTextChange: (String) -> Unit,
    val onSend: () -> Unit,
    val onSendOptions: () -> Unit,
    val onCancelReply: () -> Unit,
    val onCancelEdit: () -> Unit,
    val onAttach: () -> Unit,
    val onRecord: (RecordMode) -> Unit,
    val onToggleRecordMode: () -> Unit,
    val onOpenScheduled: () -> Unit,
    val onToggleDrawer: () -> Unit,
    val onDismissLink: () -> Unit = {},
    val onMention: (MentionUi) -> Unit = {},
)

/**
 * Phase 093 — floating frosted composer: reply/edit bar, auto-expanding multi-line input (up to [MAX_LINES]), emoji
 * drawer toggle, attachment trigger, and a trailing button that cross-fades between Send (text present) and the
 * mic/video-circle recorder. Long-press Send opens the power menu (silent / scheduled / view once, Phase 104).
 * [drawerContent] is shown at the last measured keyboard height so switching keyboard ⇄ emoji never jumps.
 */
@Composable
fun ComposerDock(
    state: ComposerUi,
    recordMode: RecordMode,
    drawer: ComposerDrawer,
    replyAuthor: String?,
    callbacks: ComposerCallbacks,
    modifier: Modifier = Modifier,
    showAttach: Boolean = true,
    showRecorder: Boolean = true,
    drawerContent: @Composable () -> Unit = {},
) {
    val keyboardHeight = rememberKeyboardHeight()
    Column(modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp)) {
        if (state.scheduledCount > 0 && state.editing == null) ScheduledChip(state.scheduledCount, callbacks.onOpenScheduled)
        AetherGlassSurface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(26.dp)) {
            Column {
                MentionSuggestions(state.mentions, callbacks.onMention)
                ContextBar(state, replyAuthor, callbacks)
                state.linkPreview?.let { LinkDraftBar(it.title, callbacks.onDismissLink) }
                InputRow(state, recordMode, drawer, callbacks, showAttach, showRecorder)
            }
        }
        AnimatedVisibility(drawer != ComposerDrawer.NONE, enter = expandVertically() + fadeIn(), exit = shrinkVertically() + fadeOut()) {
            Box(Modifier.fillMaxWidth().height(keyboardHeight).padding(top = 6.dp)) { drawerContent() }
        }
    }
}

/** Remembers the tallest keyboard seen so the emoji drawer can take its exact place. */
@Composable
private fun rememberKeyboardHeight(): Dp {
    val ime = LocalImeAnimationState.current
    val density = LocalDensity.current
    var maxPx by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(ime) { snapshotFlow { ime.heightPx }.collect { if (it > maxPx) maxPx = it } }
    return if (maxPx > 0f) with(density) { maxPx.toDp() } else DEFAULT_DRAWER_HEIGHT
}

@Composable
private fun ScheduledChip(count: Int, onClick: () -> Unit) {
    val colors = AetherTheme.colors
    Row(
        Modifier
            .padding(bottom = 6.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(colors.surfaceElevated)
            .combinedClickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp)
            .testTag("composer-scheduled"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Rounded.Schedule, contentDescription = null, tint = colors.accent, modifier = Modifier.size(16.dp))
        Spacer(Modifier.width(6.dp))
        Text(
            pluralStringResource(R.plurals.chat_scheduled_banner, count, count),
            style = AetherTheme.typography.labelSmall,
            color = colors.ink,
        )
    }
}

@Composable
private fun ContextBar(state: ComposerUi, replyAuthor: String?, callbacks: ComposerCallbacks) {
    val reply = state.replyTo
    val editing = state.editing
    val visible = reply != null || editing != null
    AnimatedVisibility(visible, enter = expandVertically() + fadeIn(), exit = shrinkVertically() + fadeOut()) {
        val colors = AetherTheme.colors
        Row(
            Modifier.fillMaxWidth().padding(start = 14.dp, end = 4.dp, top = 8.dp).testTag("composer-context"),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.width(3.dp).height(34.dp).background(colors.accent, RoundedCornerShape(2.dp)))
            Spacer(Modifier.width(10.dp))
            if (editing == null) {
                Icon(AetherReplyIcon, contentDescription = null, tint = colors.accent, modifier = Modifier.size(18.dp))
            } else {
                Icon(Icons.Rounded.Edit, contentDescription = null, tint = colors.accent, modifier = Modifier.size(18.dp))
            }
            Spacer(Modifier.width(8.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    text = if (editing != null) stringResource(R.string.chat_editing) else stringResource(
                        R.string.chat_replying_to,
                        replyAuthor.orEmpty(),
                    ),
                    style = AetherTheme.typography.labelSmall,
                    color = colors.accent,
                    maxLines = 1,
                )
                Text(
                    text = editing?.originalText ?: reply?.snippet.orEmpty(),
                    style = AetherTheme.typography.bodySmall,
                    color = colors.inkSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            IconButton(onClick = if (editing != null) callbacks.onCancelEdit else callbacks.onCancelReply) {
                Icon(
                    Icons.Rounded.Close,
                    contentDescription = stringResource(if (editing != null) R.string.chat_cancel_edit else R.string.chat_cancel_reply),
                    tint = colors.inkSecondary,
                )
            }
        }
    }
}

/** The link card that will travel with the message; the sender can drop it. */
@Composable
private fun LinkDraftBar(title: String, onDismiss: () -> Unit) {
    val colors = AetherTheme.colors
    Row(
        Modifier.fillMaxWidth().padding(start = 14.dp, end = 4.dp).testTag("composer-link"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            title,
            modifier = Modifier.weight(1f),
            style = AetherTheme.typography.bodySmall,
            color = colors.inkSecondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        IconButton(onClick = onDismiss) {
            Icon(Icons.Rounded.Close, contentDescription = stringResource(R.string.chat_remove_link_preview), tint = colors.inkSecondary)
        }
    }
}

@Composable
private fun MentionSuggestions(mentions: ImmutableList<MentionUi>, onPick: (MentionUi) -> Unit) {
    if (mentions.isEmpty()) return
    Column(Modifier.fillMaxWidth().heightIn(max = 192.dp).verticalScroll(rememberScrollState()).testTag("composer-mentions")) {
        mentions.forEach { mention ->
            Text(
                "@" + mention.name,
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(role = Role.Button) { onPick(mention) }
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                style = AetherTheme.typography.body,
                color = AetherTheme.colors.ink,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun InputRow(
    state: ComposerUi,
    recordMode: RecordMode,
    drawer: ComposerDrawer,
    callbacks: ComposerCallbacks,
    showAttach: Boolean,
    showRecorder: Boolean,
) {
    val colors = AetherTheme.colors
    val keyboard = LocalSoftwareKeyboardController.current
    Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 4.dp), verticalAlignment = Alignment.Bottom) {
        IconButton(
            onClick = {
                if (drawer == ComposerDrawer.NONE) keyboard?.hide() else keyboard?.show()
                callbacks.onToggleDrawer()
            },
            modifier = Modifier.testTag("composer-emoji"),
        ) {
            val emojiOpen = drawer == ComposerDrawer.EMOJI
            Icon(
                if (emojiOpen) Icons.Rounded.Keyboard else Icons.Rounded.EmojiEmotions,
                contentDescription = stringResource(if (emojiOpen) R.string.chat_keyboard else R.string.chat_emoji),
                tint = colors.inkSecondary,
            )
        }
        Box(Modifier.weight(1f).heightIn(min = 48.dp).padding(vertical = 12.dp), contentAlignment = Alignment.CenterStart) {
            if (state.text.isEmpty()) {
                Text(stringResource(R.string.chat_composer_hint), style = AetherTheme.typography.body, color = colors.inkTertiary)
            }
            var field by remember { mutableStateOf(TextFieldValue()) }
            LaunchedEffect(state.mentionsInserted) {
                if (state.mentionsInserted > 0) field = TextFieldValue(state.text, TextRange(state.text.length))
            }
            BasicTextField(
                value = field.copy(text = state.text),
                onValueChange = {
                    field = it
                    if (it.text != state.text) callbacks.onTextChange(it.text)
                },
                textStyle = AetherTheme.typography.body.copy(color = colors.ink),
                cursorBrush = SolidColor(colors.accent),
                maxLines = MAX_LINES,
                modifier = Modifier.fillMaxWidth().testTag("composer-input"),
            )
        }
        if (state.editing == null && showAttach) {
            IconButton(onClick = callbacks.onAttach, modifier = Modifier.testTag("composer-attach")) {
                Icon(Icons.Rounded.AddCircleOutline, contentDescription = stringResource(R.string.chat_attach), tint = colors.inkSecondary)
            }
        }
        TrailingButton(state, recordMode, callbacks, showRecorder)
    }
}

private enum class Trailing { SEND, VOICE, VIDEO }

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun TrailingButton(state: ComposerUi, recordMode: RecordMode, callbacks: ComposerCallbacks, showRecorder: Boolean) {
    val colors = AetherTheme.colors
    val haptics = AetherTheme.haptics
    val target = when {
        state.canSend || state.editing != null || !showRecorder -> Trailing.SEND
        recordMode == RecordMode.VOICE -> Trailing.VOICE
        else -> Trailing.VIDEO
    }
    val label = stringResource(
        when (target) {
            Trailing.SEND -> R.string.chat_send
            Trailing.VOICE -> R.string.chat_record_voice
            Trailing.VIDEO -> R.string.chat_record_video
        },
    )
    val longLabel = stringResource(
        when (target) {
            Trailing.SEND -> R.string.chat_send_options
            Trailing.VOICE -> R.string.chat_switch_to_video
            Trailing.VIDEO -> R.string.chat_switch_to_voice
        },
    )
    val onClick = {
        when (target) {
            Trailing.SEND -> {
                haptics.onMessageSent()
                callbacks.onSend()
            }
            Trailing.VOICE -> callbacks.onRecord(RecordMode.VOICE)
            Trailing.VIDEO -> callbacks.onRecord(RecordMode.VIDEO_CIRCLE)
        }
    }
    val onLong = {
        if (target == Trailing.SEND) {
            if (state.editing == null && state.canSend) callbacks.onSendOptions()
        } else {
            callbacks.onToggleRecordMode()
        }
    }
    Box(
        Modifier
            .padding(4.dp)
            .size(44.dp)
            .clip(CircleShape)
            .background(if (target == Trailing.SEND) colors.accent else colors.surfaceElevated)
            .combinedClickable(role = Role.Button, onClick = onClick, onLongClick = onLong)
            .semantics {
                contentDescription = label
                onLongClick(longLabel) {
                    onLong()
                    true
                }
            }
            .testTag("composer-trailing"),
        contentAlignment = Alignment.Center,
    ) {
        AnimatedContent(
            target,
            transitionSpec = { (scaleIn() + fadeIn()) togetherWith (scaleOut() + fadeOut()) },
            label = "trailing",
        ) { mode ->
            val icon = when (mode) {
                Trailing.SEND -> Icons.AutoMirrored.Rounded.Send
                Trailing.VOICE -> Icons.Rounded.Mic
                Trailing.VIDEO -> Icons.Rounded.Videocam
            }
            Icon(icon, contentDescription = null, tint = if (mode == Trailing.SEND) colors.onAccent else colors.ink)
        }
    }
}

private val AetherReplyIcon = Icons.AutoMirrored.Rounded.Reply
private val DEFAULT_DRAWER_HEIGHT = 300.dp
private const val MAX_LINES = 6
