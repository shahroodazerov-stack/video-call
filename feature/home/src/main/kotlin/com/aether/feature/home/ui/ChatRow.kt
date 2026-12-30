package com.aether.feature.home.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.avatar.AetherAvatar
import com.aether.core.designsystem.controls.AetherBadge
import com.aether.core.designsystem.controls.TypingBubbles
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.icon.AetherIconSize
import com.aether.core.designsystem.icon.AetherIcons
import com.aether.core.designsystem.icon.AnimatedMessageTick
import com.aether.core.designsystem.icon.MessageTickStatus
import com.aether.core.designsystem.matter.Give
import com.aether.core.designsystem.matter.MatterShape
import com.aether.core.designsystem.matter.matter
import com.aether.core.designsystem.matter.rememberPress
import com.aether.core.designsystem.matter.soapBubble
import com.aether.core.designsystem.matter.squish
import com.aether.core.designsystem.matter.swell
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.feature.home.R
import com.aether.feature.home.model.ActivityKind
import com.aether.feature.home.model.ChatPreview
import com.aether.feature.home.model.ChatRowUi
import com.aether.feature.home.model.LiveActivity
import com.aether.feature.home.model.NoticeKind
import com.aether.feature.home.model.PreviewKind
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf

/**
 * One conversation: a person's bubble next to two lines of plain text. The row is part of the page until it is
 * touched; then it swells up under the finger and the bubble dents.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun ChatRow(
    row: ChatRowUi,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    onLongClick: (() -> Unit)? = null,
    customActions: ImmutableList<CustomAccessibilityAction> = persistentListOf(),
) {
    val secondLine = secondLine(row)
    val description = listOfNotNull(
        row.title,
        secondLine.text,
        row.timeLabel,
        if (row.unread > 0) pluralStringResource(R.plurals.home_unread, row.unread, row.unread) else null,
        if (row.mentions > 0) stringResource(R.string.home_mention) else null,
        if (row.muted) stringResource(R.string.home_muted) else null,
    ).joinToString(", ")
    val peekLabel = stringResource(R.string.home_peek)
    val press = rememberPress()
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 78.dp)
            .squish(press, give = Give.Stiff)
            .swell(press)
            .testTag(HomeTestTags.row(row.id))
            .combinedClickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onClick,
                onLongClick = onLongClick,
                onLongClickLabel = peekLabel,
            )
            .clearAndSetSemantics {
                contentDescription = description
                onClick { onClick(); true }
                if (onLongClick != null) onLongClick(peekLabel) { onLongClick(); true }
                if (customActions.isNotEmpty()) this.customActions = customActions
            }
            .padding(horizontal = 18.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        AetherAvatar(row.avatar, size = 58.dp, contentDescription = null, press = press)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            TitleLine(row)
            PreviewLine(row, secondLine)
        }
    }
}

@Composable
private fun TitleLine(row: ChatRowUi) {
    val colors = AetherTheme.colors
    val type = AetherTheme.typography
    Row(verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f).padding(end = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                row.title,
                style = if (row.hasUnread) type.titleSmall else type.bodyEmphasis,
                color = colors.ink,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            if (row.muted) RowMark(AetherIcon.BellOff, Modifier.padding(start = 6.dp))
            if (row.pinned) RowMark(AetherIcon.Pin, Modifier.padding(start = 6.dp))
        }
        row.tick?.let { AnimatedMessageTick(it, Modifier.padding(end = 4.dp), tint = rowTickTint(it)) }
        Text(row.timeLabel, style = type.timestamp, color = if (row.hasUnread) colors.ink else colors.inkSecondary, maxLines = 1)
    }
}

/** On the open canvas a seen message is in full ink and a waiting one fades back. */
@Composable
private fun rowTickTint(status: MessageTickStatus): Color = when (status) {
    MessageTickStatus.Read -> AetherTheme.colors.ink
    MessageTickStatus.Failed -> AetherTheme.colors.error
    else -> AetherTheme.colors.inkTertiary
}

@Composable
private fun RowMark(icon: AetherIcon, modifier: Modifier) {
    Icon(
        AetherIcons.vector(icon, AetherIconSize.Compact),
        contentDescription = null,
        tint = AetherTheme.colors.inkTertiary,
        modifier = modifier.size(14.dp),
    )
}

@Composable
private fun PreviewLine(row: ChatRowUi, line: SecondLine) {
    val colors = AetherTheme.colors
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (line.live) TypingBubbles(size = 13.dp)
        Text(
            line.annotated(),
            style = AetherTheme.typography.bodySmall,
            color = if (line.live) colors.ink else colors.inkSecondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f).testTag(HomeTestTags.preview(row.id)),
        )
        if (row.mentions > 0) MentionBubble()
        when {
            row.unread > 0 -> AetherBadge(row.unread, Modifier.testTag(HomeTestTags.badge(row.id)), quiet = row.muted)
            row.markedUnread -> Spacer(Modifier.size(12.dp).matter(AetherTheme.matter.mine, MatterShape.Bead))
        }
    }
}

