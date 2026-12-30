package com.aether.feature.chat.conversation.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.RadioButtonUnchecked
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.avatar.AetherAvatar
import com.aether.core.designsystem.avatar.AvatarUiModel
import com.aether.core.designsystem.bubble.AetherMessageBubble
import com.aether.core.designsystem.bubble.ClusterPosition
import com.aether.core.designsystem.bubble.LocalAetherBubbleGeometry
import com.aether.core.designsystem.bubble.MessageBubbleUiModel
import com.aether.core.designsystem.bubble.ReplyQuote
import com.aether.core.designsystem.controls.AetherCeramicCard
import com.aether.core.designsystem.glass.AetherGlassSurface
import com.aether.core.designsystem.glass.GlassSpec
import com.aether.core.designsystem.haptics.HapticEvent
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.icon.AetherIcons
import com.aether.core.designsystem.icon.AnimatedMessageTick
import com.aether.core.designsystem.icon.MessageTickStatus
import com.aether.core.designsystem.tactile.TactilePressSpec
import com.aether.core.designsystem.tactile.TactileSound
import com.aether.core.designsystem.tactile.aetherTactilePress
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.feature.chat.R
import com.aether.feature.chat.model.AttachmentUi
import com.aether.feature.chat.model.MessageKind
import com.aether.feature.chat.model.MessageUiModel
import com.aether.feature.chat.model.PollUi
import com.aether.feature.chat.model.ReplyPreviewUi
import com.aether.feature.chat.ui.ChatFormatters
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf

private val VoiceBubbleGlassSpec = GlassSpec(
    blurRadius = 22.dp,
    highlightAlpha = 0.26f,
    hairlineWidth = 0.85.dp,
    fallbackMinAlpha = 0.90f,
)

private val ThreadChipGlassSpec = GlassSpec(
    blurRadius = 16.dp,
    highlightAlpha = 0.20f,
    hairlineWidth = 0.75.dp,
    fallbackMinAlpha = 0.86f,
)

private val ThreadChipTactileSpec = TactilePressSpec(
    pressedScale = 0.95f,
    maxTiltDegrees = 3.2f,
    rippleMaxRadiusDp = 72f,
    hapticEvent = HapticEvent.CeramicTap,
    sound = TactileSound.CeramicClick,
)

private val PollCardShape = RoundedCornerShape(22.dp)
private val VoiceCapsuleShape = RoundedCornerShape(24.dp)

/** Per-row presentation flags computed by the timeline. */
@Immutable
data class MessageRowState(
    val position: ClusterPosition,
    val showSender: Boolean,
    val highlighted: Boolean,
    val selecting: Boolean,
    val selected: Boolean,
    /** Avatar ids of the latest thread repliers (Phase 106). */
    val threadParticipants: ImmutableList<String> = persistentListOf(),
)

/** Row-level callbacks (gestures, quote jumps, reactions, retry, threads). */
class MessageRowCallbacks(
    val onTap: (MessageUiModel) -> Unit,
    val onDoubleTap: (MessageUiModel) -> Unit,
    val onLongPress: (MessageUiModel, Rect) -> Unit,
    val onSwipeReply: (MessageUiModel) -> Unit,
    val onQuoteClick: (String) -> Unit,
    val onToggleReaction: (MessageUiModel, String) -> Unit,
    val onShowReactors: (MessageUiModel) -> Unit,
    val onRetry: (MessageUiModel) -> Unit,
    val onOpenThread: (MessageUiModel) -> Unit,
    val replyAuthor: (ReplyPreviewUi) -> String,
    val content: MessageContentActions,
)

/**
 * One message in the timeline (Phases 090–092): clustered 3D [AetherMessageBubble], sculpted beveled
 * [AetherCeramicCard] polls, recessed smoked-glass voice capsules, magnetic swipe-to-reply, tap/double-tap/
 * long-press gestures, highlight pulse, floating 3D reaction orbs, thread reply pill, and failed-send retry.
 */
