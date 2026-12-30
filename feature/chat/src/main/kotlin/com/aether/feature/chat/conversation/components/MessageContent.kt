package com.aether.feature.chat.conversation.components

import android.net.Uri
import android.text.format.Formatter
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import com.aether.core.designsystem.audio.AetherAudioScrubber
import com.aether.core.designsystem.audio.PlaybackSpeed
import com.aether.core.designsystem.bubble.BubbleInk
import com.aether.core.designsystem.bubble.bubbleInk
import com.aether.core.designsystem.bubble.bubbleInset
import com.aether.core.designsystem.bubble.lastLineWidth
import com.aether.core.designsystem.controls.SelectionBead
import com.aether.core.designsystem.haptics.HapticEvent
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.icon.image
import com.aether.core.designsystem.matter.Dent
import com.aether.core.designsystem.matter.Give
import com.aether.core.designsystem.matter.Matter
import com.aether.core.designsystem.matter.MatterShape
import com.aether.core.designsystem.matter.StudioLight
import com.aether.core.designsystem.matter.drawMatter
import com.aether.core.designsystem.matter.matter
import com.aether.core.designsystem.matter.rememberFragileBubble
import com.aether.core.designsystem.matter.rememberPress
import com.aether.core.designsystem.matter.rememberStudioLight
import com.aether.core.designsystem.matter.soapBubble
import com.aether.core.designsystem.matter.squish
import com.aether.core.designsystem.placeholder.ThumbHashImage
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.media.album.AlbumItem
import com.aether.core.media.album.AlbumMosaic
import com.aether.core.media.circle.VideoCirclePlayer
import com.aether.core.media.document.DocumentBubble
import com.aether.core.media.document.DocumentBubbleModel
import com.aether.core.media.document.DocumentInfo
import com.aether.core.media.document.DocumentKind
import com.aether.core.media.document.DocumentTransfer
import com.aether.core.media.sticker.StickerImage
import com.aether.feature.chat.R
import com.aether.feature.chat.markdown.MarkdownColors
import com.aether.feature.chat.markdown.MarkdownText
import com.aether.feature.chat.media.ChatMediaHost
import com.aether.feature.chat.media.LocalChatMediaHost
import com.aether.feature.chat.media.TranscriptionStatus
import com.aether.feature.chat.media.stickerFormatOf
import com.aether.feature.chat.model.AttachmentUi
import com.aether.feature.chat.model.ChecklistItemUi
import com.aether.feature.chat.model.ChecklistUi
import com.aether.feature.chat.model.ContactUi
import com.aether.feature.chat.model.EventUi
import com.aether.feature.chat.model.LocationUi
import com.aether.feature.chat.model.MessageKind
import com.aether.feature.chat.model.MessageUiModel
import com.aether.feature.chat.model.PollOptionUi
import com.aether.feature.chat.model.PollUi
import com.aether.feature.chat.ui.ChatFormatters
import java.io.File
import java.util.Locale
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.launch

private val MediaShape = RoundedCornerShape(19.dp)

@Composable
fun markdownColors(isOutgoing: Boolean): MarkdownColors {
    val ink = bubbleInk(isOutgoing).primary
    return remember(ink) { MarkdownColors(
        ink = ink,
        accent = ink,
        codeBackground = ink.copy(alpha = 0.10f),
        quoteBar = ink.copy(alpha = 0.55f),
    ) }
}

/** Callbacks of interactive bubble content (polls, checklists, media, links). */
class MessageContentActions(
    val onVote: (MessageUiModel, Set<Int>) -> Unit,
    val onClosePoll: (MessageUiModel) -> Unit,
    val onShowVoters: (MessageUiModel) -> Unit,
    val onChecklistToggle: (MessageUiModel, String, Boolean) -> Unit,
    val onChecklistAdd: (MessageUiModel, String) -> Unit,
    val onChecklistRemove: (MessageUiModel, String) -> Unit,
    val onOpenMedia: (MessageUiModel, Int) -> Unit,
    val onOpenViewOnce: (MessageUiModel) -> Unit,
    val onOpenLocation: (LocationUi) -> Unit,
    val onOpenContact: (ContactUi) -> Unit,
    val onOpenLink: (String) -> Unit,
    val onPlayVoice: (MessageUiModel) -> Unit,
    val onOpenEvent: (MessageUiModel) -> Unit = {},
)

/**
 * Rich content placed in the bubble's media slot. Plain text bodies are rendered by `AetherMessageBubble` itself
 * (inline timestamp); everything else — markdown, media, polls, checklists, cards, tombstones — renders here.
 */
