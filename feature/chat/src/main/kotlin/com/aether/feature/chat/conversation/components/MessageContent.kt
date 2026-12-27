package com.aether.feature.chat.conversation.components

import android.net.Uri
import android.text.format.Formatter
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Block
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Event
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.Place
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import com.aether.core.designsystem.audio.AetherAudioScrubber
import com.aether.core.designsystem.audio.PlaybackSpeed
import com.aether.core.designsystem.placeholder.ThumbHashImage
import com.aether.core.designsystem.placeholder.rememberShimmerProgress
import com.aether.core.designsystem.placeholder.shimmer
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
import com.aether.feature.chat.model.ChecklistUi
import com.aether.feature.chat.model.ContactUi
import com.aether.feature.chat.model.EventUi
import com.aether.feature.chat.model.LocationUi
import com.aether.feature.chat.model.MessageKind
import com.aether.feature.chat.model.MessageUiModel
import com.aether.feature.chat.model.PollUi
import com.aether.feature.chat.ui.ChatFormatters
import java.io.File
import java.util.Locale
import kotlinx.collections.immutable.toImmutableList

/** Bubble ink for the current direction. */
@Composable
fun bubbleInk(isOutgoing: Boolean): Color = if (isOutgoing) AetherTheme.colors.onOutgoingBubble else AetherTheme.colors.onIncomingBubble

@Composable
fun bubbleInkSecondary(isOutgoing: Boolean): Color =
    if (isOutgoing) AetherTheme.colors.onOutgoingBubbleSecondary else AetherTheme.colors.onIncomingBubbleSecondary

