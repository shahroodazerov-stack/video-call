package com.aether.feature.chat.conversation.components

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.avatar.AetherAvatar
import com.aether.core.designsystem.avatar.AvatarUiModel
import com.aether.core.designsystem.controls.AetherPebble
import com.aether.core.designsystem.controls.BackPebble
import com.aether.core.designsystem.controls.TypingBubbles
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.icon.AetherIconSize
import com.aether.core.designsystem.icon.AetherIcons
import com.aether.core.designsystem.icon.image
import com.aether.core.designsystem.matter.Give
import com.aether.core.designsystem.matter.rememberPress
import com.aether.core.designsystem.matter.squish
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.sync.chat.ChatActivity
import com.aether.feature.chat.R
import com.aether.feature.chat.conversation.ConversationHeaderUi
import com.aether.feature.chat.ui.ChatFormatters

/** Who this chat is with. There is no bar: three pebbles and a person float over the messages, which fade out below. */
@Composable
fun ConversationHeader(
    header: ConversationHeaderUi,
    formatters: ChatFormatters,
    onBack: () -> Unit,
    onOpenInfo: () -> Unit,
    onVerify: () -> Unit,
    onCall: (video: Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val press = rememberPress()
    Row(
        modifier = modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        BackPebble(onBack, contentDescription = stringResource(R.string.chat_back))
        Row(
            modifier = Modifier
                .weight(1f)
                .squish(press, give = Give.Stiff)
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    role = Role.Button,
                    onClick = onOpenInfo,
                ),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            AetherAvatar(
                model = AvatarUiModel(id = header.avatarId, displayName = header.title, isOnline = header.online),
                size = 50.dp,
                press = press,
            )
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = if (header.isNoteToSelf) stringResource(R.string.chat_note_to_self) else header.title,
                        style = AetherTheme.typography.titleSmall,
                        color = AetherTheme.colors.ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    ShieldButton(header.isVerified, onVerify)
                }
                HeaderSubtitle(header, formatters)
            }
        }
        if (header.canCall && !header.isNoteToSelf) {
            AetherPebble(
                onClick = { onCall(false) },
                contentDescription = stringResource(R.string.chat_voice_call),
                modifier = Modifier.testTag("header-voice-call"),
                size = 48.dp,
            ) {
                Icon(AetherIcon.Calls.image, contentDescription = null, modifier = Modifier.size(21.dp))
            }
            AetherPebble(onClick = { onCall(true) }, contentDescription = stringResource(R.string.chat_video_call), size = 48.dp) {
                Icon(AetherIcon.VideoOn.image, contentDescription = null, modifier = Modifier.size(22.dp))
            }
        }
    }
}

/** Says whether the safety number was compared, and leads to it. */
@Composable
private fun ShieldButton(verified: Boolean, onVerify: () -> Unit) {
    val colors = AetherTheme.colors
    val label = stringResource(if (verified) R.string.chat_e2ee_verified else R.string.chat_e2ee_unverified)
    Box(
        modifier = Modifier
            .size(30.dp)
            .squish()
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                role = Role.Button,
                onClick = onVerify,
            )
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = AetherIcons.vector(if (verified) AetherIcon.Shield else AetherIcon.LockShield, AetherIconSize.Compact),
            contentDescription = null,
            tint = if (verified) colors.online else colors.inkTertiary,
            modifier = Modifier.size(16.dp),
        )
    }
}

@Composable
private fun HeaderSubtitle(header: ConversationHeaderUi, formatters: ChatFormatters) {
    val colors = AetherTheme.colors
    val activity = header.activities.values.firstOrNull { it != ChatActivity.IDLE }
    val activityText = activity?.let { activityLabel(header, it) }
    val disappearing = header.disappearingSeconds
    val text = activityText ?: when {
        header.isChannel -> stringResource(R.string.chat_channel)
        header.isGroup -> pluralStringResource(R.plurals.chat_members, header.memberCount, header.memberCount)
        header.isBroadcast -> pluralStringResource(R.plurals.chat_recipients, header.memberCount, header.memberCount)
        header.online -> stringResource(R.string.chat_online)
        header.peerUserId != null -> formatters.lastSeen(header.lastSeenMillis)
        else -> ""
    }
    AnimatedContent(targetState = text, transitionSpec = { fadeIn() togetherWith fadeOut() }, label = "presence") { label ->
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        ) {
            if (activityText != null && label == activityText) {
                TypingBubbles(Modifier.padding(end = 6.dp), size = 12.dp)
            }
            if (disappearing != null && activityText == null) {
                Icon(
                    AetherIcon.Timer.image,
                    contentDescription = null,
                    tint = colors.inkSecondary,
                    modifier = Modifier.size(12.dp).padding(end = 2.dp),
                )
            }
            Text(
                text = label,
                style = AetherTheme.typography.caption,
                color = if (activityText != null) colors.ink else colors.inkSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun activityLabel(header: ConversationHeaderUi, activity: ChatActivity): String {
    val active = header.activities.filterValues { it != ChatActivity.IDLE }
    if (!header.isGroup) {
        return stringResource(
            when (activity) {
                ChatActivity.RECORDING_VOICE -> R.string.chat_recording_voice
                ChatActivity.RECORDING_VIDEO -> R.string.chat_recording_video
                else -> R.string.chat_typing
            },
        )
    }
    if (active.size > 1) return pluralStringResource(R.plurals.chat_group_many_typing, active.size, active.size)
    val name = active.keys.first()
    return if (activity == ChatActivity.TYPING) stringResource(
        R.string.chat_group_typing,
        name,
    ) else stringResource(R.string.chat_group_recording, name)
}
