package com.aether.feature.chat.media

import android.net.Uri
import androidx.compose.runtime.Immutable
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.aether.core.common.id.Ulid
import com.aether.core.common.log.SafeLogger
import com.aether.core.database.model.AttachmentKind
import com.aether.core.designsystem.audio.PlaybackSpeed
import com.aether.core.media.gallery.GallerySelection
import com.aether.core.media.gallery.MediaStoreGallery
import com.aether.core.media.image.ImageSendQuality
import com.aether.core.media.network.MediaNetworkProfileSource
import com.aether.core.media.playback.AetherMediaDataSource
import com.aether.core.media.playback.VoicePlaybackController
import com.aether.core.media.playback.VoicePlaybackState
import com.aether.core.media.playback.VoiceTrack
import com.aether.core.media.sticker.GifResult
import com.aether.core.media.sticker.GifSearchClient
import com.aether.core.media.sticker.Sticker
import com.aether.core.media.sticker.StickerImageLoader
import com.aether.core.media.sticker.StickerLibrary
import com.aether.core.media.sticker.StickerLibraryState
import com.aether.core.media.sticker.StickerMaker
import com.aether.core.media.sticker.StickerPackStore
import com.aether.core.media.storage.MediaWorkspace
import com.aether.core.media.thumbnail.ThumbnailLoader
import com.aether.core.media.transfer.download.EncryptedMediaUris
import com.aether.core.media.transfer.download.MediaDownloadScheduler
import com.aether.core.media.trim.TrimResult
import com.aether.core.media.trim.VideoTrimmer
import com.aether.core.media.video.VideoPreset
import com.aether.core.media.voice.LowRateVoice
import com.aether.core.media.voice.RecordedVoiceNote
import com.aether.core.media.voice.VoiceNoteRecorderController
import com.aether.core.media.voice.VoiceRecordingPhase
import com.aether.core.sync.chat.MessageRepository
import com.aether.core.sync.chat.OutgoingContent
import com.aether.core.sync.chat.PreparedAttachment
import com.aether.core.sync.chat.SendOptions
import com.aether.core.sync.location.LiveLocationRepository
import com.aether.feature.chat.R
import com.aether.feature.chat.conversation.ConversationViewModel
import com.aether.feature.chat.data.MediaUploads
import com.aether.feature.chat.data.OutgoingFiles
import com.aether.feature.chat.model.MessageUiModel
import dagger.hilt.android.lifecycle.HiltViewModel
import java.io.File
import java.io.IOException
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/**
 * Screen-scoped media services (Phases 091 / 093): voice-note playback with consecutive auto-play, encrypted
 * streaming, thumbnails and downloads ([ChatMediaHost]), plus the composer's voice-note recorder. A finished note is
 * stored as a queued media message and its upload starts at once; `PendingMediaReleaser` releases it to the outbox
 * when the upload completes.
 */
