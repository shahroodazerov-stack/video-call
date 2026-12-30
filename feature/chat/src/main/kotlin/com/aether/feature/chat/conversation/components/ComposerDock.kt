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
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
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
import androidx.compose.ui.geometry.Offset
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
import com.aether.core.designsystem.controls.AetherChip
import com.aether.core.designsystem.controls.AetherPebble
import com.aether.core.designsystem.controls.AetherRow
import com.aether.core.designsystem.controls.AetherTray
import com.aether.core.designsystem.controls.PebbleStyle
import com.aether.core.designsystem.controls.contrastOutline
import com.aether.core.designsystem.haptics.HapticEvent
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.icon.image
import com.aether.core.designsystem.matter.MatterShape
import com.aether.core.designsystem.matter.matter
import com.aether.core.designsystem.matter.rememberPress
import com.aether.core.designsystem.matter.squish
import com.aether.core.designsystem.matter.swell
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
 * Where a message is written: a hollow well for the words with emoji and attachments in it, and one bubble next to
 * it. While the well is empty the bubble is film, for blowing a voice note or a round video; as soon as there is
 * something to send it hardens into the matter of your own messages.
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
    val motion = AetherTheme.motion
    val keyboardHeight = rememberKeyboardHeight()
    Column(modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (state.scheduledCount > 0 && state.editing == null) {
            ScheduledChip(state.scheduledCount, callbacks.onOpenScheduled)
        }
        MentionSuggestions(state.mentions, callbacks.onMention)
        ContextBar(state, replyAuthor, callbacks)
        state.linkPreview?.let { LinkDraftBar(it.title, callbacks.onDismissLink) }
        Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            InputWell(state, drawer, callbacks, showAttach, Modifier.weight(1f))
            TrailingButton(state, recordMode, callbacks, showRecorder)
        }
        AnimatedVisibility(
            visible = drawer != ComposerDrawer.NONE,
            enter = expandVertically(motion.sheetDetent()) + fadeIn(motion.fade()),
            exit = shrinkVertically(motion.sheetDetent()) + fadeOut(motion.fade()),
        ) {
            Box(Modifier.fillMaxWidth().height(keyboardHeight)) { drawerContent() }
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
    AetherChip(
        label = pluralStringResource(R.plurals.chat_scheduled_banner, count, count),
        selected = false,
        onClick = onClick,
        icon = AetherIcon.Clock.image,
        role = Role.Button,
        modifier = Modifier.testTag("composer-scheduled"),
    )
}

/** What the next message answers or changes, on a pillow right above the well. */
@Composable
private fun ContextBar(state: ComposerUi, replyAuthor: String?, callbacks: ComposerCallbacks) {
    val reply = state.replyTo
    val editing = state.editing
    val motion = AetherTheme.motion
    AnimatedVisibility(
        visible = reply != null || editing != null,
        enter = expandVertically(motion.spatialDepth()) + fadeIn(motion.fade()),
        exit = shrinkVertically(motion.spatialDepth()) + fadeOut(motion.fade()),
    ) {
        DraftNote(
            icon = if (editing == null) AetherIcon.Reply else AetherIcon.Draw,
            title = if (editing != null) {
                stringResource(R.string.chat_editing)
            } else {
                stringResource(R.string.chat_replying_to, replyAuthor.orEmpty())
            },
            body = editing?.originalText ?: reply?.snippet.orEmpty(),
            tag = "composer-context",
            dismissLabel = stringResource(if (editing != null) R.string.chat_cancel_edit else R.string.chat_cancel_reply),
            onDismiss = if (editing != null) callbacks.onCancelEdit else callbacks.onCancelReply,
        )
    }
}

/** The link card that will travel with the message; the sender can drop it. */
@Composable
private fun LinkDraftBar(title: String, onDismiss: () -> Unit) {
    DraftNote(AetherIcon.Link, null, title, "composer-link", stringResource(R.string.chat_remove_link_preview), onDismiss)
}

@Composable
private fun DraftNote(icon: AetherIcon, title: String?, body: String, tag: String, dismissLabel: String, onDismiss: () -> Unit) {
    val colors = AetherTheme.colors
    AetherTray(Modifier.fillMaxWidth(), shape = MatterShape.Tray, matter = AetherTheme.matter.raised) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(start = 18.dp, end = 8.dp, top = 8.dp, bottom = 8.dp).testTag(tag),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Icon(icon.image, contentDescription = null, tint = colors.ink, modifier = Modifier.size(20.dp))
            Column(Modifier.weight(1f)) {
                if (title != null) Text(title, style = AetherTheme.typography.labelSmall, color = colors.ink, maxLines = 1)
                Text(
                    body,
                    style = AetherTheme.typography.bodySmall,
                    color = colors.inkSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            AetherPebble(onDismiss, contentDescription = dismissLabel, size = 38.dp) {
                Icon(AetherIcon.Close.image, contentDescription = null, modifier = Modifier.size(16.dp))
            }
        }
    }
}

@Composable
private fun MentionSuggestions(mentions: ImmutableList<MentionUi>, onPick: (MentionUi) -> Unit) {
    if (mentions.isEmpty()) return
    AetherTray(Modifier.fillMaxWidth(), matter = AetherTheme.matter.raised) {
        Column(Modifier.fillMaxWidth().heightIn(max = 212.dp).verticalScroll(rememberScrollState()).testTag("composer-mentions")) {
            mentions.forEach { mention -> AetherRow(title = "@" + mention.name, onClick = { onPick(mention) }) }
        }
    }
}

