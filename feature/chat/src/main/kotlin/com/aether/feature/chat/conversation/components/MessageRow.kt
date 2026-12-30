package com.aether.feature.chat.conversation.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalLayoutDirection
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.avatar.AetherAvatar
import com.aether.core.designsystem.avatar.AvatarUiModel
import com.aether.core.designsystem.bubble.AetherBubbleSurface
import com.aether.core.designsystem.bubble.AetherMessageBubble
import com.aether.core.designsystem.bubble.AetherReplyQuote
import com.aether.core.designsystem.bubble.BubbleInk
import com.aether.core.designsystem.bubble.ClusterPosition
import com.aether.core.designsystem.bubble.LocalAetherBubbleGeometry
import com.aether.core.designsystem.bubble.MessageBubbleUiModel
import com.aether.core.designsystem.bubble.ReplyQuote
import com.aether.core.designsystem.bubble.bubbleInk
import com.aether.core.designsystem.bubble.maxWidthFraction
import com.aether.core.designsystem.controls.AetherTray
import com.aether.core.designsystem.controls.SelectionBead
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.icon.AetherIcons
import com.aether.core.designsystem.icon.AnimatedMessageTick
import com.aether.core.designsystem.icon.MessageTickStatus
import com.aether.core.designsystem.icon.image
import com.aether.core.designsystem.matter.MatterShape
import com.aether.core.designsystem.matter.PressState
import com.aether.core.designsystem.matter.rememberPress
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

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
    /** The message came in just now and makes an entrance. */
    val lands: Boolean = false,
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
    /** A tap next to the bubble, in window coordinates; returns true when something behind it took the tap. */
    val onTapBeside: (Offset) -> Boolean = { false },
)

/**
 * One message in the timeline. The body gives under the finger; a tap shows the exact time, two taps react, a long
 * press lifts it up and a pull to the side answers it. Jumping here from a quote makes it wobble.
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
    var origin by remember { mutableStateOf(Offset.Zero) }
    val press = rememberPress()
    val pulse = rememberFoundPulse(state.highlighted, press)
    val ink = AetherTheme.colors.ink
    val tapLabel = stringResource(if (state.selecting) R.string.chat_action_select else R.string.chat_exact_time_reveal)
    val menuLabel = stringResource(R.string.chat_send_options)
    val selectedLabel = stringResource(R.string.chat_selected_single)
    Row(
        modifier
            .fillMaxWidth()
            .drawBehind { if (pulse.value > 0f) drawRect(ink.copy(alpha = HIGHLIGHT_ALPHA * pulse.value)) }
            .testTag("message-${message.id}")
            .onGloballyPositioned { origin = it.positionInWindow() }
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
                    onTap = { at ->
                        when {
                            state.selecting -> callbacks.onTap(message)
                            origin + at in bounds || !callbacks.onTapBeside(origin + at) -> revealed = !revealed
                        }
                    },
                    onDoubleTap = if (state.selecting || message.isRevoked) null else ({ callbacks.onDoubleTap(message) }),
                    onLongPress = { callbacks.onLongPress(message, bounds) },
                )
            }
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AnimatedVisibility(state.selecting) { SelectionBead(state.selected, Modifier.padding(end = 10.dp)) }
        Column(Modifier.weight(1f)) {
            SwipeToReply(enabled = !state.selecting && !message.isRevoked, onReply = { callbacks.onSwipeReply(message) }) {
                val measured = Modifier.onGloballyPositioned { bounds = it.boundsInWindow() }
                Bubble(message, state, formatters, callbacks, measured.landing(state.lands, message.isOutgoing, press), press)
            }
            RowFooter(message, revealed, state.threadParticipants, formatters, callbacks)
        }
    }
}

/** Fades from 1 to 0 after the row was found by a jump, and shakes the bubble so the eye catches it. */
@Composable
private fun rememberFoundPulse(highlighted: Boolean, press: PressState): Animatable<Float, AnimationVector1D> {
    val pulse = remember { Animatable(0f) }
    val motion = AetherTheme.motion
    LaunchedEffect(highlighted) {
        if (!highlighted) return@LaunchedEffect
        pulse.snapTo(1f)
        press.knock(Offset.Zero, strength = 1.6f)
        pulse.animateTo(0f, if (motion.reducedMotion) tween(0) else tween(PULSE_MILLIS))
    }
    return pulse
}

