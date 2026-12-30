package com.aether.feature.chat.conversation.components

import android.net.Uri
import android.text.format.Formatter
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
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
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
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
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import com.aether.core.designsystem.audio.AetherAudioScrubber
import com.aether.core.designsystem.audio.PlaybackSpeed
import com.aether.core.designsystem.glass.AetherGlassSurface
import com.aether.core.designsystem.glass.GlassSpec
import com.aether.core.designsystem.glass.LocalAetherHighContrast
import com.aether.core.designsystem.haptics.HapticEvent
import com.aether.core.designsystem.placeholder.ThumbHashImage
import com.aether.core.designsystem.placeholder.rememberShimmerProgress
import com.aether.core.designsystem.placeholder.shimmer
import com.aether.core.designsystem.spatial.LocalSpatialLight
import com.aether.core.designsystem.spatial.SpatialLightState
import com.aether.core.designsystem.spatial.opticalCrystalSurface
import com.aether.core.designsystem.tactile.TactilePressSpec
import com.aether.core.designsystem.tactile.TactileSound
import com.aether.core.designsystem.tactile.aetherTactilePress
import com.aether.core.designsystem.theme.AetherColorScheme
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
import com.aether.feature.chat.model.PollOptionUi
import com.aether.feature.chat.model.PollUi
import com.aether.feature.chat.ui.ChatFormatters
import java.io.File
import java.util.Locale
import kotlinx.collections.immutable.toImmutableList

private val VoiceCapsuleGlassSpec = GlassSpec(
    blurRadius = 20.dp,
    highlightAlpha = 0.24f,
    hairlineWidth = 0.8.dp,
    fallbackMinAlpha = 0.88f,
)

private val CardTactileSpec = TactilePressSpec(
    pressedScale = 0.975f,
    maxTiltDegrees = 3.0f,
    rippleMaxRadiusDp = 110f,
    hapticEvent = HapticEvent.CeramicTap,
    sound = TactileSound.CeramicClick,
)

private val DetentOptionTactileSpec = TactilePressSpec(
    pressedScale = 0.975f,
    maxTiltDegrees = 2.8f,
    rippleMaxRadiusDp = 120f,
    hapticEvent = HapticEvent.MechanicalDetent,
    sound = TactileSound.DetentTick,
)

private val MediaCardShape = RoundedCornerShape(16.dp)

private fun Modifier.mediaGoldFrame(
    shape: Shape,
    colors: AetherColorScheme,
    eco: Boolean,
    shadowElevation: Dp = 6.dp,
): Modifier {
    val borderBrush = Brush.linearGradient(
        listOf(
            colors.specularHighlight.copy(alpha = if (colors.isDark) 0.44f else 0.34f),
            colors.ceramicBevelLight,
            colors.hairline.copy(alpha = 0.38f),
        ),
    )
    return this
        .then(if (!eco && shadowElevation > 0.dp) Modifier.shadow(shadowElevation, shape, clip = false) else Modifier)
        .clip(shape)
        .border(0.85.dp, borderBrush, shape)
}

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
        MessageKind.VOICE_NOTE -> message.attachments.firstOrNull()?.let { VoiceNoteContent(message, it, actions) }
        MessageKind.VIDEO_CIRCLE -> message.attachments.firstOrNull()?.let { VideoCircle(message, it, actions) }
        MessageKind.DOCUMENT -> message.attachments.firstOrNull()?.let { DocumentContent(message, it, actions) }
        MessageKind.STICKER -> message.attachments.firstOrNull()?.let { Sticker(it) }
        MessageKind.LOCATION -> message.location?.let { LocationCard(message.id, it, actions, ink, secondary) }
        MessageKind.CONTACT -> message.contact?.let { ContactCard(it, actions, ink, secondary) }
        MessageKind.EVENT -> message.event?.let { EventCard(message, it, actions, ink, secondary) }
        MessageKind.POLL -> message.poll?.let { PollContent(message, it, actions) }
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
    val colors = AetherTheme.colors
    val eco = AetherTheme.ecoMode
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
            .aetherTactilePress(enabled = !consumed, spec = CardTactileSpec, causticColor = colors.causticGlow)
            .mediaGoldFrame(MediaCardShape, colors, eco, shadowElevation = 4.dp)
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
    val colors = AetherTheme.colors
    val eco = AetherTheme.ecoMode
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
            .aetherTactilePress(enabled = !attachment.expired, spec = CardTactileSpec, causticColor = colors.specularHighlight)
            .mediaGoldFrame(MediaCardShape, colors, eco, shadowElevation = 6.dp)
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
            AetherGlassSurface(
                modifier = Modifier.align(Alignment.Center).size(48.dp),
                shape = CircleShape,
                tint = Color.Black.copy(alpha = 0.48f),
                hazeState = null,
                spec = VoiceCapsuleGlassSpec,
                shadowElevation = 6.dp,
                border = colors.specularHighlight.copy(alpha = 0.48f),
            ) {
                Icon(
                    imageVector = Icons.Rounded.PlayArrow,
                    contentDescription = null,
                    tint = Color.White,
                    modifier = Modifier.align(Alignment.Center).size(26.dp),
                )
            }
        }
        if (attachment.localPath == null || attachment.progress != null) {
            TransferBadge(attachment, Modifier.align(Alignment.BottomStart).padding(8.dp))
        }
    }
}