/** Someone means you: a small live bubble, unlike the solid count next to it. */
@Composable
private fun MentionBubble() {
    Box(Modifier.size(24.dp).soapBubble(hero = false, seed = 3f), contentAlignment = Alignment.Center) {
        Icon(
            AetherIcons.vector(AetherIcon.At, AetherIconSize.Compact),
            null,
            tint = AetherTheme.colors.ink,
            modifier = Modifier.size(13.dp),
        )
    }
}

/** The second line, resolved to text; [prefix] (the draft label or the sender) is drawn emphasised. */
@Immutable
private class SecondLine(val prefix: String?, val body: String, val live: Boolean, val draft: Boolean) {
    val text: String get() = listOfNotNull(prefix, body).joinToString(" ")

    @Composable
    fun annotated(): AnnotatedString = buildAnnotatedString {
        if (prefix != null) {
            val color = if (draft) AetherTheme.colors.alert else AetherTheme.colors.ink
            pushStyle(SpanStyle(color = color))
            append(prefix)
            pop()
            append(' ')
        }
        append(body)
    }
}

@Composable
private fun secondLine(row: ChatRowUi): SecondLine {
    row.activity?.let { return SecondLine(null, activityText(it), live = true, draft = false) }
    row.draft?.let { return SecondLine(stringResource(R.string.home_draft), it, live = false, draft = true) }
    return when (val preview = row.preview) {
        ChatPreview.Empty -> SecondLine(null, stringResource(R.string.home_no_messages), live = false, draft = false)
        ChatPreview.Deleted -> SecondLine(null, stringResource(R.string.home_deleted), live = false, draft = false)
        is ChatPreview.Message -> {
            val label = kindLabel(preview.kind)
            val body = when {
                preview.kind == PreviewKind.Text -> preview.text.orEmpty()
                preview.text.isNullOrBlank() -> label
                else -> "$label · ${preview.text}"
            }
            val sender = when {
                preview.fromSelf -> stringResource(R.string.home_you) + ":"
                preview.sender != null -> preview.sender + ":"
                else -> null
            }
            SecondLine(sender, body, live = false, draft = false)
        }
        is ChatPreview.Notice -> {
            val body = noticeLabel(preview.kind)
            val sender = when {
                preview.fromSelf -> stringResource(R.string.home_you) + ":"
                preview.sender != null -> preview.sender + ":"
                else -> null
            }
            SecondLine(sender, body, live = false, draft = false)
        }
    }
}

@Composable
private fun activityText(activity: LiveActivity): String {
    val actor = activity.actor
    return when (activity.kind) {
        ActivityKind.Typing -> actor?.let { stringResource(R.string.home_named_typing, it) } ?: stringResource(R.string.home_typing)
        ActivityKind.RecordingVoice -> actor?.let { stringResource(R.string.home_named_recording_voice, it) }
            ?: stringResource(R.string.home_recording_voice)
        ActivityKind.RecordingVideo -> actor?.let { stringResource(R.string.home_named_recording_video, it) }
            ?: stringResource(R.string.home_recording_video)
    }
}

@Composable
private fun noticeLabel(kind: NoticeKind): String = stringResource(
    when (kind) {
        NoticeKind.TimerOn -> R.string.home_preview_timer_on
        NoticeKind.TimerOff -> R.string.home_preview_timer_off
        NoticeKind.Created -> R.string.home_preview_group_created
        NoticeKind.Added -> R.string.home_preview_members_added
        NoticeKind.AddedYou -> R.string.home_preview_added_you
        NoticeKind.Removed -> R.string.home_preview_members_removed
        NoticeKind.Left -> R.string.home_preview_left
        NoticeKind.RoleChanged -> R.string.home_preview_role_changed
        NoticeKind.Renamed -> R.string.home_preview_renamed
        NoticeKind.IconChanged -> R.string.home_preview_icon_changed
        NoticeKind.DescriptionChanged -> R.string.home_preview_description_changed
        NoticeKind.SafetyNumberChanged -> R.string.home_preview_safety_number_changed
        NoticeKind.MarkedVerified -> R.string.home_preview_marked_verified
        NoticeKind.MarkedUnverified -> R.string.home_preview_marked_unverified
        NoticeKind.MessagePending -> R.string.home_preview_pending
    },
)

@Composable
internal fun kindLabel(kind: PreviewKind): String = stringResource(
    when (kind) {
        PreviewKind.Text, PreviewKind.Other -> R.string.home_preview_other
        PreviewKind.Photo -> R.string.home_preview_photo
        PreviewKind.Video -> R.string.home_preview_video
        PreviewKind.Voice -> R.string.home_preview_voice
        PreviewKind.VideoCircle -> R.string.home_preview_video_circle
        PreviewKind.Document -> R.string.home_preview_document
        PreviewKind.Sticker -> R.string.home_preview_sticker
        PreviewKind.Gif -> R.string.home_preview_gif
        PreviewKind.Location -> R.string.home_preview_location
        PreviewKind.Contact -> R.string.home_preview_contact
        PreviewKind.Poll -> R.string.home_preview_poll
        PreviewKind.Checklist -> R.string.home_preview_checklist
        PreviewKind.Call -> R.string.home_preview_call
        PreviewKind.Album -> R.string.home_preview_album
        PreviewKind.Event -> R.string.home_preview_event
        PreviewKind.StoryReply -> R.string.home_preview_story_reply
    },
)