/**
 * The entrance of a message that came in just now: it swells out of its own corner, a sent one while rising from the
 * field it was typed in, and wobbles once when it is there.
 */
@Composable
private fun Modifier.landing(lands: Boolean, outgoing: Boolean, press: PressState): Modifier {
    val still = AetherTheme.motion.reducedMotion || AetherTheme.ecoMode
    if (!lands || still) return this
    val growth = remember { Animatable(0f) }
    val corner = if (outgoing == (LocalLayoutDirection.current == LayoutDirection.Ltr)) 1f else 0f
    LaunchedEffect(Unit) {
        launch {
            delay(TOUCHDOWN_MILLIS)
            press.knock(Offset.Zero, strength = 0.7f)
        }
        growth.animateTo(1f, spring(dampingRatio = 0.58f, stiffness = 340f))
    }
    return graphicsLayer {
        val scale = LANDING_SCALE + (1f - LANDING_SCALE) * growth.value
        scaleX = scale
        scaleY = scale
        alpha = (growth.value * 4f).coerceIn(0f, 1f)
        translationY = if (outgoing) (1f - growth.value) * LANDING_RISE.toPx() else 0f
        transformOrigin = TransformOrigin(corner, 1f)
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
        rememberPress(),
    )
}

@Composable
private fun Bubble(
    message: MessageUiModel,
    state: MessageRowState,
    formatters: ChatFormatters,
    callbacks: MessageRowCallbacks,
    modifier: Modifier,
    press: PressState,
) {
    val activePoll = message.poll?.takeIf { !message.isRevoked && !message.isViewOnce && message.kind == MessageKind.POLL }
    if (activePoll != null) {
        PollBubble(message, activePoll, state, formatters, callbacks, modifier)
        return
    }
    val activeVoice = message.attachments.firstOrNull()?.takeIf {
        !message.isRevoked && !message.isViewOnce && message.kind == MessageKind.VOICE_NOTE
    }
    if (activeVoice != null) {
        VoiceNoteBubble(message, activeVoice, state, formatters, callbacks, modifier, press)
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
        press = press,
        onReplyQuoteClick = message.replyTo?.let { quote -> { callbacks.onQuoteClick(quote.messageId) } },
        media = if (needsSlot) {
            { MessageContent(message, callbacks.content, state.showSender) }
        } else {
            null
        },
        words = if (plain) null else message.richWords(),
    )
}

/** A poll is nobody's words: it lies on smoke whoever asked, so that the bars can be in your own matter. */
@Composable
private fun PollBubble(
    message: MessageUiModel,
    poll: PollUi,
    state: MessageRowState,
    formatters: ChatFormatters,
    callbacks: MessageRowCallbacks,
    modifier: Modifier,
) {
    CardSlot(message, state, modifier) {
        AetherTray(Modifier.maxWidthFraction(POLL_MAX_WIDTH_FRACTION).fillMaxWidth(), matter = AetherTheme.matter.theirs) {
            Column(Modifier.fillMaxWidth()) {
                CardHeaderMeta(message, state, callbacks, bubbleInk(isOutgoing = false))
                PollContent(message = message, poll = poll, actions = callbacks.content, modifier = Modifier.fillMaxWidth())
                CardTimestampFooter(message, formatters, bubbleInk(isOutgoing = false))
            }
        }
    }
}

@Composable
private fun VoiceNoteBubble(
    message: MessageUiModel,
    attachment: AttachmentUi,
    state: MessageRowState,
    formatters: ChatFormatters,
    callbacks: MessageRowCallbacks,
    modifier: Modifier,
    press: PressState,
) {
    val ink = bubbleInk(message.isOutgoing)
    CardSlot(message, state, modifier) {
        AetherBubbleSurface(
            position = state.position,
            isOutgoing = message.isOutgoing,
            press = press,
            modifier = Modifier.maxWidthFraction(BUBBLE_MAX_WIDTH_FRACTION).fillMaxWidth(),
        ) {
            Column(Modifier.fillMaxWidth()) {
                CardHeaderMeta(message, state, callbacks, ink)
                VoiceNoteContent(message = message, attachment = attachment, actions = callbacks.content)
                CardTimestampFooter(message, formatters, ink)
            }
        }
    }
}