@Composable
private fun TransferBadge(attachment: AttachmentUi, modifier: Modifier) {
    val colors = AetherTheme.colors
    val label = when {
        attachment.expired -> stringResource(R.string.chat_media_expired)
        else -> attachment.progress?.let { "${(it * PERCENT).toInt()}%" } ?: stringResource(R.string.chat_media_waiting)
    }
    Text(
        label,
        style = AetherTheme.typography.labelSmall,
        color = Color.White,
        modifier = modifier
            .clip(CircleShape)
            .background(Color.Black.copy(alpha = 0.56f))
            .border(0.75.dp, colors.specularHighlight.copy(alpha = 0.34f), CircleShape)
            .padding(horizontal = 10.dp, vertical = 3.dp),
    )
}

@Composable
private fun AlbumContent(message: MessageUiModel, actions: MessageContentActions) {
    val host = LocalChatMediaHost.current ?: run {
        message.attachments.firstOrNull()?.let { VisualMedia(message, it, actions) }
        return
    }
    val colors = AetherTheme.colors
    val eco = AetherTheme.ecoMode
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
            .padding(4.dp)
            .widthIn(max = 300.dp)
            .mediaGoldFrame(MediaCardShape, colors, eco, shadowElevation = 6.dp),
    ) {
        AlbumMosaic(
            items = items,
            thumbnails = host.thumbnails,
            onOpen = { actions.onOpenMedia(message, it) },
        )
    }
}

/**
 * Smoked-glass voice-note player content using the upgraded [AetherAudioScrubber] (brushed-gold play orb &
 * Nishapur turquoise-gold crystal bars). When [embeddedInCapsule] is false, wraps the scrubber in a recessed
 * smoked-glass capsule; when hosted directly inside a smoked-glass voice bubble, renders flush without double borders.
 */