@Composable
fun markdownColors(isOutgoing: Boolean): MarkdownColors {
    val ink = bubbleInk(isOutgoing)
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
    val secondary = bubbleInkSecondary(message.isOutgoing)
    Column(Modifier.widthIn(min = 64.dp)) {
        if (showSender && !message.isOutgoing && message.senderName != null) {
            Text(
                message.senderName,
                style = AetherTheme.typography.labelSmall,
                color = AetherTheme.colors.accent,
                modifier = Modifier.padding(start = 12.dp, end = 12.dp, top = 8.dp),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (message.isForwarded && !message.isRevoked) {
            Text(
                stringResource(if (message.isFrequentlyForwarded) R.string.chat_forwarded_many else R.string.chat_forwarded),
                style = AetherTheme.typography.caption.copy(fontStyle = FontStyle.Italic),
                color = secondary,
                modifier = Modifier.padding(start = 12.dp, end = 12.dp, top = 6.dp),
            )
        }
        when {
            message.isRevoked -> RevokedTombstone(message, secondary)
            message.isViewOnce -> ViewOnceCard(message, actions)
            else -> KindContent(message, actions, ink, secondary)
        }
        val showsMarkdown = !message.isRevoked && !message.isViewOnce && message.body != null
        if (showsMarkdown && !message.markdown.isPlainText && message.kind.showsBody()) {
            MarkdownText(message.markdown, markdownColors(message.isOutgoing), Modifier.padding(start = 12.dp, end = 12.dp, top = 8.dp))
        }
    }
}

private fun MessageKind.showsBody() = this != MessageKind.POLL && this != MessageKind.CHECKLIST

@Composable
private fun KindContent(message: MessageUiModel, actions: MessageContentActions, ink: Color, secondary: Color) {
    when (message.kind) {
        MessageKind.TEXT -> message.linkPreview?.let { LinkPreviewCard(message, actions, ink, secondary) }
        MessageKind.IMAGE, MessageKind.VIDEO, MessageKind.GIF -> message.attachments.firstOrNull()?.let { VisualMedia(
            message,
            it,
            actions,
        ) }
        MessageKind.ALBUM -> AlbumContent(message, actions)
        MessageKind.VOICE_NOTE -> message.attachments.firstOrNull()?.let { VoiceNote(message, it, actions) }
        MessageKind.VIDEO_CIRCLE -> message.attachments.firstOrNull()?.let { VideoCircle(message, it, actions) }
        MessageKind.DOCUMENT -> message.attachments.firstOrNull()?.let { DocumentContent(message, it, actions) }
        MessageKind.STICKER -> message.attachments.firstOrNull()?.let { Sticker(it) }
        MessageKind.LOCATION -> message.location?.let { LocationCard(message.id, it, actions, ink, secondary) }
        MessageKind.CONTACT -> message.contact?.let { ContactCard(it, actions, ink, secondary) }
        MessageKind.EVENT -> message.event?.let { EventCard(message, it, actions, ink, secondary) }
        MessageKind.POLL -> message.poll?.let { PollContent(message, it, actions, ink, secondary) }
        MessageKind.CHECKLIST -> message.checklist?.let { ChecklistContent(message, it, actions, ink, secondary) }
        MessageKind.SYSTEM, MessageKind.CALL_EVENT -> Unit
        MessageKind.UNSUPPORTED -> Text(
            stringResource(R.string.chat_unsupported),
            style = AetherTheme.typography.bodySmall.copy(fontStyle = FontStyle.Italic),
            color = secondary,
            modifier = Modifier.padding(start = 12.dp, end = 12.dp, top = 8.dp),
        )
    }
}

@Composable
private fun RevokedTombstone(message: MessageUiModel, color: Color) {
    Row(Modifier.padding(start = 12.dp, end = 12.dp, top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(Icons.Rounded.Block, contentDescription = null, tint = color, modifier = Modifier.size(16.dp))
        Spacer(Modifier.width(6.dp))
        Text(
            stringResource(
                when {
                    message.isRevokedByAdmin -> R.string.chat_revoked_admin
                    message.isOutgoing -> R.string.chat_revoked_own
                    else -> R.string.chat_revoked_other
                },
            ),
            style = AetherTheme.typography.body.copy(fontStyle = FontStyle.Italic),
            color = color,
        )
    }
}

/** Phase 103 — masked shimmer card; opens the FLAG_SECURE viewer once. */
@Composable
private fun ViewOnceCard(message: MessageUiModel, actions: MessageContentActions) {
    val ink = bubbleInk(message.isOutgoing)
    val consumed = message.viewOnceConsumed || message.isOutgoing
    val progress = rememberShimmerProgress()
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
            .padding(start = 8.dp, end = 8.dp, top = 8.dp)
            .clip(RoundedCornerShape(14.dp))
            .then(
                if (consumed) {
                    Modifier.background(ink.copy(alpha = 0.08f))
                } else {
                    Modifier.shimmer(progress, ink.copy(alpha = 0.10f), ink.copy(alpha = 0.26f))
                },
            )
            .clickable(enabled = !consumed, role = Role.Button) { actions.onOpenViewOnce(message) }
            .padding(horizontal = 12.dp, vertical = 10.dp)
            .testTag("viewOnce-${message.id}"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            if (consumed) Icons.Rounded.Visibility else Icons.Rounded.Lock,
            contentDescription = null,
            tint = ink,
            modifier = Modifier.size(20.dp),
        )
        Spacer(Modifier.width(10.dp))
        Column {
            Text(label, style = AetherTheme.typography.bodyEmphasis, color = ink)
            Text(
                stringResource(if (consumed) R.string.chat_view_once_opened else R.string.chat_view_once_tap),
                style = AetherTheme.typography.caption,
                color = ink.copy(alpha = 0.7f),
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
            .padding(4.dp)
            .widthIn(max = 280.dp)
            .fillMaxWidth()
            .aspectRatio(ratio)
            .clip(RoundedCornerShape(16.dp))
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
                Modifier.align(Alignment.Center).size(44.dp).clip(CircleShape).background(Color.Black.copy(alpha = 0.45f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Rounded.PlayArrow, contentDescription = null, tint = Color.White)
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
        color = Color.White,
        modifier = modifier.clip(RoundedCornerShape(10.dp)).background(Color.Black.copy(alpha = 0.5f)).padding(
            horizontal = 8.dp,
            vertical = 3.dp,
        ),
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
    AlbumMosaic(
        items = items,
        thumbnails = host.thumbnails,
        onOpen = { actions.onOpenMedia(message, it) },
        modifier = Modifier.padding(4.dp).widthIn(max = 300.dp),
    )
}

@Composable
private fun VoiceNote(message: MessageUiModel, attachment: AttachmentUi, actions: MessageContentActions) {
    val host = LocalChatMediaHost.current
    val playback = host?.voiceState?.collectAsState()?.value
    val isCurrent = playback?.isCurrent(message.id) == true
    var showTranscript by rememberSaveable(message.id) { mutableStateOf(false) }
    Column(Modifier.padding(start = 6.dp, end = 10.dp, top = 6.dp).widthIn(min = 220.dp)) {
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
            TranscribeAction(attachment.id, host, message.isOutgoing) { showTranscript = true }
        }
        attachment.transcription?.let { transcript ->
            Text(
                stringResource(if (showTranscript) R.string.chat_transcript_hide else R.string.chat_transcript_show),
                style = AetherTheme.typography.labelSmall,
                color = bubbleInkSecondary(message.isOutgoing),
                modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable { showTranscript = !showTranscript }.padding(6.dp),
            )
            if (showTranscript) Text(transcript, style = AetherTheme.typography.bodySmall, color = bubbleInk(message.isOutgoing))
        }
    }
}

/** "Transcribe" under a voice note, then the model download prompt / progress / outcome while it runs. */
@Composable
private fun TranscribeAction(attachmentId: String, host: ChatMediaHost, outgoing: Boolean, onStarted: () -> Unit) {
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
    Text(
        label,
        style = AetherTheme.typography.labelSmall,
        color = bubbleInkSecondary(outgoing),
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .then(
                if (action != null) {
                    Modifier.clickable {
                        onStarted()
                        action()
                    }
                } else {
                    Modifier
                },
            )
            .padding(6.dp)
            .testTag("transcribe-$attachmentId"),
    )
}

@Composable
private fun VideoCircle(message: MessageUiModel, attachment: AttachmentUi, actions: MessageContentActions) {
    val host = LocalChatMediaHost.current
    val description = stringResource(R.string.chat_video_message)
    Box(Modifier.padding(4.dp).size(CIRCLE_SIZE).clip(CircleShape).semantics { contentDescription = description }) {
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
                Icon(Icons.Rounded.PlayArrow, contentDescription = description, tint = Color.White)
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
private fun LocationCard(messageId: String, location: LocationUi, actions: MessageContentActions, ink: Color, secondary: Color) {
    val host = LocalChatMediaHost.current
    if (location.previewPath == null && !location.isLive) LaunchedEffect(messageId) { host?.renderLocationPreview(messageId) }
    Column(
        Modifier
            .padding(start = 8.dp, end = 8.dp, top = 8.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(ink.copy(alpha = 0.08f))
            .clickable { actions.onOpenLocation(location) }
            .widthIn(min = 200.dp, max = LOCATION_PREVIEW_WIDTH),
    ) {
        location.previewPath?.let { path ->
            AsyncImage(
                model = File(path),
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxWidth().aspectRatio(LOCATION_PREVIEW_RATIO).testTag("location-preview-$messageId"),
            )
        }
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(40.dp).clip(CircleShape).background(AetherTheme.colors.accent), contentAlignment = Alignment.Center) {
                Icon(Icons.Rounded.Place, contentDescription = null, tint = AetherTheme.colors.onAccent)
            }
            Spacer(Modifier.width(10.dp))
            Column {
                Text(location.label ?: stringResource(R.string.chat_location), style = AetherTheme.typography.bodyEmphasis, color = ink)
                Text(
                    location.address ?: "%.5f, %.5f".format(Locale.ROOT, location.latitude, location.longitude),
                    style = AetherTheme.typography.caption,
                    color = secondary,
                )
                Text(stringResource(R.string.chat_open_in_maps), style = AetherTheme.typography.labelSmall, color = ink)
            }
        }
    }
}

private val LOCATION_PREVIEW_WIDTH = 280.dp
private const val LOCATION_PREVIEW_RATIO = 16f / 9f

@Composable
private fun ContactCard(contact: ContactUi, actions: MessageContentActions, ink: Color, secondary: Color) {
    Row(
        Modifier
            .padding(start = 8.dp, end = 8.dp, top = 8.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(ink.copy(alpha = 0.08f))
            .clickable { actions.onOpenContact(contact) }
            .padding(12.dp)
            .widthIn(min = 200.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(40.dp).clip(CircleShape).background(ink.copy(alpha = 0.16f)), contentAlignment = Alignment.Center) {
            Icon(Icons.Rounded.Person, contentDescription = null, tint = ink)
        }
        Spacer(Modifier.width(10.dp))
        Column {
            Text(contact.displayName, style = AetherTheme.typography.bodyEmphasis, color = ink)
            contact.phoneNumbers.firstOrNull()?.let { Text(it, style = AetherTheme.typography.caption, color = secondary) }
            Text(
                stringResource(if (contact.aetherUserId != null) R.string.chat_contact_message else R.string.chat_contact_add),
                style = AetherTheme.typography.labelSmall,
                color = ink,
            )
        }
    }
}

/** Phase 116 — calendar invite: title, time and place; tapping opens RSVP and "Add to calendar". */
@Composable
private fun EventCard(message: MessageUiModel, event: EventUi, actions: MessageContentActions, ink: Color, secondary: Color) {
    Row(
        Modifier
            .padding(start = 8.dp, end = 8.dp, top = 8.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(ink.copy(alpha = 0.08f))
            .clickable { actions.onOpenEvent(message) }
            .padding(12.dp)
            .widthIn(min = 200.dp)
            .testTag("event-card"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(40.dp).clip(RoundedCornerShape(10.dp)).background(ink.copy(alpha = 0.16f)), contentAlignment = Alignment.Center) {
            Icon(Icons.Rounded.Event, contentDescription = null, tint = ink)
        }
        Spacer(Modifier.width(10.dp))
        Column {
            Text(event.title, style = AetherTheme.typography.bodyEmphasis, color = ink)
            Text(event.whenText, style = AetherTheme.typography.caption, color = secondary)
            event.location?.let { Text(it, style = AetherTheme.typography.caption, color = secondary) }
            Text(stringResource(R.string.chat_event_open), style = AetherTheme.typography.labelSmall, color = ink)
        }
    }
}

@Composable
private fun LinkPreviewCard(message: MessageUiModel, actions: MessageContentActions, ink: Color, secondary: Color) {
    val preview = message.linkPreview ?: return
    Row(
        Modifier
            .padding(start = 8.dp, end = 8.dp, top = 8.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(ink.copy(alpha = 0.08f))
            .clickable { actions.onOpenLink(preview.url) }
            .padding(10.dp),
    ) {
        Box(Modifier.width(3.dp).height(40.dp).background(AetherTheme.colors.accent))
        Spacer(Modifier.width(8.dp))
        Column(Modifier.weight(1f, fill = false)) {
            preview.siteName?.let { Text(it, style = AetherTheme.typography.labelSmall, color = AetherTheme.colors.accent) }
            preview.title?.let { Text(
                it,
                style = AetherTheme.typography.bodyEmphasis,
                color = ink,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            ) }
            preview.description?.let { Text(
                it,
                style = AetherTheme.typography.caption,
                color = secondary,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            ) }
        }
        preview.thumbHash?.let {
            Spacer(Modifier.width(8.dp))
            ThumbHashImage(it, Modifier.size(48.dp).clip(RoundedCornerShape(8.dp)))
        }
    }
}

/** Phase 107 — options with animated percentage bars, quiz reveal, single/multi voting. */
@Suppress("CyclomaticComplexMethod")
@Composable
private fun PollContent(message: MessageUiModel, poll: PollUi, actions: MessageContentActions, ink: Color, secondary: Color) {
    var pending by remember(poll.pollId, poll.hasVoted) { mutableStateOf(emptySet<Int>()) }
    Column(Modifier.padding(start = 12.dp, end = 12.dp, top = 10.dp).widthIn(min = 240.dp, max = 300.dp)) {
        Text(poll.question, style = AetherTheme.typography.bodyEmphasis, color = ink)
        val tags = buildList {
            if (poll.isQuiz) add(stringResource(R.string.chat_poll_quiz_label))
            if (poll.anonymous) add(stringResource(R.string.chat_poll_anonymous_label))
            if (poll.multipleChoice) add(stringResource(R.string.chat_poll_multi_label))
            if (poll.closed) add(stringResource(R.string.chat_poll_closed))
        }
        if (tags.isNotEmpty()) Text(tags.joinToString(" · "), style = AetherTheme.typography.caption, color = secondary)
        Spacer(Modifier.height(8.dp))
        poll.options.forEach { option ->
            val fraction by animateFloatAsState(
                if (poll.showResults) option.fraction else 0f,
                AetherTheme.motion.bubblePop(),
                label = "poll",
            )
            val selected = option.selectedBySelf || option.index in pending
            val revealColor = when {
                !poll.showResults || !poll.isQuiz -> ink
                option.isCorrect -> AetherTheme.colors.online
                option.selectedBySelf -> AetherTheme.colors.error
                else -> ink
            }
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(vertical = 4.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .clickable(enabled = !poll.closed && (!poll.hasVoted || !poll.isQuiz)) {
                        if (poll.multipleChoice) {
                            pending = if (option.index in pending) pending - option.index else pending + option.index
                        } else {
                            actions.onVote(message, setOf(option.index))
                        }
                    }
                    .padding(horizontal = 6.dp, vertical = 4.dp)
                    .testTag("pollOption-${option.index}"),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        Modifier.size(18.dp).clip(CircleShape)
                            .then(if (selected) Modifier.background(revealColor) else Modifier.border(
                                1.5.dp,
                                ink.copy(alpha = 0.6f),
                                CircleShape,
                            )),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (selected) Icon(
                            Icons.Rounded.Check,
                            contentDescription = null,
                            tint = AetherTheme.colors.canvas,
                            modifier = Modifier.size(12.dp),
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    Text(option.text, style = AetherTheme.typography.body, color = ink, modifier = Modifier.weight(1f))
                    if (poll.showResults) Text(
                        "${(option.fraction * PERCENT).toInt()}%",
                        style = AetherTheme.typography.labelSmall,
                        color = revealColor,
                    )
                }
                Box(Modifier.padding(
                    start = 26.dp,
                    top = 4.dp,
                ).fillMaxWidth().height(4.dp).clip(CircleShape).background(ink.copy(alpha = 0.12f))) {
                    Box(Modifier.fillMaxWidth(fraction).height(4.dp).clip(CircleShape).background(revealColor))
                }
            }
        }
        if (poll.showResults && poll.isQuiz) {
            poll.explanation?.let { Text(it, style = AetherTheme.typography.caption.copy(fontStyle = FontStyle.Italic), color = secondary) }
        }
        Row(Modifier.fillMaxWidth().padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                pluralStringResource(R.plurals.chat_poll_votes, poll.totalVoters, poll.totalVoters),
                style = AetherTheme.typography.caption,
                color = secondary,
                modifier = Modifier.weight(1f),
            )
            when {
                poll.multipleChoice && pending.isNotEmpty() && !poll.closed -> PollButton(stringResource(R.string.chat_poll_vote), ink) {
                    actions.onVote(message, pending)
                    pending = emptySet()
                }
                poll.hasVoted && !poll.isQuiz && !poll.closed -> PollButton(
                    stringResource(R.string.chat_poll_retract),
                    ink,
                ) { actions.onVote(message, emptySet()) }
                else -> Unit
            }
            if (!poll.anonymous && poll.totalVoters > 0) PollButton(
                stringResource(R.string.chat_poll_view_votes),
                ink,
            ) { actions.onShowVoters(message) }
            if (poll.isOwn && !poll.closed) PollButton(stringResource(R.string.chat_poll_close), ink) { actions.onClosePoll(message) }
        }
    }
}

@Composable
private fun PollButton(label: String, ink: Color, onClick: () -> Unit) {
    Text(
        label,
        style = AetherTheme.typography.labelSmall,
        color = ink,
        modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable(onClick = onClick).padding(horizontal = 8.dp, vertical = 6.dp),
    )
}

/** Phase 108 — collaborative checklist: check/uncheck/add/remove work offline and merge via CRDT ops. */
@Composable
private fun ChecklistContent(
    message: MessageUiModel,
    checklist: ChecklistUi,
    actions: MessageContentActions,
    ink: Color,
    secondary: Color,
) {
    var draft by rememberSaveable(message.id) { mutableStateOf("") }
    Column(Modifier.padding(start = 12.dp, end = 12.dp, top = 10.dp).widthIn(min = 240.dp, max = 300.dp)) {
        Text(checklist.title, style = AetherTheme.typography.bodyEmphasis, color = ink)
        Text(
            pluralStringResource(R.plurals.chat_checklist_progress, checklist.items.size, checklist.done, checklist.items.size),
            style = AetherTheme.typography.caption,
            color = secondary,
        )
        Spacer(Modifier.height(6.dp))
        checklist.items.forEach { item ->
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .clickable { actions.onChecklistToggle(message, item.id, !item.checked) }
                    .padding(vertical = 5.dp)
                    .testTag("checklistItem-${item.id}"),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    Modifier.size(18.dp).clip(RoundedCornerShape(5.dp))
                        .then(if (item.checked) Modifier.background(AetherTheme.colors.online) else Modifier.border(
                            1.5.dp,
                            ink.copy(alpha = 0.6f),
                            RoundedCornerShape(5.dp),
                        )),
                    contentAlignment = Alignment.Center,
                ) {
                    if (item.checked) Icon(
                        Icons.Rounded.Check,
                        contentDescription = null,
                        tint = Color.White,
                        modifier = Modifier.size(13.dp),
                    )
                }
                Spacer(Modifier.width(8.dp))
                Text(
                    item.text,
                    style = AetherTheme.typography.body.copy(textDecoration = if (item.checked) TextDecoration.LineThrough else null),
                    color = if (item.checked) secondary else ink,
                    modifier = Modifier.weight(1f),
                )
                val removeLabel = stringResource(R.string.chat_checklist_remove)
                Icon(
                    Icons.Rounded.Close,
                    contentDescription = removeLabel,
                    tint = secondary,
                    modifier = Modifier
                        .size(28.dp)
                        .clip(CircleShape)
                        .clickable { actions.onChecklistRemove(message, item.id) }
                        .padding(6.dp),
                )
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 4.dp)) {
            Icon(Icons.Rounded.Add, contentDescription = null, tint = secondary, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            val hint = stringResource(R.string.chat_checklist_add)
            Box(Modifier.weight(1f)) {
                if (draft.isEmpty()) Text(hint, style = AetherTheme.typography.body, color = secondary)
                BasicTextField(
                    value = draft,
                    onValueChange = { draft = it.replace("\n", "") },
                    textStyle = AetherTheme.typography.body.copy(color = ink),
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
}

private const val MIN_RATIO = 0.6f
private const val MAX_RATIO = 1.9f
private const val PERCENT = 100
private val CIRCLE_SIZE = 200.dp
private val STICKER_SIZE = 160.dp