@Composable
private fun InputWell(
    state: ComposerUi,
    drawer: ComposerDrawer,
    callbacks: ComposerCallbacks,
    showAttach: Boolean,
    modifier: Modifier,
) {
    val colors = AetherTheme.colors
    val keyboard = LocalSoftwareKeyboardController.current
    val emojiOpen = drawer == ComposerDrawer.EMOJI
    Row(
        modifier = modifier.heightIn(min = WELL_HEIGHT).matter(AetherTheme.matter.well, WellShape).contrastOutline(WellShape).padding(4.dp),
        verticalAlignment = Alignment.Bottom,
    ) {
        WellButton(
            icon = if (emojiOpen) AetherIcon.Keyboard else AetherIcon.Smile,
            label = stringResource(if (emojiOpen) R.string.chat_keyboard else R.string.chat_emoji),
            tag = "composer-emoji",
        ) {
            if (drawer == ComposerDrawer.NONE) keyboard?.hide() else keyboard?.show()
            callbacks.onToggleDrawer()
        }
        Box(
            modifier = Modifier.weight(1f).heightIn(min = WELL_HEIGHT - 8.dp).padding(horizontal = 4.dp, vertical = 11.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            if (state.text.isEmpty()) {
                Text(stringResource(R.string.chat_composer_hint), style = AetherTheme.typography.body, color = colors.inkSecondary)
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
                cursorBrush = SolidColor(colors.ink),
                maxLines = MAX_LINES,
                modifier = Modifier.fillMaxWidth().testTag("composer-input"),
            )
        }
        if (state.editing == null && showAttach) {
            WellButton(AetherIcon.Attach, stringResource(R.string.chat_attach), "composer-attach", callbacks.onAttach)
        }
    }
}

/** An icon that lies in the well; it only becomes a body of its own while it is pressed. */
@Composable
private fun WellButton(icon: AetherIcon, label: String, tag: String, onClick: () -> Unit) {
    val press = rememberPress()
    Box(
        modifier = Modifier
            .size(WELL_HEIGHT - 8.dp)
            .squish(press)
            .swell(press, matter = AetherTheme.matter.control, shape = MatterShape.Capsule, inset = 0.dp)
            .clickable(remember { MutableInteractionSource() }, indication = null, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = label }
            .testTag(tag),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon.image, contentDescription = null, tint = AetherTheme.colors.inkSecondary, modifier = Modifier.size(23.dp))
    }
}

private enum class Trailing(val icon: AetherIcon, val label: Int, val longLabel: Int) {
    SEND(AetherIcon.Send, R.string.chat_send, R.string.chat_send_options),
    VOICE(AetherIcon.Mic, R.string.chat_record_voice, R.string.chat_switch_to_video),
    VIDEO(AetherIcon.VideoOn, R.string.chat_record_video, R.string.chat_switch_to_voice),
}

@Composable
private fun TrailingButton(state: ComposerUi, recordMode: RecordMode, callbacks: ComposerCallbacks, showRecorder: Boolean) {
    val haptics = AetherTheme.haptics
    val motion = AetherTheme.motion
    val press = rememberPress()
    val target = when {
        state.canSend || state.editing != null || !showRecorder -> Trailing.SEND
        recordMode == RecordMode.VOICE -> Trailing.VOICE
        else -> Trailing.VIDEO
    }
    AetherPebble(
        onClick = {
            when (target) {
                Trailing.SEND -> callbacks.onSend()
                Trailing.VOICE -> callbacks.onRecord(RecordMode.VOICE)
                Trailing.VIDEO -> callbacks.onRecord(RecordMode.VIDEO_CIRCLE)
            }
        },
        contentDescription = stringResource(target.label),
        size = WELL_HEIGHT,
        style = if (target == Trailing.SEND) PebbleStyle.Mine else PebbleStyle.Film,
        haptic = if (target == Trailing.SEND) HapticEvent.PrimaryTap else HapticEvent.VoiceLock,
        press = press,
        onLongClick = {
            haptics.perform(HapticEvent.Detent)
            press.knock(Offset.Zero)
            if (target != Trailing.SEND) {
                callbacks.onToggleRecordMode()
            } else if (state.editing == null && state.canSend) {
                callbacks.onSendOptions()
            }
        },
        onLongClickLabel = stringResource(target.longLabel),
        modifier = Modifier.testTag("composer-trailing"),
    ) {
        AnimatedContent(
            targetState = target,
            transitionSpec = {
                (scaleIn(motion.orbBloom()) + fadeIn(motion.fade())) togetherWith (scaleOut(motion.swipeSnap()) + fadeOut(motion.fade()))
            },
            label = "trailing",
        ) { mode -> Icon(mode.icon.image, contentDescription = null, modifier = Modifier.size(24.dp)) }
    }
}

private val WellShape = MatterShape(28.dp, edge = 14.dp)
private val WELL_HEIGHT = 56.dp
private val DEFAULT_DRAWER_HEIGHT = 300.dp
private const val MAX_LINES = 6