@Composable
internal fun VoiceNoteContent(
    message: MessageUiModel,
    attachment: AttachmentUi,
    actions: MessageContentActions,
    embeddedInCapsule: Boolean = false,
) {
    val colors = AetherTheme.colors
    val host = LocalChatMediaHost.current
    val playback = host?.voiceState?.collectAsState()?.value
    val isCurrent = playback?.isCurrent(message.id) == true
    var showTranscript by rememberSaveable(message.id) { mutableStateOf(false) }
    val transcriptInk = if (embeddedInCapsule) colors.onIncomingBubble else bubbleInk(message.isOutgoing)
    val transcriptSecondary = if (embeddedInCapsule) colors.onIncomingBubbleSecondary else bubbleInkSecondary(message.isOutgoing)
    val scrubber: @Composable () -> Unit = {
        AetherAudioScrubber(
            samples = attachment.waveform,
            progress = if (isCurrent) playback?.progress ?: 0f else 0f,
            isPlaying = isCurrent && playback?.isPlaying == true,
            speed = playback?.speed ?: PlaybackSpeed.Normal,
            durationLabel = ChatFormatters.duration(if (isCurrent) playback?.positionMs ?: 0 else attachment.durationMs),
            onPlayPause = { if (isCurrent) host?.togglePlayPause() else actions.onPlayVoice(message) },
            onSeek = { fraction -> if (isCurrent) host?.seekVoice(fraction) },
            onSpeedChange = { host?.setSpeed(it) },
            isOutgoing = if (embeddedInCapsule) false else message.isOutgoing,
        )
    }
    Column(
        modifier = if (embeddedInCapsule) {
            Modifier.padding(horizontal = 4.dp, vertical = 2.dp).widthIn(min = 232.dp)
        } else {
            Modifier.padding(start = 6.dp, end = 6.dp, top = 6.dp).widthIn(min = 232.dp)
        },
    ) {
        if (embeddedInCapsule) {
            scrubber()
        } else {
            val capsuleTint = if (bubbleInk(message.isOutgoing).luminance() > 0.5f) {
                if (colors.isDark) colors.surfaceGlass else Color.Black.copy(alpha = 0.24f)
            } else {
                colors.surface.copy(alpha = 0.68f)
            }
            AetherGlassSurface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(20.dp),
                tint = capsuleTint,
                hazeState = null,
                spec = VoiceCapsuleGlassSpec,
                border = colors.specularHighlight.copy(alpha = 0.24f),
            ) {
                scrubber()
            }
        }
        if (attachment.transcription == null && attachment.localPath != null && host?.transcriptions != null) {
            TranscribeAction(attachment.id, host, transcriptSecondary) { showTranscript = true }
        }
        attachment.transcription?.let { transcript ->
            Text(
                stringResource(if (showTranscript) R.string.chat_transcript_hide else R.string.chat_transcript_show),
                style = AetherTheme.typography.labelSmall,
                color = transcriptSecondary,
                modifier = Modifier
                    .padding(horizontal = 6.dp)
                    .aetherTactilePress(enabled = true, spec = CardTactileSpec, causticColor = colors.specularHighlight)
                    .clip(RoundedCornerShape(8.dp))
                    .clickable { showTranscript = !showTranscript }
                    .padding(6.dp),
            )
            if (showTranscript) {
                Text(
                    transcript,
                    style = AetherTheme.typography.bodySmall,
                    color = transcriptInk,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                )
            }
        }
    }
}