@Composable
fun MessageRow(
    message: MessageUiModel,
    state: MessageRowState,
    formatters: ChatFormatters,
    callbacks: MessageRowCallbacks,
    modifier: Modifier = Modifier,
) {
    var revealed by remember(message.id) { mutableStateOf(false) }
    var bounds by remember { mutableStateOf(Rect.Zero) }
    val pulse = remember { Animatable(0f) }
    val motion = AetherTheme.motion
    LaunchedEffect(state.highlighted) {
        if (state.highlighted) {
            pulse.snapTo(1f)
            pulse.animateTo(0f, if (motion.reducedMotion) tween(0) else tween(PULSE_MILLIS))
        }
    }
    val accent = AetherTheme.colors.accent
    val tapLabel = stringResource(if (state.selecting) R.string.chat_action_select else R.string.chat_exact_time_reveal)
    val menuLabel = stringResource(R.string.chat_send_options)
    val selectedLabel = stringResource(R.string.chat_selected_single)
    Row(
        modifier
            .fillMaxWidth()
            .background(accent.copy(alpha = HIGHLIGHT_ALPHA * pulse.value + if (state.selected) SELECTED_ALPHA else 0f))
            .testTag("message-${message.id}")
            .semantics(mergeDescendants = false) {
                selected = state.selected
                if (state.selected) stateDescription = selectedLabel
                onClick(tapLabel) {
                    if (state.selecting) callbacks.onTap(message) else revealed = !revealed
                    true
                }
                onLongClick(menuLabel) {
                    callbacks.onLongPress(message, bounds)
                    true
                }
            }
            .pointerInput(message.id, state.selecting) {
                detectTapGestures(
                    onTap = { if (state.selecting) callbacks.onTap(message) else revealed = !revealed },
                    onDoubleTap = if (state.selecting || message.isRevoked) null else ({ callbacks.onDoubleTap(message) }),
                    onLongPress = { callbacks.onLongPress(message, bounds) },
                )
            }
            .padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (state.selecting) {
            Icon(
                if (state.selected) Icons.Rounded.CheckCircle else Icons.Rounded.RadioButtonUnchecked,
                contentDescription = null,
                tint = if (state.selected) accent else AetherTheme.colors.inkTertiary,
                modifier = Modifier.padding(end = 6.dp).size(22.dp),
            )
        }
        Column(Modifier.weight(1f)) {
            SwipeToReply(enabled = !state.selecting && !message.isRevoked, onReply = { callbacks.onSwipeReply(message) }) {
                Bubble(message, state, formatters, callbacks, Modifier.onGloballyPositioned { bounds = it.boundsInWindow() })
            }
            RowFooter(message, revealed, state.threadParticipants, formatters, callbacks)
        }
    }
}

/** The bubble alone (no gestures, footer or swipe), used as the lifted copy in the long-press overlay. */
@Composable
fun MessageBubblePreview(
    message: MessageUiModel,
    formatters: ChatFormatters,
    callbacks: MessageRowCallbacks,
    modifier: Modifier = Modifier,
) {
    Bubble(
        message,
        MessageRowState(ClusterPosition.Single, showSender = false, highlighted = false, selecting = false, selected = false),
        formatters,
        callbacks,
        modifier,
    )
}

@Composable
private fun Bubble(
    message: MessageUiModel,
    state: MessageRowState,
    formatters: ChatFormatters,
    callbacks: MessageRowCallbacks,
    modifier: Modifier,
) {
    val activePoll = message.poll?.takeIf { !message.isRevoked && !message.isViewOnce && message.kind == MessageKind.POLL }
    if (activePoll != null) {
        PollBubbleCard(message, activePoll, state, formatters, callbacks, modifier)
        return
    }
    val activeVoice = message.attachments.firstOrNull()?.takeIf {
        !message.isRevoked && !message.isViewOnce && message.kind == MessageKind.VOICE_NOTE
    }
    if (activeVoice != null) {
        VoiceNoteBubbleCard(message, activeVoice, state, formatters, callbacks, modifier)
        return
    }
    val plain = message.isPlainBubble()
    val model = MessageBubbleUiModel(
        id = message.id,
        text = if (plain) message.body.orEmpty() else "",
        isOutgoing = message.isOutgoing,
        timestamp = formatters.time(message.timestampMillis),
        position = state.position,
        tickStatus = message.tick,
        replyQuote = message.replyTo?.let { ReplyQuote(callbacks.replyAuthor(it), it.snippet.ifEmpty { replySnippetFallback(it) }) },
        edited = message.isEdited && !message.isRevoked,
        editedLabel = stringResource(R.string.chat_edited),
    )
    val needsSlot = !plain || (state.showSender && !message.isOutgoing) || message.isForwarded
    AetherMessageBubble(
        model = model,
        modifier = modifier,
        onReplyQuoteClick = message.replyTo?.let { quote -> { callbacks.onQuoteClick(quote.messageId) } },
        media = if (needsSlot) {
            { MessageContent(message, callbacks.content, state.showSender) }
        } else {
            null
        },
    )
}