/** Puts a card on the side of its sender, with the same distance to its neighbours as any bubble. */
@Composable
private fun CardSlot(message: MessageUiModel, state: MessageRowState, modifier: Modifier, content: @Composable () -> Unit) {
    Box(
        modifier = modifier.fillMaxWidth().padding(top = LocalAetherBubbleGeometry.current.spacingAbove(state.position)),
        contentAlignment = if (message.isOutgoing) Alignment.CenterEnd else Alignment.CenterStart,
    ) { content() }
}

@Composable
private fun CardHeaderMeta(message: MessageUiModel, state: MessageRowState, callbacks: MessageRowCallbacks, ink: BubbleInk) {
    message.replyTo?.let { reply ->
        AetherReplyQuote(
            author = callbacks.replyAuthor(reply),
            snippet = reply.snippet.ifEmpty { replySnippetFallback(reply) },
            ink = ink,
            onClick = { callbacks.onQuoteClick(reply.messageId) },
            modifier = Modifier.fillMaxWidth().padding(start = 7.dp, end = 7.dp, top = 7.dp),
        )
    }
    if (state.showSender && !message.isOutgoing && message.senderName != null) {
        Text(
            message.senderName,
            style = AetherTheme.typography.labelSmall,
            color = ink.primary,
            modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 10.dp),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
    if (message.isForwarded) {
        ForwardedMark(message, ink.secondary, Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp))
    }
}

@Composable
internal fun ForwardedMark(message: MessageUiModel, color: Color, modifier: Modifier = Modifier) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
        Icon(AetherIcon.Forward.image, contentDescription = null, tint = color, modifier = Modifier.size(13.dp))
        Text(
            stringResource(if (message.isFrequentlyForwarded) R.string.chat_forwarded_many else R.string.chat_forwarded),
            style = AetherTheme.typography.caption,
            color = color,
        )
    }
}

@Composable
private fun CardTimestampFooter(message: MessageUiModel, formatters: ChatFormatters, ink: BubbleInk) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 9.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.End),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (message.isEdited && !message.isRevoked) {
            Text(stringResource(R.string.chat_edited), style = AetherTheme.typography.timestamp, color = ink.secondary)
        }
        Text(formatters.time(message.timestampMillis), style = AetherTheme.typography.timestamp, color = ink.secondary)
        if (message.isOutgoing && message.tick != null) {
            val tint = when (message.tick) {
                MessageTickStatus.Read -> ink.primary
                MessageTickStatus.Failed -> AetherTheme.colors.error
                else -> ink.secondary
            }
            AnimatedMessageTick(message.tick, tint = tint)
        }
    }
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
            modifier = Modifier.padding(horizontal = 26.dp),
        )
        if (message.threadReplyCount > 0) {
            ThreadLink(message, threadParticipants) { callbacks.onOpenThread(message) }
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
                    AetherIcon.Alert.image,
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

/** The people who answered in the thread, and how often. */
@Composable
private fun ThreadLink(message: MessageUiModel, participants: ImmutableList<String>, onClick: () -> Unit) {
    AetherTray(
        onClick = onClick,
        shape = MatterShape.Capsule,
        matter = AetherTheme.matter.control,
        modifier = Modifier.padding(top = 5.dp, start = 10.dp, end = 10.dp).testTag("thread-${message.id}"),
    ) {
        Row(
            modifier = Modifier.padding(start = 10.dp, end = 15.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            participants.forEach { userId ->
                AetherAvatar(AvatarUiModel(id = userId, displayName = userId), size = 22.dp, contentDescription = null)
            }
            Text(
                pluralStringResource(R.plurals.chat_thread_replies, message.threadReplyCount, message.threadReplyCount),
                style = AetherTheme.typography.labelSmall,
                color = AetherTheme.colors.onControl,
                modifier = Modifier.padding(start = 5.dp),
            )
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
                tint = AetherTheme.colors.ink,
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
private const val LANDING_SCALE = 0.45f
private const val TOUCHDOWN_MILLIS = 130L
private val LANDING_RISE = 44.dp
private const val HIGHLIGHT_ALPHA = 0.12f