/** "Transcribe" under a voice note, then the model download prompt / progress / outcome while it runs. */
@Composable
private fun TranscribeAction(attachmentId: String, host: ChatMediaHost, labelColor: Color, onStarted: () -> Unit) {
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
        color = labelColor,
        modifier = Modifier
            .padding(horizontal = 6.dp)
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
    val colors = AetherTheme.colors
    val eco = AetherTheme.ecoMode
    val description = stringResource(R.string.chat_video_message)
    Box(
        Modifier
            .padding(4.dp)
            .size(CIRCLE_SIZE)
            .mediaGoldFrame(CircleShape, colors, eco, shadowElevation = 6.dp)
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
    val colors = AetherTheme.colors
    val eco = AetherTheme.ecoMode
    if (location.previewPath == null && !location.isLive) LaunchedEffect(messageId) { host?.renderLocationPreview(messageId) }
    Column(
        Modifier
            .padding(start = 8.dp, end = 8.dp, top = 8.dp)
            .aetherTactilePress(enabled = true, spec = CardTactileSpec, causticColor = colors.causticGlow)
            .mediaGoldFrame(MediaCardShape, colors, eco, shadowElevation = 4.dp)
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
            Box(Modifier.size(40.dp).clip(CircleShape).background(colors.accent), contentAlignment = Alignment.Center) {
                Icon(Icons.Rounded.Place, contentDescription = null, tint = colors.onAccent)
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
    val colors = AetherTheme.colors
    val eco = AetherTheme.ecoMode
    Row(
        Modifier
            .padding(start = 8.dp, end = 8.dp, top = 8.dp)
            .aetherTactilePress(enabled = true, spec = CardTactileSpec, causticColor = colors.specularHighlight)
            .mediaGoldFrame(MediaCardShape, colors, eco, shadowElevation = 4.dp)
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
    val colors = AetherTheme.colors
    val eco = AetherTheme.ecoMode
    Row(
        Modifier
            .padding(start = 8.dp, end = 8.dp, top = 8.dp)
            .aetherTactilePress(enabled = true, spec = CardTactileSpec, causticColor = colors.specularHighlight)
            .mediaGoldFrame(MediaCardShape, colors, eco, shadowElevation = 4.dp)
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
    val colors = AetherTheme.colors
    val eco = AetherTheme.ecoMode
    val accentBarBrush = remember(colors.causticGlow, colors.specularHighlight) {
        Brush.verticalGradient(listOf(colors.causticGlow, colors.specularHighlight))
    }
    Row(
        Modifier
            .padding(start = 8.dp, end = 8.dp, top = 8.dp)
            .aetherTactilePress(enabled = true, spec = CardTactileSpec, causticColor = colors.causticGlow)
            .mediaGoldFrame(MediaCardShape, colors, eco, shadowElevation = 4.dp)
            .background(ink.copy(alpha = 0.08f))
            .clickable { actions.onOpenLink(preview.url) }
            .padding(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.width(3.dp).height(42.dp).background(accentBarBrush, RoundedCornerShape(2.dp)))
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f, fill = false)) {
            preview.siteName?.let { Text(it, style = AetherTheme.typography.labelSmall, color = colors.accent) }
            preview.title?.let {
                Text(
                    it,
                    style = AetherTheme.typography.bodyEmphasis,
                    color = ink,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            preview.description?.let {
                Text(
                    it,
                    style = AetherTheme.typography.caption,
                    color = secondary,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        preview.thumbHash?.let {
            Spacer(Modifier.width(10.dp))
            ThumbHashImage(
                it,
                Modifier
                    .size(50.dp)
                    .mediaGoldFrame(RoundedCornerShape(10.dp), colors, eco, shadowElevation = 0.dp),
            )
        }
    }
}

private data class PollCrystalFill(val start: Color, val end: Color, val caustic: Color, val glowAlpha: Float)

private fun resolvePollCrystalFill(
    poll: PollUi,
    option: PollOptionUi,
    colors: AetherColorScheme,
): PollCrystalFill {
    if (poll.showResults && poll.isQuiz && option.isCorrect) {
        val start = if (colors.isDark) {
            lerp(colors.online, colors.outgoingBubbleStart, 0.34f)
        } else {
            lerp(colors.surface, colors.online, 0.24f)
        }
        val end = if (colors.isDark) colors.online else lerp(colors.surface, colors.online, 0.36f)
        return PollCrystalFill(start = start, end = end, caustic = colors.online, glowAlpha = POLL_FILL_SELECTED_GLOW)
    }
    if (poll.showResults && poll.isQuiz && option.selectedBySelf) {
        val start = if (colors.isDark) colors.rubyDanger.copy(alpha = 0.80f) else lerp(colors.surface, colors.rubyDanger, 0.22f)
        val end = if (colors.isDark) colors.rubyDanger else lerp(colors.surface, colors.rubyDanger, 0.34f)
        return PollCrystalFill(start = start, end = end, caustic = colors.rubyDanger, glowAlpha = POLL_FILL_SELECTED_GLOW)
    }
    if (colors.isDark) {
        return if (option.selectedBySelf) {
            PollCrystalFill(
                start = colors.outgoingBubbleStart,
                end = colors.outgoingBubbleEnd,
                caustic = colors.causticGlow,
                glowAlpha = POLL_FILL_SELECTED_GLOW,
            )
        } else {
            PollCrystalFill(
                start = colors.outgoingBubbleStart.copy(alpha = 0.78f),
                end = colors.outgoingBubbleEnd.copy(alpha = 0.86f),
                caustic = colors.causticGlow,
                glowAlpha = POLL_FILL_UNSELECTED_GLOW,
            )
        }
    }
    val useLightBubblePair = colors.outgoingBubbleStart.luminance() > LIGHT_FILL_LUMINANCE_FLOOR
    val start = if (useLightBubblePair) colors.outgoingBubbleStart else lerp(colors.surface, colors.accent, 0.22f)
    val end = if (useLightBubblePair) colors.outgoingBubbleEnd else lerp(colors.surface, colors.accent, 0.34f)
    return PollCrystalFill(
        start = start,
        end = end,
        caustic = colors.causticGlow,
        glowAlpha = if (option.selectedBySelf) POLL_FILL_SELECTED_GLOW else POLL_FILL_UNSELECTED_GLOW,
    )
}

/**
 * Beveled poll body with recessed basalt/porcelain option troughs, 3D Nishapur turquoise optical-crystal progress
 * fill bars, tactile [HapticEvent.MechanicalDetent] spring presses, quiz reveal, and single/multi voting.
 */
@Composable
internal fun PollContent(
    message: MessageUiModel,
    poll: PollUi,
    actions: MessageContentActions,
    modifier: Modifier = Modifier,
) {
    val colors = AetherTheme.colors
    var pending by remember(poll.pollId, poll.hasVoted) { mutableStateOf(emptySet<Int>()) }
    val canVote = !poll.closed && (!poll.hasVoted || !poll.isQuiz)
    Column(modifier.widthIn(min = 248.dp, max = 340.dp).padding(horizontal = 14.dp, vertical = 12.dp)) {
        Text(poll.question, style = AetherTheme.typography.titleSmall, color = colors.ink)
        val tags = buildList {
            if (poll.isQuiz) add(stringResource(R.string.chat_poll_quiz_label))
            if (poll.anonymous) add(stringResource(R.string.chat_poll_anonymous_label))
            if (poll.multipleChoice) add(stringResource(R.string.chat_poll_multi_label))
            if (poll.closed) add(stringResource(R.string.chat_poll_closed))
        }
        if (tags.isNotEmpty()) {
            Text(tags.joinToString(" · "), style = AetherTheme.typography.caption, color = colors.inkSecondary)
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
                    style = AetherTheme.typography.caption.copy(fontStyle = FontStyle.Italic),
                    color = colors.inkSecondary,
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
    val colors = AetherTheme.colors
    val motion = AetherTheme.motion
    val eco = AetherTheme.ecoMode
    val light = if (eco) SpatialLightState.StudioDefault else LocalSpatialLight.current
    val highContrastBorder = colors.ink.takeIf { LocalAetherHighContrast.current }
    val fraction by animateFloatAsState(
        targetValue = if (poll.showResults) option.fraction else 0f,
        animationSpec = motion.orbBloom(),
        label = "pollOptionFill",
    )
    val fill = remember(poll.showResults, poll.isQuiz, option.isCorrect, option.selectedBySelf, colors) {
        resolvePollCrystalFill(poll, option, colors)
    }
    val troughColor = if (colors.isDark) lerp(colors.canvas, colors.surface, 0.42f) else lerp(colors.canvas, colors.hairline, 0.30f)
    val troughBorder = if (selected) colors.specularHighlight.copy(alpha = 0.50f) else colors.hairline.copy(alpha = 0.78f)
    val accentTint = when {
        !poll.showResults || !poll.isQuiz -> colors.accent
        option.isCorrect -> colors.online
        option.selectedBySelf -> colors.error
        else -> colors.accent
    }
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp)
            .height(IntrinsicSize.Min)
            .aetherTactilePress(enabled = canVote, spec = DetentOptionTactileSpec, causticColor = colors.causticGlow)
            .clip(PollOptionShape)
            .background(troughColor)
            .border(0.85.dp, troughBorder, PollOptionShape)
            .clickable(enabled = canVote, interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onClick)
            .testTag("pollOption-${option.index}"),
    ) {
        if (fraction > MIN_POLL_BAR_FRACTION) {
            Box(Modifier.matchParentSize().padding(2.dp)) {
                Box(
                    modifier = Modifier
                        .align(Alignment.CenterStart)
                        .fillMaxWidth(fraction.coerceIn(0f, 1f))
                        .fillMaxHeight()
                        .opticalCrystalSurface(
                            shape = PollFillShape,
                            startColor = fill.start,
                            endColor = fill.end,
                            specularColor = colors.specularHighlight,
                            causticColor = fill.caustic,
                            light = light,
                            eco = eco,
                            highContrastBorder = highContrastBorder,
                            elevationGlowAlpha = fill.glowAlpha,
                        ),
                )
            }
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            PollOptionIndicator(selected = selected, accentTint = accentTint)
            Spacer(Modifier.width(9.dp))
            Text(
                text = option.text,
                style = if (selected) AetherTheme.typography.bodyEmphasis else AetherTheme.typography.body,
                color = colors.ink,
                modifier = Modifier.weight(1f),
            )
            if (poll.showResults) {
                Spacer(Modifier.width(8.dp))
                Text("${(option.fraction * PERCENT).toInt()}%", style = AetherTheme.typography.labelSmall, color = accentTint)
            }
        }
    }
}

@Composable
private fun PollOptionIndicator(selected: Boolean, accentTint: Color) {
    val colors = AetherTheme.colors
    Box(
        modifier = Modifier
            .size(18.dp)
            .clip(CircleShape)
            .then(
                if (selected) {
                    Modifier.background(accentTint)
                } else {
                    Modifier.border(1.5.dp, colors.inkSecondary.copy(alpha = 0.62f), CircleShape)
                },
            ),
        contentAlignment = Alignment.Center,
    ) {
        if (selected) {
            Icon(Icons.Rounded.Check, contentDescription = null, tint = colors.onAccent, modifier = Modifier.size(12.dp))
        }
    }
}

@Composable
private fun PollFooterRow(
    message: MessageUiModel,
    poll: PollUi,
    hasPendingSelection: Boolean,
    actions: MessageContentActions,
    onSubmitPending: () -> Unit,
) {
    val colors = AetherTheme.colors
    Row(Modifier.fillMaxWidth().padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(
            pluralStringResource(R.plurals.chat_poll_votes, poll.totalVoters, poll.totalVoters),
            style = AetherTheme.typography.caption,
            color = colors.inkSecondary,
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
private fun PollButton(label: String, onClick: () -> Unit) {
    val colors = AetherTheme.colors
    Text(
        label,
        style = AetherTheme.typography.labelSmall,
        color = colors.accent,
        modifier = Modifier
            .aetherTactilePress(enabled = true, spec = CardTactileSpec, causticColor = colors.causticGlow)
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 5.dp),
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
    val colors = AetherTheme.colors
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
                    .aetherTactilePress(enabled = true, spec = DetentOptionTactileSpec, causticColor = colors.online)
                    .clip(RoundedCornerShape(8.dp))
                    .clickable { actions.onChecklistToggle(message, item.id, !item.checked) }
                    .padding(vertical = 5.dp)
                    .testTag("checklistItem-${item.id}"),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    Modifier.size(18.dp).clip(RoundedCornerShape(5.dp))
                        .then(
                            if (item.checked) {
                                Modifier.background(colors.online)
                            } else {
                                Modifier.border(1.5.dp, ink.copy(alpha = 0.6f), RoundedCornerShape(5.dp))
                            },
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    if (item.checked) {
                        Icon(
                            Icons.Rounded.Check,
                            contentDescription = null,
                            tint = Color.White,
                            modifier = Modifier.size(13.dp),
                        )
                    }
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

private val PollOptionShape = RoundedCornerShape(14.dp)
private val PollFillShape = RoundedCornerShape(12.dp)
private const val MIN_RATIO = 0.6f
private const val MAX_RATIO = 1.9f
private const val PERCENT = 100
private const val MIN_POLL_BAR_FRACTION = 0.005f
private const val POLL_FILL_SELECTED_GLOW = 0.24f
private const val POLL_FILL_UNSELECTED_GLOW = 0.14f
private const val LIGHT_FILL_LUMINANCE_FLOOR = 0.45f
private val CIRCLE_SIZE = 200.dp
private val STICKER_SIZE = 160.dp