@Composable
fun MessageContent(message: MessageUiModel, actions: MessageContentActions, showSender: Boolean) {
    val ink = bubbleInk(message.isOutgoing)
    Column(Modifier.widthIn(min = 64.dp)) {
        if (showSender && !message.isOutgoing && message.senderName != null) {
            Text(
                message.senderName,
                style = AetherTheme.typography.labelSmall,
                color = ink.primary,
                modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 9.dp),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (message.isForwarded && !message.isRevoked) {
            ForwardedMark(message, ink.secondary, Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp))
        }
        when {
            message.isRevoked -> Unit
            message.isViewOnce -> ViewOnceCard(message, actions)
            else -> KindContent(message, actions, ink)
        }
    }
}

/** What the message says, for bubbles whose words are more than plain text; `null` when it says nothing. */
internal fun MessageUiModel.richWords(): (@Composable ((Int) -> Unit) -> Unit)? = when {
    isRevoked -> { onLastLine -> RevokedTombstone(this, bubbleInk(isOutgoing).secondary, onLastLine) }
    isViewOnce || body == null || kind == MessageKind.POLL || kind == MessageKind.CHECKLIST -> null
    else -> { onLastLine -> MarkdownText(markdown, markdownColors(isOutgoing), onLastLine = onLastLine) }
}

@Composable
private fun KindContent(message: MessageUiModel, actions: MessageContentActions, ink: BubbleInk) {
    when (message.kind) {
        MessageKind.TEXT -> message.linkPreview?.let { LinkPreviewCard(message, actions, ink) }
        MessageKind.IMAGE, MessageKind.VIDEO, MessageKind.GIF -> message.attachments.firstOrNull()?.let { VisualMedia(
            message,
            it,
            actions,
        ) }
        MessageKind.ALBUM -> AlbumContent(message, actions)
        MessageKind.VOICE_NOTE -> message.attachments.firstOrNull()?.let { VoiceNoteContent(message, it, actions) }
        MessageKind.VIDEO_CIRCLE -> message.attachments.firstOrNull()?.let { VideoCircle(message, it, actions) }
        MessageKind.DOCUMENT -> message.attachments.firstOrNull()?.let { DocumentContent(message, it, actions) }
        MessageKind.STICKER -> message.attachments.firstOrNull()?.let { Sticker(it) }
        MessageKind.LOCATION -> message.location?.let { LocationCard(message.id, it, actions, ink) }
        MessageKind.CONTACT -> message.contact?.let { ContactCard(it, actions, ink) }
        MessageKind.EVENT -> message.event?.let { EventCard(message, it, actions, ink) }
        MessageKind.POLL -> message.poll?.let { PollContent(message, it, actions) }
        MessageKind.CHECKLIST -> message.checklist?.let { ChecklistContent(message, it, actions, ink) }
        MessageKind.SYSTEM, MessageKind.CALL_EVENT -> Unit
        MessageKind.UNSUPPORTED -> Text(
            stringResource(R.string.chat_unsupported),
            style = AetherTheme.typography.bodySmall,
            color = ink.secondary,
            modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 9.dp),
        )
    }
}

@Composable
private fun RevokedTombstone(message: MessageUiModel, color: Color, onLastLine: (Int) -> Unit) {
    val icon = with(LocalDensity.current) { 22.dp.roundToPx() }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Icon(AetherIcon.Block.image, contentDescription = null, tint = color, modifier = Modifier.size(16.dp))
        Text(
            stringResource(
                when {
                    message.isRevokedByAdmin -> R.string.chat_revoked_admin
                    message.isOutgoing -> R.string.chat_revoked_own
                    else -> R.string.chat_revoked_other
                },
            ),
            style = AetherTheme.typography.body,
            color = color,
            onTextLayout = { onLastLine(icon + it.lastLineWidth()) },
        )
    }
}