/** Sculpted dark basalt / porcelain [AetherCeramicCard] poll with brushed champagne-gold rim & 3D crystal progress bars. */
@Composable
private fun PollBubbleCard(
    message: MessageUiModel,
    poll: PollUi,
    state: MessageRowState,
    formatters: ChatFormatters,
    callbacks: MessageRowCallbacks,
    modifier: Modifier,
) {
    val colors = AetherTheme.colors
    val eco = AetherTheme.ecoMode
    val geometry = LocalAetherBubbleGeometry.current
    val goldRimBrush = remember(colors.specularHighlight, colors.isDark) {
        Brush.linearGradient(
            listOf(
                colors.specularHighlight.copy(alpha = if (colors.isDark) 0.56f else 0.38f),
                colors.specularHighlight.copy(alpha = if (colors.isDark) 0.24f else 0.16f),
                colors.specularHighlight.copy(alpha = if (colors.isDark) 0.42f else 0.28f),
            ),
        )
    }
    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(top = geometry.spacingAbove(state.position)),
        contentAlignment = if (message.isOutgoing) Alignment.CenterEnd else Alignment.CenterStart,
    ) {
        AetherCeramicCard(
            shape = PollCardShape,
            modifier = Modifier
                .maxBubbleWidth(POLL_MAX_WIDTH_FRACTION)
                .fillMaxWidth()
                .then(if (!eco) Modifier.shadow(8.dp, PollCardShape, clip = false) else Modifier)
                .border(0.95.dp, goldRimBrush, PollCardShape),
        ) {
            Column(Modifier.fillMaxWidth()) {
                CardHeaderMeta(message, state, callbacks)
                PollContent(message = message, poll = poll, actions = callbacks.content, modifier = Modifier.fillMaxWidth())
                CardTimestampFooter(message, formatters)
            }
        }
    }
}

/** Recessed smoked-glass voice note capsule housing the brushed-gold play orb & turquoise-gold waveform. */
@Composable
private fun VoiceNoteBubbleCard(
    message: MessageUiModel,
    attachment: AttachmentUi,
    state: MessageRowState,
    formatters: ChatFormatters,
    callbacks: MessageRowCallbacks,
    modifier: Modifier,
) {
    val colors = AetherTheme.colors
    val geometry = LocalAetherBubbleGeometry.current
    val capsuleBorder = if (message.isOutgoing) {
        colors.causticGlow.copy(alpha = if (colors.isDark) 0.38f else 0.30f)
    } else {
        colors.specularHighlight.copy(alpha = if (colors.isDark) 0.24f else 0.22f)
    }
    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(top = geometry.spacingAbove(state.position)),
        contentAlignment = if (message.isOutgoing) Alignment.CenterEnd else Alignment.CenterStart,
    ) {
        AetherGlassSurface(
            modifier = Modifier
                .maxBubbleWidth(BUBBLE_MAX_WIDTH_FRACTION)
                .fillMaxWidth(),
            shape = VoiceCapsuleShape,
            hazeState = null,
            spec = VoiceBubbleGlassSpec,
            shadowElevation = 6.dp,
            border = capsuleBorder,
        ) {
            Column(Modifier.fillMaxWidth()) {
                CardHeaderMeta(message, state, callbacks)
                VoiceNoteContent(
                    message = message,
                    attachment = attachment,
                    actions = callbacks.content,
                    embeddedInCapsule = true,
                )
                CardTimestampFooter(message, formatters)
            }
        }
    }
}

