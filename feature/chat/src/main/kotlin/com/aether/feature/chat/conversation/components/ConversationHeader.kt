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
import androidx.compose.foundation.interaction.MutableInteractionSource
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
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.avatar.AetherAvatar
import com.aether.core.designsystem.avatar.AvatarUiModel
import com.aether.core.designsystem.controls.AetherOrbButton
import com.aether.core.designsystem.controls.OrbStyle
import com.aether.core.designsystem.glass.AetherGlassSurface
import com.aether.core.designsystem.glass.GlassSpec
import com.aether.core.designsystem.haptics.HapticEvent
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.icon.AetherIconSize
import com.aether.core.designsystem.icon.AetherIcons
import com.aether.core.designsystem.tactile.TactilePressSpec
import com.aether.core.designsystem.tactile.TactileSound
import com.aether.core.designsystem.tactile.aetherTactilePress
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.sync.chat.ChatActivity
import com.aether.feature.chat.R
import com.aether.feature.chat.conversation.ConversationHeaderUi
import com.aether.feature.chat.ui.ChatFormatters

private val HeaderGlassSpec = GlassSpec(
    blurRadius = 26.dp,
    highlightAlpha = 0.28f,
    hairlineWidth = 0.85.dp,
)

private val HeaderIdentityTactileSpec = TactilePressSpec(
    pressedScale = 0.975f,
    maxTiltDegrees = 2.6f,
    rippleMaxRadiusDp = 96f,
    hapticEvent = HapticEvent.CeramicTap,
    sound = TactileSound.CeramicClick,
)

private val ShieldTactileSpec = TactilePressSpec(
    pressedScale = 0.92f,
    maxTiltDegrees = 4.5f,
    rippleMaxRadiusDp = 44f,
    hapticEvent = HapticEvent.CeramicTap,
    sound = TactileSound.CeramicClick,
)

/**
 * Levitating smoked-crystal conversation header: 3D smoked-glass back orb, hybrid optical-glass avatar with
 * presence gem, crisp contact name and live presence subtitle, discreet E2EE shield, and spherical smoked-glass
 * Voice & Video call orbs with brushed champagne-gold hardware detailing.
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
    val eco = AetherTheme.ecoMode
    val callIconTint = if (colors.isDark) colors.specularHighlight else colors.ink
    AetherGlassSurface(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 10.dp, vertical = 6.dp),
        shape = RoundedCornerShape(28.dp),
        spec = HeaderGlassSpec,
        shadowElevation = 10.dp,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .champagneBottomRim(
                    rimColor = colors.specularHighlight,
                    alpha = if (colors.isDark) BOTTOM_RIM_DARK_ALPHA else BOTTOM_RIM_LIGHT_ALPHA,
                    enabled = !eco,
                )
                .padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AetherOrbButton(
                onClick = onBack,
                contentDescription = stringResource(R.string.chat_back),
                size = 38.dp,
                style = OrbStyle.SmokedGlass,
                haptic = HapticEvent.CeramicTap,
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                    contentDescription = null,
                    tint = colors.ink,
                    modifier = Modifier.size(19.dp),
                )
            }
            Spacer(Modifier.width(8.dp))
            Row(
                modifier = Modifier
                    .weight(1f)
                    .aetherTactilePress(
                        enabled = true,
                        spec = HeaderIdentityTactileSpec,
                        causticColor = colors.specularHighlight,
                    )
                    .clip(RoundedCornerShape(20.dp))
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        role = Role.Button,
                        onClick = onOpenInfo,
                    )
                    .padding(horizontal = 4.dp, vertical = 2.dp),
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
                HeaderCallOrbs(iconTint = callIconTint, onCall = onCall)
            }
        }
    }
}

@Composable
private fun HeaderCallOrbs(iconTint: Color, onCall: (video: Boolean) -> Unit) {
    Spacer(Modifier.width(4.dp))
    AetherOrbButton(
        onClick = { onCall(false) },
        contentDescription = stringResource(R.string.chat_voice_call),
        size = 40.dp,
        style = OrbStyle.SmokedGlass,
        haptic = HapticEvent.CeramicTap,
    ) {
        Icon(
            imageVector = Icons.Rounded.Call,
            contentDescription = null,
            tint = iconTint,
            modifier = Modifier.size(19.dp),
        )
    }
    Spacer(Modifier.width(6.dp))
    AetherOrbButton(
        onClick = { onCall(true) },
        contentDescription = stringResource(R.string.chat_video_call),
        size = 40.dp,
        style = OrbStyle.SmokedGlass,
        haptic = HapticEvent.CeramicTap,
    ) {
        Icon(
            imageVector = Icons.Rounded.Videocam,
            contentDescription = null,
            tint = iconTint,
            modifier = Modifier.size(20.dp),
        )
    }
}

private fun Modifier.champagneBottomRim(rimColor: Color, alpha: Float, enabled: Boolean): Modifier {
    if (!enabled) return this
    return drawWithCache {
        val brush = Brush.horizontalGradient(
            0.0f to Color.Transparent,
            0.18f to rimColor.copy(alpha = alpha),
            0.50f to rimColor.copy(alpha = alpha * 1.35f),
            0.82f to rimColor.copy(alpha = alpha),
            1.0f to Color.Transparent,
        )
        val strokePx = 0.85.dp.toPx()
        val y = size.height - strokePx / 2f
        onDrawWithContent {
            drawContent()
            drawLine(
                brush = brush,
                start = Offset(0f, y),
                end = Offset(size.width, y),
                strokeWidth = strokePx,
            )
        }
    }
}

@Composable
private fun ShieldButton(verified: Boolean, onVerify: () -> Unit) {
    val colors = AetherTheme.colors
    val label = stringResource(if (verified) R.string.chat_e2ee_verified else R.string.chat_e2ee_unverified)
    Box(
        modifier = Modifier
            .size(32.dp)
            .aetherTactilePress(
                enabled = true,
                spec = ShieldTactileSpec,
                causticColor = if (verified) colors.online else colors.specularHighlight,
            )
            .clip(CircleShape)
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
            imageVector = AetherIcons.vector(AetherIcon.LockShield, AetherIconSize.Compact),
            contentDescription = null,
            tint = if (verified) colors.online else colors.inkSecondary.copy(alpha = UNVERIFIED_SHIELD_ALPHA),
            modifier = Modifier.size(17.dp),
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
    val animate = AetherTheme.motion.ambientAnimationsEnabled && !AetherTheme.ecoMode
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
private const val BOTTOM_RIM_DARK_ALPHA = 0.24f
private const val BOTTOM_RIM_LIGHT_ALPHA = 0.20f
private const val UNVERIFIED_SHIELD_ALPHA = 0.72f