@HiltViewModel
class ChatMediaViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    val recorder: VoiceNoteRecorderController,
    val playback: VoicePlaybackController,
    override val dataSourceFactory: AetherMediaDataSource.Factory,
    override val thumbnails: ThumbnailLoader,
    private val downloads: MediaDownloadScheduler,
    private val messages: MessageRepository,
    private val uploads: MediaUploads,
    val gallery: MediaStoreGallery,
    val network: MediaNetworkProfileSource,
    private val files: OutgoingFiles,
    val stickerLibrary: StickerLibrary,
    override val stickerImages: StickerImageLoader,
    val gifs: GifSearchClient,
    private val expressions: ExpressionSender,
    private val stickerMaker: StickerMaker,
    private val stickerPacks: StickerPackStore,
    private val clips: TrimmedClips,
    private val voiceTranscriptions: VoiceTranscriptions,
    private val locations: LiveLocationRepository,
) : ViewModel(), ChatMediaHost {
    @Inject
    lateinit var workspace: MediaWorkspace

    private val chatId: Ulid = Ulid.parse(requireNotNull(savedStateHandle.get<String>(ConversationViewModel.ARG_CHAT_ID)))

    override val voiceState: StateFlow<VoicePlaybackState> = playback.state

    override val transcriptions: StateFlow<Map<String, TranscriptionStatus>> = voiceTranscriptions.states

    suspend fun dictateReview(language: String): String? {
        val note = recorder.reviewedNote() ?: return null
        val words = voiceTranscriptions.draft(note.file, language)
        return words.takeIf { recorder.reviewedNote() === note }
    }

    override fun transcribe(attachmentId: String, allowDownload: Boolean) {
        viewModelScope.launch { voiceTranscriptions.transcribe(attachmentId, allowDownload) }
    }

    private val previewsRequested = HashSet<String>()

    override fun renderLocationPreview(messageId: String) {
        val id = Ulid.parseOrNull(messageId) ?: return
        if (!previewsRequested.add(messageId)) return
        viewModelScope.launch { locations.thumbnailFor(id) }
    }

    private val _notices = MutableSharedFlow<Int>(extraBufferCapacity = 1)

    /** One-shot string resources to toast (a GIF that failed to download, a photo with no cuttable subject). */
    val notices: SharedFlow<Int> = _notices

    /** Installed packs, recents and favourites for the composer's sticker drawer. */
    val stickerState: StateFlow<StickerLibraryState> =
        stickerLibrary.state.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), StickerLibraryState())

    init {
        // A voice note or video still playing would be picked up by the microphone.
        viewModelScope.launch {
            recorder.state.collect {
                if (it.phase != VoiceRecordingPhase.Idle && playback.state.value.isPlaying) playback.togglePlayPause()
            }
        }
    }

    override fun playVoice(message: MessageUiModel, run: List<MessageUiModel>) {
        val tracks = run.mapNotNull { m ->
            val a = m.attachments.firstOrNull() ?: return@mapNotNull null
            VoiceTrack(
                key = m.id,
                uri = uriOf(a.id, a.localPath),
                durationMs = a.durationMs,
                senderLabel = m.senderName.orEmpty(),
                waveform = a.waveform,
            )
        }
        if (tracks.isNotEmpty()) playback.play(tracks, message.id)
    }

    override fun togglePlayPause() = playback.togglePlayPause()

    override fun seekVoice(fraction: Float) = playback.seekTo(fraction)

    override fun setSpeed(speed: PlaybackSpeed) = playback.setSpeed(speed)

    override fun download(attachmentId: String) {
        Ulid.parseOrNull(attachmentId)?.let { downloads.enqueue(it) }
    }

    override fun uriOf(attachmentId: String, localPath: String?): Uri =
        localPath?.let { Uri.fromFile(File(it)) } ?: EncryptedMediaUris.forAttachment(Ulid.parse(attachmentId))

    /** A protected document so existing peers never pass Codec 2 bytes to an Opus player. */
    suspend fun sendExperimental(note: RecordedVoiceNote, data: ByteArray, reply: String?): Boolean {
        if (recorder.reviewedNote() !== note || data.size > LowRateVoice.MAX_BYTES) return false
        val file = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            workspace.newOutgoingFile(LowRateVoice.EXTENSION).also { it.writeBytes(data) }
        }
        if (recorder.reviewedNote() !== note) {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { file.delete() }
            return false
        }
        val attachment = PreparedAttachment(
            kind = AttachmentKind.DOCUMENT,
            mimeType = LowRateVoice.MIME,
            localPath = file.absolutePath,
            sizeBytes = data.size.toLong(),
            fileName = "voice.ac2",
            durationMs = note.durationMs,
        )
        sendAttachment(attachment, reply, null)
        return true
    }

    /** Sends a recorded voice note, optionally as a reply or inside a thread. */
    fun sendVoiceNote(note: RecordedVoiceNote, replyTo: String?, threadRootId: String? = null) {
        val attachment = PreparedAttachment(
            kind = AttachmentKind.VOICE_NOTE,
            mimeType = note.mimeType,
            localPath = note.file.absolutePath,
            sizeBytes = note.file.length(),
            durationMs = note.durationMs,
            waveform = note.waveform,
        )
        viewModelScope.launch { sendAttachment(attachment, replyTo, threadRootId) }
    }

    /** Reads the installed sticker packs (once per drawer opening; cheap when nothing changed). */
    fun loadStickers() {
        viewModelScope.launch {
            try {
                stickerLibrary.load()
            } catch (e: IOException) {
                SafeLogger.w(TAG, e) { "sticker packs unreadable" }
            }
        }
    }

    fun sendSticker(sticker: Sticker, replyTo: String?) {
        viewModelScope.launch {
            try {
                sendAttachment(expressions.sticker(sticker), replyTo, null)
                stickerLibrary.onSent(sticker)
            } catch (e: IOException) {
                SafeLogger.w(TAG, e) { "sticker not sent" }
                _notices.tryEmit(R.string.chat_sticker_failed)
            }
        }
    }

    fun sendGif(gif: GifResult, replyTo: String?) {
        viewModelScope.launch {
            try {
                sendAttachment(expressions.gif(gif), replyTo, null)
            } catch (e: IOException) {
                SafeLogger.w(TAG, e) { "gif not sent" }
                _notices.tryEmit(R.string.chat_gif_failed)
            }
        }
    }

    fun toggleFavorite(sticker: Sticker) {
        viewModelScope.launch { stickerLibrary.toggleFavorite(sticker) }
    }

    /** "Create sticker": cuts the subject out of [photo] and adds it to My stickers. */
    fun createSticker(photo: Uri) {
        viewModelScope.launch {
            val made = try {
                stickerMaker.fromPhoto(photo)?.let { stickerPacks.addCreated(it, emoji = "") }
            } catch (e: IOException) {
                SafeLogger.w(TAG, e) { "sticker not created" }
                null
            }
            if (made == null) _notices.tryEmit(R.string.chat_sticker_create_failed)
        }
    }

    private suspend fun sendAttachment(attachment: PreparedAttachment, replyTo: String?, threadRootId: String?, caption: String? = null) {
        val options = SendOptions(
            replyToMessageId = replyTo?.let(Ulid::parseOrNull),
            threadRootId = threadRootId?.let(Ulid::parseOrNull),
        )
        val result = messages.send(chatId, OutgoingContent.Media(listOf(attachment), caption), options)
        uploads.enqueue(result.pendingUploads)
    }

    /**
     * Sends the gallery selection as one album; the picker's read grants last while this screen is open. A single
     * video opens the trimmer first ([trimming]); the export is sent from [sendTrimmed].
     */
    fun sendGallery(selection: GallerySelection) {
        if (selection.uris.isEmpty()) return
        val hd = selection.quality != ImageSendQuality.STANDARD
        viewModelScope.launch {
            val single = selection.uris.singleOrNull()
            if (single != null && clips.isVideo(single)) {
                _trimming.value = TrimRequest(single, if (hd) VideoPreset.HD else VideoPreset.STANDARD, selection.caption)
            } else {
                if (!files.sendGallery(chatId, selection.uris, hd, selection.caption)) notifySendFailed()
            }
        }
    }

    private val _trimming = MutableStateFlow<TrimRequest?>(null)

    /** The video waiting in the trimmer, if any. */
    val trimming: StateFlow<TrimRequest?> = _trimming.asStateFlow()

    val trimmer: VideoTrimmer get() = clips.trimmer

    fun cancelTrim() {
        _trimming.value = null
    }

    fun sendTrimmed(result: TrimResult) {
        val caption = _trimming.value?.caption
        _trimming.value = null
        viewModelScope.launch { sendAttachment(clips.attachment(result), replyTo = null, threadRootId = null, caption) }
    }

    /** Sends picked files as documents, one message each. */
    fun sendDocuments(uris: List<Uri>) {
        if (uris.isEmpty()) return
        viewModelScope.launch { if (!files.sendDocuments(chatId, uris)) notifySendFailed() }
    }

    private fun notifySendFailed() {
        _notices.tryEmit(R.string.chat_attachment_failed)
    }

    override fun onCleared() {
        playback.release()
        recorder.release()
    }

    private companion object {
        const val TAG = "ChatMedia"
        const val STOP_TIMEOUT_MS = 5_000L
    }
}

/** A picked video waiting in the trimmer, exported at [preset] (HD when the gallery's HD toggle was on). */
@Immutable
data class TrimRequest(val uri: Uri, val preset: VideoPreset, val caption: String? = null)