@Composable
private fun CardHeaderMeta(message: MessageUiModel, state: MessageRowState, callbacks: MessageRowCallbacks) {
    val colors = AetherTheme.colors
    message.replyTo?.let { reply ->
        val author = callbacks.replyAuthor(reply)
        val snippet = reply.snippet.ifEmpty { replySnippetFallback(reply) }
        val accentBar = remember(colors.causticGlow, colors.specularHighlight) {
            Brush.verticalGradient(listOf(colors.causticGlow, colors.specularHighlight))
        }
        Row(
            modifier = Modifier
                .padding(start = 10.dp, end = 10.dp, top = 8.dp)
                .fillMaxWidth()
                .height(IntrinsicSize.Min)
                .clip(RoundedCornerShape(12.dp))
                .background(colors.ink.copy(alpha = 0.07f))
                .clickable { callbacks.onQuoteClick(reply.messageId) },
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(Modifier.width(3.dp).fillMaxHeight().background(accentBar))
            Column(Modifier.padding(vertical = 6.dp).padding(end = 10.dp)) {
                Text(
                    text = author,
                    style = AetherTheme.typography.labelSmall,
                    color = colors.accent,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    snippet,
                    style = AetherTheme.typography.bodySmall,
                    color = colors.inkSecondary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
    if (state.showSender && !message.isOutgoing && message.senderName != null) {
        Text(
            message.senderName,
            style = AetherTheme.typography.labelSmall,
            color = colors.accent,
            modifier = Modifier.padding(start = 14.dp, end = 14.dp, top = 8.dp),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
    if (message.isForwarded) {
        Text(
            stringResource(if (message.isFrequentlyForwarded) R.string.chat_forwarded_many else R.string.chat_forwarded),
            style = AetherTheme.typography.caption.copy(fontStyle = FontStyle.Italic),
            color = colors.inkSecondary,
            modifier = Modifier.padding(start = 14.dp, end = 14.dp, top = 6.dp),
        )
    }
}

@Composable
private fun CardTimestampFooter(message: MessageUiModel, formatters: ChatFormatters) {
    val colors = AetherTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 14.dp, end = 14.dp, bottom = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.End),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (message.isEdited && !message.isRevoked) {
            Text(stringResource(R.string.chat_edited), style = AetherTheme.typography.timestamp, color = colors.inkSecondary)
        }
        Text(formatters.time(message.timestampMillis), style = AetherTheme.typography.timestamp, color = colors.inkSecondary)
        if (message.isOutgoing && message.tick != null) {
            val tint = when (message.tick) {
                MessageTickStatus.Read -> colors.accent
                MessageTickStatus.Failed -> colors.error
                else -> colors.inkSecondary
            }
            AnimatedMessageTick(message.tick, tint = tint)
        }
    }
}

private fun Modifier.maxBubbleWidth(fraction: Float): Modifier = layout { measurable, constraints ->
    val max = (constraints.maxWidth * fraction).toInt()
    val placeable = measurable.measure(constraints.copy(minWidth = 0, maxWidth = max))
    layout(placeable.width, placeable.height) { placeable.place(0, 0) }
}

@Composable
private fun replySnippetFallback(reply: ReplyPreviewUi): String = stringResource(
    when (reply.kind) {
        MessageKind.IMAGE -> R.string.chat_photo
        MessageKind.VIDEO -> R.string.chat_video
        MessageKind.GIF -> R.string.chat_gif
        MessageKind.VOICE_NOTE -> R.string.chat_voice_message
        MessageKind.VIDEO_CIRCLE -> R.string.chat_video_message
        MessageKind.DOCUMENT -> R.string.chat_document
        MessageKind.ALBUM -> R.string.chat_album
        MessageKind.STICKER -> R.string.chat_sticker
        MessageKind.LOCATION -> R.string.chat_location
        MessageKind.CONTACT -> R.string.chat_contact
        MessageKind.EVENT -> R.string.chat_event
        MessageKind.POLL -> R.string.chat_poll
        MessageKind.CHECKLIST -> R.string.chat_checklist
        else -> R.string.chat_revoked_other
    },
)

/** Plain text (no markdown, no media) renders through the bubble's own text+inline-meta fast path. */
private fun MessageUiModel.isPlainBubble(): Boolean =
    !isRevoked && !isViewOnce && kind == MessageKind.TEXT && linkPreview == null && body != null && markdown.isPlainText

@Composable
private fun RowFooter(
    message: MessageUiModel,
    revealed: Boolean,
    threadParticipants: ImmutableList<String>,
    formatters: ChatFormatters,
    callbacks: MessageRowCallbacks,
) {
    val align = if (message.isOutgoing) Alignment.End else Alignment.Start
    Column(Modifier.fillMaxWidth(), horizontalAlignment = align) {
        ReactionPills(
            reactions = message.reactions,
            isOutgoing = message.isOutgoing,
            onToggle = { callbacks.onToggleReaction(message, it) },
            onShowReactors = { callbacks.onShowReactors(message) },
            modifier = Modifier.padding(horizontal = 6.dp),
        )
        if (message.threadReplyCount > 0) {
            AetherGlassSurface(
                modifier = Modifier
                    .padding(top = 4.dp, start = 6.dp, end = 6.dp)
                    .aetherTactilePress(enabled = true, spec = ThreadChipTactileSpec, causticColor = AetherTheme.colors.causticGlow)
                    .clickable(role = Role.Button) { callbacks.onOpenThread(message) }
                    .testTag("thread-${message.id}"),
                shape = CircleShape,
                hazeState = null,
                spec = ThreadChipGlassSpec,
                shadowElevation = 3.dp,
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    threadParticipants.forEach { userId ->
                        AetherAvatar(AvatarUiModel(id = userId, displayName = userId), size = 18.dp, contentDescription = null)
                        Spacer(Modifier.width(2.dp))
                    }
                    if (threadParticipants.isNotEmpty()) Spacer(Modifier.width(4.dp))
                    Text(
                        pluralStringResource(R.plurals.chat_thread_replies, message.threadReplyCount, message.threadReplyCount),
                        style = AetherTheme.typography.labelSmall,
                        color = AetherTheme.colors.accent,
                    )
                }
            }
        }
        if (message.isFailed) {
            val label = stringResource(R.string.chat_status_failed)
            Row(
                Modifier
                    .padding(top = 2.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .clickable(role = Role.Button) { callbacks.onRetry(message) }
                    .padding(horizontal = 8.dp, vertical = 4.dp)
                    .semantics(mergeDescendants = true) { contentDescription = label },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    Icons.Rounded.ErrorOutline,
                    contentDescription = null,
                    tint = AetherTheme.colors.error,
                    modifier = Modifier.size(14.dp),
                )
                Spacer(Modifier.width(4.dp))
                Text(label, style = AetherTheme.typography.caption, color = AetherTheme.colors.error)
            }
        }
        AnimatedVisibility(revealed, enter = expandVertically() + fadeIn(), exit = shrinkVertically() + fadeOut()) {
            RevealedDetails(message, formatters)
        }
    }
}

@Composable
private fun RevealedDetails(message: MessageUiModel, formatters: ChatFormatters) {
    val secondary = AetherTheme.colors.inkSecondary
    val parts = buildList {
        add(formatters.dateTime(message.timestampMillis))
        message.tick?.let { add(stringResource(it.labelRes())) }
        if (message.isSilent) add(stringResource(R.string.chat_silent_badge))
        message.expiresAtMillis?.let { at ->
            add(stringResource(R.string.chat_expires_in, ChatFormatters.duration((at - System.currentTimeMillis()).coerceAtLeast(0))))
        }
    }
    Row(Modifier.padding(horizontal = 12.dp, vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        if (message.isStarred) {
            Icon(
                AetherIcons.vector(AetherIcon.Star),
                contentDescription = stringResource(R.string.chat_action_star),
                tint = AetherTheme.colors.accent,
                modifier = Modifier.size(12.dp),
            )
            Spacer(Modifier.width(4.dp))
        }
        Text(
            parts.joinToString(" · "),
            style = AetherTheme.typography.caption,
            color = secondary,
            modifier = Modifier.testTag("revealed-${message.id}"),
        )
    }
}

private fun MessageTickStatus.labelRes(): Int = when (this) {
    MessageTickStatus.Queued -> R.string.chat_status_queued
    MessageTickStatus.Sent -> R.string.chat_status_sent
    MessageTickStatus.Delivered -> R.string.chat_status_delivered
    MessageTickStatus.Read -> R.string.chat_status_read
    MessageTickStatus.Failed -> R.string.chat_status_failed
}

private const val BUBBLE_MAX_WIDTH_FRACTION = 0.8f
private const val POLL_MAX_WIDTH_FRACTION = 0.84f
private const val PULSE_MILLIS = 1600
private const val HIGHLIGHT_ALPHA = 0.28f
private const val SELECTED_ALPHA = 0.12f