/** Something that can be seen once lives in a soap bubble. Opening it bursts the bubble, and that was it. */
@Composable
private fun ViewOnceCard(message: MessageUiModel, actions: MessageContentActions) {
    val ink = bubbleInk(message.isOutgoing)
    val consumed = message.viewOnceConsumed || message.isOutgoing
    val bubble = rememberFragileBubble()
    val press = rememberPress()
    val scope = rememberCoroutineScope()
    val label = stringResource(
        when (message.kind) {
            MessageKind.IMAGE, MessageKind.ALBUM, MessageKind.GIF -> R.string.chat_view_once_photo
            MessageKind.VIDEO, MessageKind.VIDEO_CIRCLE -> R.string.chat_view_once_video
            MessageKind.VOICE_NOTE -> R.string.chat_view_once_voice
            else -> R.string.chat_view_once_text
        },
    )
    Row(
        Modifier
            .squish(press, enabled = !consumed, give = Give.Stiff)
            .clickable(remember { MutableInteractionSource() }, indication = null, enabled = !consumed, role = Role.Button) {
                scope.launch {
                    bubble.burst()
                    actions.onOpenViewOnce(message)
                    bubble.mend()
                }
            }
            .padding(start = 10.dp, end = 20.dp, top = 10.dp)
            .testTag("viewOnce-${message.id}"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(Modifier.size(58.dp), contentAlignment = Alignment.Center) {
            val film = if (consumed) {
                Modifier.bubbleInset(ink, MatterShape.Capsule)
            } else {
                Modifier.soapBubble(flowing = true, seed = 5.1f, press = press, motion = bubble)
            }
            Spacer(Modifier.matchParentSize().then(film))
            Icon(
                if (consumed) AetherIcon.Eye.image else AetherIcon.Lock.image,
                contentDescription = null,
                tint = ink.primary,
                modifier = Modifier.size(22.dp),
            )
        }
        Column {
            Text(label, style = AetherTheme.typography.bodyEmphasis, color = ink.primary)
            Text(
                stringResource(if (consumed) R.string.chat_view_once_opened else R.string.chat_view_once_tap),
                style = AetherTheme.typography.caption,
                color = ink.secondary,
            )
        }
    }
}

@Composable
private fun VisualMedia(message: MessageUiModel, attachment: AttachmentUi, actions: MessageContentActions) {
    val host = LocalChatMediaHost.current
    val ratio = attachment.aspectRatio.coerceIn(MIN_RATIO, MAX_RATIO)
    val description = stringResource(
        when (message.kind) {
            MessageKind.VIDEO -> R.string.chat_video
            MessageKind.GIF -> R.string.chat_gif
            else -> R.string.chat_photo
        },
    )
    Box(
        Modifier
            .padding(5.dp)
            .widthIn(max = 290.dp)
            .fillMaxWidth()
            .aspectRatio(ratio)
            .clip(MediaShape)
            .clickable {
                when {
                    attachment.expired -> Unit
                    attachment.localPath == null -> host?.download(attachment.id)
                    else -> actions.onOpenMedia(message, 0)
                }
            }
            .semantics { contentDescription = description },
    ) {
        attachment.thumbHash?.let { ThumbHashImage(it, Modifier.fillMaxSize()) }
        attachment.localPath?.let { path ->
            AsyncImage(model = File(path), contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
        }
        if (message.kind == MessageKind.VIDEO) {
            Box(
                Modifier.align(Alignment.Center).size(58.dp).soapBubble(filled = true, hero = false, seed = 1.4f),
                contentAlignment = Alignment.Center,
            ) {
                Icon(AetherIcon.Play.image, contentDescription = null, tint = Color.White, modifier = Modifier.size(26.dp))
            }
        }
        if (attachment.localPath == null || attachment.progress != null) {
            TransferBadge(attachment, Modifier.align(Alignment.BottomStart).padding(8.dp))
        }
    }
}

@Composable
private fun TransferBadge(attachment: AttachmentUi, modifier: Modifier) {
    val label = when {
        attachment.expired -> stringResource(R.string.chat_media_expired)
        else -> attachment.progress?.let { "${(it * PERCENT).toInt()}%" } ?: stringResource(R.string.chat_media_waiting)
    }
    Text(
        label,
        style = AetherTheme.typography.labelSmall,
        color = AetherTheme.colors.onControl,
        modifier = modifier.matter(AetherTheme.matter.control, MatterShape.Capsule).padding(horizontal = 13.dp, vertical = 5.dp),
    )
}

@Composable
private fun AlbumContent(message: MessageUiModel, actions: MessageContentActions) {
    val host = LocalChatMediaHost.current ?: run {
        message.attachments.firstOrNull()?.let { VisualMedia(message, it, actions) }
        return
    }
    val items = remember(message.attachments) {
        message.attachments.map { a ->
            AlbumItem(
                key = a.id,
                aspectRatio = a.aspectRatio,
                isVideo = a.mimeType.startsWith("video"),
                localUri = a.localPath?.let { Uri.fromFile(File(it)) },
                thumbHash = a.thumbHash,
                durationMs = a.durationMs,
                progress = a.progress,
            )
        }.toImmutableList()
    }
    Box(
        modifier = Modifier
            .padding(5.dp)
            .widthIn(max = 300.dp)
            .clip(MediaShape),
    ) {
        AlbumMosaic(
            items = items,
            thumbnails = host.thumbnails,
            onOpen = { actions.onOpenMedia(message, it) },
        )
    }
}

/** The player of a voice note and, once it was asked for, what is said in it. */
@Composable
internal fun VoiceNoteContent(message: MessageUiModel, attachment: AttachmentUi, actions: MessageContentActions) {
    val host = LocalChatMediaHost.current
    val playback = host?.voiceState?.collectAsState()?.value
    val isCurrent = playback?.isCurrent(message.id) == true
    var showTranscript by rememberSaveable(message.id) { mutableStateOf(false) }
    val ink = bubbleInk(message.isOutgoing)
    Column(Modifier.widthIn(min = 232.dp)) {
        AetherAudioScrubber(
            samples = attachment.waveform,
            progress = if (isCurrent) playback?.progress ?: 0f else 0f,
            isPlaying = isCurrent && playback?.isPlaying == true,
            speed = playback?.speed ?: PlaybackSpeed.Normal,
            durationLabel = ChatFormatters.duration(if (isCurrent) playback?.positionMs ?: 0 else attachment.durationMs),
            onPlayPause = { if (isCurrent) host?.togglePlayPause() else actions.onPlayVoice(message) },
            onSeek = { fraction -> if (isCurrent) host?.seekVoice(fraction) },
            onSpeedChange = { host?.setSpeed(it) },
            isOutgoing = message.isOutgoing,
        )
        if (attachment.transcription == null && attachment.localPath != null && host?.transcriptions != null) {
            TranscribeAction(attachment.id, host, ink) { showTranscript = true }
        }
        attachment.transcription?.let { transcript ->
            InsetAction(
                stringResource(if (showTranscript) R.string.chat_transcript_hide else R.string.chat_transcript_show),
                ink,
                Modifier.padding(horizontal = 9.dp),
            ) { showTranscript = !showTranscript }
            if (showTranscript) {
                Text(
                    transcript,
                    style = AetherTheme.typography.bodySmall,
                    color = ink.primary,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                )
            }
        }
    }
}

/** A few words to press inside a message. Without [onClick] they only report. */
@Composable
internal fun InsetAction(label: String, ink: BubbleInk, modifier: Modifier = Modifier, onClick: (() -> Unit)?) {
    val touch = if (onClick == null) {
        Modifier
    } else {
        Modifier.squish().bubbleInset(ink, MatterShape.Capsule).clickable(role = Role.Button, onClick = onClick)
    }
    Text(
        label,
        style = AetherTheme.typography.labelSmall,
        color = if (onClick == null) ink.secondary else ink.primary,
        modifier = modifier.then(touch).padding(horizontal = 13.dp, vertical = 7.dp),
    )
}

/** "Transcribe" under a voice note, then the model download prompt / progress / outcome while it runs. */
@Composable
private fun TranscribeAction(attachmentId: String, host: ChatMediaHost, ink: BubbleInk, onStarted: () -> Unit) {
    val status = host.transcriptions?.collectAsState()?.value?.get(attachmentId)
    val context = LocalContext.current
    val label = when (status) {
        null -> stringResource(R.string.chat_transcribe)
        is TranscriptionStatus.NeedsModel ->
            stringResource(R.string.chat_transcribe_download, Formatter.formatShortFileSize(context, status.bytes))
        is TranscriptionStatus.Downloading -> stringResource(R.string.chat_transcribe_downloading, (status.fraction * PERCENT).toInt())
        TranscriptionStatus.Working -> stringResource(R.string.chat_transcribing)
        TranscriptionStatus.NoSpeech -> stringResource(R.string.chat_transcribe_no_speech)
        TranscriptionStatus.Failed -> stringResource(R.string.chat_transcribe_failed)
        TranscriptionStatus.Unsupported -> stringResource(R.string.chat_transcribe_unsupported)
    }
    val action: (() -> Unit)? = when (status) {
        null, TranscriptionStatus.Failed -> ({ host.transcribe(attachmentId, allowDownload = false) })
        is TranscriptionStatus.NeedsModel -> ({ host.transcribe(attachmentId, allowDownload = true) })
        else -> null
    }
    val start = action?.let { run ->
        {
            onStarted()
            run()
        }
    }
    InsetAction(label, ink, Modifier.padding(horizontal = 9.dp).testTag("transcribe-$attachmentId"), start)
}

@Composable
private fun VideoCircle(message: MessageUiModel, attachment: AttachmentUi, actions: MessageContentActions) {
    val host = LocalChatMediaHost.current
    val description = stringResource(R.string.chat_video_message)
    Box(
        Modifier
            .padding(5.dp)
            .size(CIRCLE_SIZE)
            .soapBubble(filled = true, flowing = true, seed = 3.3f)
            .clip(CircleShape)
            .semantics { contentDescription = description },
    ) {
        if (host != null && (attachment.localPath != null || attachment.isUploaded)) {
            VideoCirclePlayer(
                uri = host.uriOf(attachment.id, attachment.localPath),
                durationMs = attachment.durationMs,
                dataSourceFactory = host.dataSourceFactory,
                size = CIRCLE_SIZE,
            )
        } else {
            attachment.thumbHash?.let { ThumbHashImage(it, Modifier.fillMaxSize()) }
            Box(
                Modifier.fillMaxSize().clickable(role = Role.Button) { actions.onOpenMedia(message, 0) },
                contentAlignment = Alignment.Center,
            ) {
                Icon(AetherIcon.Play.image, contentDescription = description, tint = Color.White)
            }
        }
    }
}

@Composable
private fun DocumentContent(message: MessageUiModel, attachment: AttachmentUi, actions: MessageContentActions) {
    if (attachment.mimeType == com.aether.core.media.voice.LowRateVoice.MIME) {
        com.aether.feature.chat.conversation.NoteDocument(attachment)
        return
    }
    val name = attachment.fileName ?: stringResource(R.string.chat_document)
    val model = remember(attachment) {
        DocumentBubbleModel(
            info = DocumentInfo(
                fileName = name,
                mimeType = attachment.mimeType,
                sizeBytes = attachment.sizeBytes,
                kind = DocumentKind.classify(name, attachment.mimeType),
                pageCount = attachment.pageCount,
                durationMs = attachment.durationMs.takeIf { it > 0 },
            ),
            transfer = when {
                attachment.progress != null && message.isOutgoing -> DocumentTransfer.UPLOADING
                attachment.progress != null -> DocumentTransfer.DOWNLOADING
                attachment.localPath != null -> DocumentTransfer.READY
                else -> DocumentTransfer.NOT_DOWNLOADED
            },
            progress = attachment.progress ?: 0f,
        )
    }
    DocumentBubble(model, onClick = { actions.onOpenMedia(message, 0) }, modifier = Modifier.padding(4.dp).widthIn(max = 280.dp))
}

@Composable
private fun Sticker(attachment: AttachmentUi) {
    val description = stringResource(R.string.chat_sticker)
    Box(Modifier.padding(4.dp).size(STICKER_SIZE).semantics { contentDescription = description }) {
        attachment.thumbHash?.let { ThumbHashImage(it, Modifier.fillMaxSize()) }
        val images = LocalChatMediaHost.current?.stickerImages
        attachment.localPath?.let { path ->
            if (images != null) {
                StickerImage(File(path), stickerFormatOf(path, attachment.mimeType), images, Modifier.fillMaxSize())
            } else {
                AsyncImage(model = File(path), contentDescription = null, modifier = Modifier.fillMaxSize())
            }
        }
    }
}

@Composable
private fun LocationCard(messageId: String, location: LocationUi, actions: MessageContentActions, ink: BubbleInk) {
    val host = LocalChatMediaHost.current
    if (location.previewPath == null && !location.isLive) LaunchedEffect(messageId) { host?.renderLocationPreview(messageId) }
    InsetCard(
        icon = AetherIcon.Location,
        title = location.label ?: stringResource(R.string.chat_location),
        details = persistentListOf(location.address ?: "%.5f, %.5f".format(Locale.ROOT, location.latitude, location.longitude)),
        action = stringResource(R.string.chat_open_in_maps),
        ink = ink,
        onClick = { actions.onOpenLocation(location) },
        above = location.previewPath?.let { path ->
            {
                AsyncImage(
                    model = File(path),
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxWidth().aspectRatio(LOCATION_PREVIEW_RATIO).testTag("location-preview-$messageId"),
                )
            }
        },
    )
}

@Composable
private fun ContactCard(contact: ContactUi, actions: MessageContentActions, ink: BubbleInk) {
    InsetCard(
        icon = AetherIcon.Person,
        title = contact.displayName,
        details = listOfNotNull(contact.phoneNumbers.firstOrNull()).toImmutableList(),
        action = stringResource(if (contact.aetherUserId != null) R.string.chat_contact_message else R.string.chat_contact_add),
        ink = ink,
        onClick = { actions.onOpenContact(contact) },
    )
}

/** A calendar invite: title, time and place; tapping opens the answer and "add to calendar". */
@Composable
private fun EventCard(message: MessageUiModel, event: EventUi, actions: MessageContentActions, ink: BubbleInk) {
    InsetCard(
        icon = AetherIcon.Calendar,
        title = event.title,
        details = listOfNotNull(event.whenText, event.location).toImmutableList(),
        action = stringResource(R.string.chat_event_open),
        ink = ink,
        onClick = { actions.onOpenEvent(message) },
        modifier = Modifier.testTag("event-card"),
    )
}

/** A thing that was sent along, lying in a dent of the message. */
@Composable
private fun InsetCard(
    icon: AetherIcon,
    title: String,
    details: ImmutableList<String>,
    action: String,
    ink: BubbleInk,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    above: (@Composable () -> Unit)? = null,
) {
    Column(
        modifier
            .padding(start = 7.dp, end = 7.dp, top = 7.dp)
            .squish()
            .bubbleInset(ink, InsetCardShape)
            .clickable(role = Role.Button, onClick = onClick)
            .widthIn(min = 216.dp, max = 288.dp),
    ) {
        above?.invoke()
        Row(Modifier.padding(13.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(13.dp)) {
            Icon(icon.image, contentDescription = null, tint = ink.primary, modifier = Modifier.size(28.dp))
            Column {
                Text(title, style = AetherTheme.typography.bodyEmphasis, color = ink.primary)
                details.forEach { Text(it, style = AetherTheme.typography.caption, color = ink.secondary) }
                Text(action, style = AetherTheme.typography.labelSmall, color = ink.primary, modifier = Modifier.padding(top = 4.dp))
            }
        }
    }
}

@Composable
private fun LinkPreviewCard(message: MessageUiModel, actions: MessageContentActions, ink: BubbleInk) {
    val preview = message.linkPreview ?: return
    Row(
        Modifier
            .padding(start = 7.dp, end = 7.dp, top = 7.dp)
            .squish()
            .bubbleInset(ink, InsetCardShape)
            .clickable(role = Role.Button) { actions.onOpenLink(preview.url) }
            .padding(13.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(Modifier.weight(1f, fill = false)) {
            preview.siteName?.let { Text(it, style = AetherTheme.typography.labelSmall, color = ink.secondary) }
            preview.title?.let {
                Text(it, style = AetherTheme.typography.bodyEmphasis, color = ink.primary, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            preview.description?.let {
                Text(it, style = AetherTheme.typography.caption, color = ink.secondary, maxLines = 3, overflow = TextOverflow.Ellipsis)
            }
        }
        preview.thumbHash?.let { ThumbHashImage(it, Modifier.size(54.dp).clip(RoundedCornerShape(12.dp))) }
    }
}

/** What fills a poll bar: your own matter, or a verdict once a quiz is over. */
@Composable
private fun pollFill(poll: PollUi, option: PollOptionUi): Matter {
    val matter = AetherTheme.matter
    return when {
        !poll.showResults || !poll.isQuiz -> matter.mine
        option.isCorrect -> matter.accept
        option.selectedBySelf -> matter.danger
        else -> matter.control
    }
}

/** The question and one groove per answer; a pillow fills each groove as far as people chose it. */
@Composable
internal fun PollContent(
    message: MessageUiModel,
    poll: PollUi,
    actions: MessageContentActions,
    modifier: Modifier = Modifier,
) {
    val ink = bubbleInk(isOutgoing = false)
    var pending by remember(poll.pollId, poll.hasVoted) { mutableStateOf(emptySet<Int>()) }
    val canVote = !poll.closed && (!poll.hasVoted || !poll.isQuiz)
    Column(modifier.widthIn(min = 248.dp, max = 340.dp).padding(horizontal = 16.dp, vertical = 14.dp)) {
        Text(poll.question, style = AetherTheme.typography.titleSmall, color = ink.primary)
        val tags = buildList {
            if (poll.isQuiz) add(stringResource(R.string.chat_poll_quiz_label))
            if (poll.anonymous) add(stringResource(R.string.chat_poll_anonymous_label))
            if (poll.multipleChoice) add(stringResource(R.string.chat_poll_multi_label))
            if (poll.closed) add(stringResource(R.string.chat_poll_closed))
        }
        if (tags.isNotEmpty()) {
            Text(tags.joinToString(" · "), style = AetherTheme.typography.caption, color = ink.secondary)
        }
        Spacer(Modifier.height(10.dp))
        poll.options.forEach { option ->
            val selected = option.selectedBySelf || option.index in pending
            PollOptionRow(
                poll = poll,
                option = option,
                selected = selected,
                canVote = canVote,
                onClick = {
                    if (poll.multipleChoice) {
                        pending = if (option.index in pending) pending - option.index else pending + option.index
                    } else {
                        actions.onVote(message, setOf(option.index))
                    }
                },
            )
        }
        if (poll.showResults && poll.isQuiz) {
            poll.explanation?.let {
                Text(
                    it,
                    style = AetherTheme.typography.caption,
                    color = ink.secondary,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
        }
        PollFooterRow(
            message = message,
            poll = poll,
            hasPendingSelection = pending.isNotEmpty(),
            actions = actions,
            onSubmitPending = {
                actions.onVote(message, pending)
                pending = emptySet()
            },
        )
    }
}

@Composable
private fun PollOptionRow(
    poll: PollUi,
    option: PollOptionUi,
    selected: Boolean,
    canVote: Boolean,
    onClick: () -> Unit,
) {
    val ink = bubbleInk(isOutgoing = false)
    val press = rememberPress()
    val light = rememberStudioLight()
    val fill = pollFill(poll, option)
    val fraction by animateFloatAsState(
        targetValue = if (poll.showResults) option.fraction else 0f,
        animationSpec = AetherTheme.motion.orbBloom(),
        label = "pollOptionFill",
    )
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp)
            .heightIn(min = 50.dp)
            .squish(press, enabled = canVote, give = Give.Firm, haptic = HapticEvent.Detent)
            .matter(AetherTheme.matter.well, PollShape)
            .drawBehind { pollBar(fraction, fill, light, press) }
            .clickable(enabled = canVote, interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onClick)
            .testTag("pollOption-${option.index}")
            .padding(horizontal = 14.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (selected || !poll.showResults) SelectionBead(selected, Modifier.size(24.dp))
        PollLabel(option.text, selected, fraction, fill, Modifier.weight(1f))
        if (poll.showResults) {
            Text("${(option.fraction * PERCENT).toInt()}%", style = AetherTheme.typography.labelSmall, color = ink.primary)
        }
    }
}

/** Draws the pillow that shows how many chose this answer. It never gets thinner than a bead. */
private fun DrawScope.pollBar(fraction: Float, fill: Matter, light: StudioLight, press: Dent) {
    if (fraction <= MIN_POLL_BAR_FRACTION) return
    val inset = 3.dp.toPx()
    val height = size.height - inset * 2f
    val width = ((size.width - inset * 2f) * fraction.coerceIn(0f, 1f)).coerceAtLeast(height)
    val left = if (layoutDirection == LayoutDirection.Rtl) size.width - inset - width else inset
    drawMatter(fill, PollShape, light, Offset(left, inset), Size(width, height), press)
}

/** The answer changes ink exactly where the pillow under it ends. */
@Composable
private fun PollLabel(text: String, selected: Boolean, fraction: Float, fill: Matter, modifier: Modifier) {
    val colors = AetherTheme.colors
    val ink = bubbleInk(isOutgoing = false).primary
    val onFill = if (fill == AetherTheme.matter.mine) colors.onOutgoingBubble else colors.onSignal
    val style = if (selected) AetherTheme.typography.bodyEmphasis else AetherTheme.typography.body
    var start by remember { mutableFloatStateOf(0f) }
    var groove by remember { mutableFloatStateOf(0f) }
    var laidOut by remember { mutableStateOf<TextLayoutResult?>(null) }
    Text(
        text = text,
        style = style,
        color = ink,
        onTextLayout = { laidOut = it },
        modifier = modifier
            .onGloballyPositioned { me ->
                start = me.positionInParent().x
                groove = me.parentLayoutCoordinates?.size?.width?.toFloat() ?: 0f
            }
            .drawWithContent {
                val words = laidOut
                if (words == null || fraction <= MIN_POLL_BAR_FRACTION || groove <= 0f) {
                    drawContent()
                    return@drawWithContent
                }
                val covered = groove * fraction
                val from = if (layoutDirection == LayoutDirection.Rtl) groove - covered - start else -start
                clipRect(left = from, right = from + covered, clipOp = ClipOp.Difference) { this@drawWithContent.drawContent() }
                clipRect(left = from, right = from + covered) { drawText(words, onFill) }
            },
    )
}

@Composable
private fun PollFooterRow(
    message: MessageUiModel,
    poll: PollUi,
    hasPendingSelection: Boolean,
    actions: MessageContentActions,
    onSubmitPending: () -> Unit,
) {
    val ink = bubbleInk(isOutgoing = false)
    Row(
        Modifier.fillMaxWidth().padding(top = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            pluralStringResource(R.plurals.chat_poll_votes, poll.totalVoters, poll.totalVoters),
            style = AetherTheme.typography.caption,
            color = ink.secondary,
            modifier = Modifier.weight(1f),
        )
        when {
            poll.multipleChoice && hasPendingSelection && !poll.closed ->
                PollButton(stringResource(R.string.chat_poll_vote), onSubmitPending)
            poll.hasVoted && !poll.isQuiz && !poll.closed ->
                PollButton(stringResource(R.string.chat_poll_retract)) { actions.onVote(message, emptySet()) }
            else -> Unit
        }
        if (!poll.anonymous && poll.totalVoters > 0) {
            PollButton(stringResource(R.string.chat_poll_view_votes)) { actions.onShowVoters(message) }
        }
        if (poll.isOwn && !poll.closed) {
            PollButton(stringResource(R.string.chat_poll_close)) { actions.onClosePoll(message) }
        }
    }
}

@Composable
private fun PollButton(label: String, onClick: () -> Unit) = InsetAction(label, bubbleInk(isOutgoing = false), onClick = onClick)

/** A list everyone in the chat can tick off, add to and shorten; it works offline and merges later. */
@Composable
private fun ChecklistContent(message: MessageUiModel, checklist: ChecklistUi, actions: MessageContentActions, ink: BubbleInk) {
    Column(Modifier.padding(start = 16.dp, end = 10.dp, top = 12.dp).widthIn(min = 248.dp, max = 310.dp)) {
        Text(checklist.title, style = AetherTheme.typography.titleSmall, color = ink.primary)
        Text(
            pluralStringResource(R.plurals.chat_checklist_progress, checklist.items.size, checklist.done, checklist.items.size),
            style = AetherTheme.typography.caption,
            color = ink.secondary,
            modifier = Modifier.padding(bottom = 8.dp),
        )
        checklist.items.forEach { item -> ChecklistRow(message, item, actions, ink) }
        ChecklistDraft(message, actions, ink)
    }
}

@Composable
private fun ChecklistRow(message: MessageUiModel, item: ChecklistItemUi, actions: MessageContentActions, ink: BubbleInk) {
    Row(
        Modifier
            .fillMaxWidth()
            .squish(give = Give.Stiff, haptic = HapticEvent.Detent)
            .clickable(
                remember { MutableInteractionSource() },
                indication = null,
            ) { actions.onChecklistToggle(message, item.id, !item.checked) }
            .padding(vertical = 5.dp)
            .testTag("checklistItem-${item.id}"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(11.dp),
    ) {
        CheckDent(item.checked, ink)
        Text(
            item.text,
            style = AetherTheme.typography.body.copy(textDecoration = if (item.checked) TextDecoration.LineThrough else null),
            color = if (item.checked) ink.secondary else ink.primary,
            modifier = Modifier.weight(1f),
        )
        Icon(
            AetherIcon.Close.image,
            contentDescription = stringResource(R.string.chat_checklist_remove),
            tint = ink.secondary,
            modifier = Modifier.size(30.dp).clip(CircleShape).clickable { actions.onChecklistRemove(message, item.id) }.padding(8.dp),
        )
    }
}

/** A dimple in the message; a green bead drops into it when the thing is done. */
@Composable
private fun CheckDent(checked: Boolean, ink: BubbleInk) {
    val fill by animateFloatAsState(if (checked) 1f else 0f, AetherTheme.motion.orbBloom(), label = "check")
    Box(Modifier.size(26.dp).bubbleInset(ink, MatterShape.Capsule), contentAlignment = Alignment.Center) {
        if (fill > 0.02f) {
            Box(
                Modifier
                    .size(23.dp)
                    .graphicsLayer {
                        scaleX = fill
                        scaleY = fill
                    }
                    .matter(AetherTheme.matter.accept, MatterShape.Capsule),
                contentAlignment = Alignment.Center,
            ) {
                Icon(AetherIcon.Check.image, contentDescription = null, tint = AetherTheme.colors.onSignal, modifier = Modifier.size(14.dp))
            }
        }
    }
}

@Composable
private fun ChecklistDraft(message: MessageUiModel, actions: MessageContentActions, ink: BubbleInk) {
    var draft by rememberSaveable(message.id) { mutableStateOf("") }
    val hint = stringResource(R.string.chat_checklist_add)
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(11.dp),
        modifier = Modifier.padding(top = 6.dp),
    ) {
        Icon(
            AetherIcon.Add.image,
            contentDescription = null,
            tint = ink.secondary,
            modifier = Modifier.padding(horizontal = 3.dp).size(20.dp),
        )
        Box(Modifier.weight(1f)) {
            if (draft.isEmpty()) Text(hint, style = AetherTheme.typography.body, color = ink.secondary)
            BasicTextField(
                value = draft,
                onValueChange = { draft = it.replace("\n", "") },
                textStyle = AetherTheme.typography.body.copy(color = ink.primary),
                cursorBrush = SolidColor(ink.primary),
                singleLine = true,
                keyboardActions = KeyboardActions(onDone = {
                    actions.onChecklistAdd(message, draft)
                    draft = ""
                }),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                modifier = Modifier.fillMaxWidth().semantics { contentDescription = hint },
            )
        }
    }
}

private val InsetCardShape = MatterShape(18.dp, edge = 9.dp)
private val PollShape = MatterShape(1000.dp, edge = 13.dp)
private const val LOCATION_PREVIEW_RATIO = 16f / 9f
private const val MIN_RATIO = 0.6f
private const val MAX_RATIO = 1.9f
private const val PERCENT = 100
private const val MIN_POLL_BAR_FRACTION = 0.005f
private val CIRCLE_SIZE = 208.dp
private val STICKER_SIZE = 160.dp
