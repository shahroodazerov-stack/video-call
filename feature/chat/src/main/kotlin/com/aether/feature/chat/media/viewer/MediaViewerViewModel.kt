package com.aether.feature.chat.media.viewer

import android.net.Uri
import androidx.compose.runtime.Immutable
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.aether.core.common.dispatchers.AetherDispatchers
import com.aether.core.common.id.Ulid
import com.aether.core.database.dao.AttachmentDao
import com.aether.core.database.entity.AttachmentEntity
import com.aether.core.database.model.AttachmentKind
import com.aether.core.database.model.TransferState
import com.aether.core.designsystem.placeholder.ThumbHashBytes
import com.aether.core.media.album.AlbumItem
import com.aether.core.media.document.DocumentInfo
import com.aether.core.media.document.DocumentPreparer
import com.aether.core.media.pip.FloatingPlayerController
import com.aether.core.media.thumbnail.ThumbnailLoader
import com.aether.core.media.transfer.download.EncryptedMediaUris
import com.aether.core.media.transfer.download.MediaDownloadScheduler
import com.aether.core.media.transfer.download.ResumableMediaDownloader
import dagger.hilt.android.lifecycle.HiltViewModel
import java.io.File
import javax.inject.Inject
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** What the viewer shows for one message. */
@Immutable
sealed interface MediaViewerState {
    data object Loading : MediaViewerState

    /** The message has no viewable attachment any more (deleted, expired or revoked). */
    data object Missing : MediaViewerState

    data class Visual(val items: ImmutableList<AlbumItem>) : MediaViewerState

    /** [file] and [info] are null until the download finishes; [progress] is 0..1 while it runs. */
    data class Document(val name: String, val file: File?, val info: DocumentInfo?, val progress: Float?) : MediaViewerState
}

/** The suggested file name and type for "save as". */
data class ExportRequest(val name: String, val mimeType: String)

/**
 * Backs [AetherDestination.MediaViewer][com.aether.core.common.navigation.AetherDestination.MediaViewer]: photos,
 * videos and GIFs of a message as a zoomable pager, documents as an in-app preview. Attachments not on disk yet are
 * downloaded on open; the screen follows the database, so it fills in as the files arrive.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class MediaViewerViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    private val attachments: AttachmentDao,
    private val documents: DocumentPreparer,
    private val downloads: MediaDownloadScheduler,
    private val floating: FloatingPlayerController,
    val thumbnails: ThumbnailLoader,
    val dispatchers: AetherDispatchers,
    private val exporter: MediaExporter,
) : ViewModel() {
    private val chatId: String = requireNotNull(savedStateHandle.get<String>(ARG_CHAT_ID)) { "chatId argument missing" }
    private val messageId: Ulid = Ulid.parse(requireNotNull(savedStateHandle.get<String>(ARG_MESSAGE_ID)) { "messageId argument missing" })
    private var visual: List<AttachmentEntity> = emptyList()

    /** The album item the user tapped. */
    val initialIndex: Int = savedStateHandle.get<Int>(ARG_INDEX) ?: 0

    val state: StateFlow<MediaViewerState> = attachments.observeForMessage(messageId)
        .mapLatest(::stateOf)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), MediaViewerState.Loading)

    init {
        viewModelScope.launch {
            attachments.observeForMessage(messageId).first()
                .filter { it.localPath == null && it.remoteId != null && it.transferState != TransferState.DOWNLOADING }
                .forEach { downloads.enqueue(it.id) }
        }
    }

    /** What to call the saved copy of album item [index] (0 for a document); null until it is on disk. */
    suspend fun exportRequest(index: Int): ExportRequest? {
        val entity = entityAt(index) ?: return null
        if (entity.localPath == null) return null
        val name = entity.fileName
            ?: ("aether-" + entity.id + ResumableMediaDownloader.extensionFor(entity.mimeType))
        return ExportRequest(name, entity.mimeType)
    }

    suspend fun save(index: Int, target: Uri): Boolean {
        val path = entityAt(index)?.localPath ?: return false
        return exporter.export(File(path), target)
    }

    private suspend fun entityAt(index: Int): AttachmentEntity? = visual.getOrNull(index)
        ?: attachments.observeForMessage(messageId).first().minByOrNull { it.position }.takeIf { visual.isEmpty() }

    /** Plays a video in the floating player (it keeps playing over the chat once the viewer closes). */
    fun playVideo(index: Int) {
        val entity = visual.getOrNull(index) ?: return
        val uri = entity.localPath?.let { Uri.fromFile(File(it)) } ?: EncryptedMediaUris.forAttachment(entity.id)
        floating.popOut(uri, sourceKey = "$chatId/$messageId", aspect = aspectOf(entity))
    }

    private suspend fun stateOf(list: List<AttachmentEntity>): MediaViewerState {
        val sorted = list.sortedBy { it.position }
        visual = sorted.filter { it.kind in VISUAL }
        if (visual.isNotEmpty()) return MediaViewerState.Visual(visual.map(::albumItem).toImmutableList())
        val doc = sorted.firstOrNull() ?: return MediaViewerState.Missing
        val name = doc.fileName ?: doc.id.toString()
        val file = withContext(dispatchers.io) { doc.localPath?.let(::File)?.takeIf { it.isFile } }
        val info = file?.let { documents.inspect(it, name, doc.mimeType) }
        return MediaViewerState.Document(name, file, info, downloadProgress(doc))
    }

    private fun albumItem(a: AttachmentEntity) = AlbumItem(
        key = a.id.toString(),
        aspectRatio = aspectOf(a),
        isVideo = a.kind == AttachmentKind.VIDEO || a.kind == AttachmentKind.VIDEO_CIRCLE || a.mimeType.startsWith("video/"),
        localUri = a.localPath?.let { Uri.fromFile(File(it)) },
        thumbHash = a.thumbHash?.let { ThumbHashBytes(it.toByteArray()) },
        durationMs = a.durationMs ?: 0,
        progress = downloadProgress(a),
    )

    private fun downloadProgress(a: AttachmentEntity): Float? {
        if (a.transferState != TransferState.DOWNLOADING || a.sizeBytes <= 0) return null
        return (a.transferredBytes.toFloat() / a.sizeBytes).coerceIn(0f, 1f)
    }

    private fun aspectOf(a: AttachmentEntity): Float {
        val w = a.width ?: 0
        val h = a.height ?: 0
        return if (w > 0 && h > 0) w.toFloat() / h else 1f
    }

    companion object {
        const val ARG_CHAT_ID = "chatId"
        const val ARG_MESSAGE_ID = "messageId"
        const val ARG_INDEX = "index"
        private const val STOP_TIMEOUT_MS = 5_000L
        private val VISUAL = setOf(
            AttachmentKind.IMAGE,
            AttachmentKind.VIDEO,
            AttachmentKind.VIDEO_CIRCLE,
            AttachmentKind.GIF,
            AttachmentKind.STICKER,
        )
    }
}
