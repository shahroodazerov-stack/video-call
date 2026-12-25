package com.aether.feature.chat.conversation.components

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.Timer
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.avatar.AetherAvatar
import com.aether.core.designsystem.avatar.AvatarUiModel
import com.aether.core.designsystem.glass.AetherGlassSurface
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.icon.AetherIcons
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.sync.chat.ChatActivity
import com.aether.feature.chat.R
import com.aether.feature.chat.conversation.ConversationHeaderUi
import com.aether.feature.chat.ui.ChatFormatters

/**
 * Phase 089 — floating frosted header: back, avatar with online dot, title and live presence subtitle
 * (typing/recording wave, online, last seen, member count), the E2EE shield (tap to verify) and 1-tap call buttons.
 */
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
    val colors = AetherTheme.colors
    AetherGlassSurface(
        modifier = modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp),
        shape = RoundedCornerShape(26.dp),
    ) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = stringResource(R.string.chat_back), tint = colors.ink)
            }
            Row(
                Modifier.weight(1f).clip(RoundedCornerShape(18.dp)).clickable(onClick = onOpenInfo).padding(vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                AetherAvatar(
                    model = AvatarUiModel(id = header.avatarId, displayName = header.title, isOnline = header.online),
                    size = 40.dp,
                )
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        text = if (header.isNoteToSelf) stringResource(R.string.chat_note_to_self) else header.title,
                        style = AetherTheme.typography.titleSmall,
                        color = colors.ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    HeaderSubtitle(header, formatters)
                }
            }
            ShieldButton(header.isVerified, onVerify)
            if (header.canCall && !header.isNoteToSelf) {
                IconButton(onClick = { onCall(false) }) {
                    Icon(Icons.Rounded.Call, contentDescription = stringResource(R.string.chat_voice_call), tint = colors.ink)
                }
                IconButton(onClick = { onCall(true) }) {
                    Icon(Icons.Rounded.Videocam, contentDescription = stringResource(R.string.chat_video_call), tint = colors.ink)
                }
            }
        }
    }
}

@Composable
private fun ShieldButton(verified: Boolean, onVerify: () -> Unit) {
    val colors = AetherTheme.colors
    IconButton(onClick = onVerify) {
        Icon(
            imageVector = AetherIcons.vector(AetherIcon.LockShield),
            contentDescription = stringResource(if (verified) R.string.chat_e2ee_verified else R.string.chat_e2ee_unverified),
            tint = if (verified) colors.online else colors.inkSecondary,
            modifier = Modifier.size(22.dp),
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
                TypingWave(color = colors.accent, modifier = Modifier.padding(end = 6.dp))
            }
            if (disappearing != null && activityText == null) {
                Icon(
                    Icons.Rounded.Timer,
                    contentDescription = null,
                    tint = colors.inkSecondary,
                    modifier = Modifier.size(12.dp).padding(end = 2.dp),
                )
            }
            Text(
                text = label,
                style = AetherTheme.typography.caption,
                color = if (activityText != null || header.online) colors.accent else colors.inkSecondary,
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

/** Phase 095 — three dots rising and falling in a staggered wave. */
@Composable
fun TypingWave(color: Color, modifier: Modifier = Modifier, dotSize: Dp = 5.dp) {
    val animate = AetherTheme.motion.ambientAnimationsEnabled
    val transition = rememberInfiniteTransition(label = "typingWave")
    Row(
        modifier.height(dotSize * 2.4f),
        horizontalArrangement = Arrangement.spacedBy(dotSize * 0.6f),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        repeat(DOTS) { index ->
            val phase by transition.animateFloat(
                initialValue = 0f,
                targetValue = 1f,
                animationSpec = infiniteRepeatable(tween(WAVE_MILLIS, delayMillis = index * STAGGER_MILLIS), RepeatMode.Reverse),
                label = "dot$index",
            )
            val lift = if (animate) phase else 0.5f
            Box(
                Modifier
                    .offset(y = -(dotSize * 0.7f) * lift)
                    .size(dotSize)
                    .clip(CircleShape)
                    .background(color.copy(alpha = MIN_ALPHA + (1f - MIN_ALPHA) * lift)),
            )
        }
    }
}

private const val DOTS = 3
private const val WAVE_MILLIS = 420
private const val STAGGER_MILLIS = 140
private const val MIN_ALPHA = 0.35f
