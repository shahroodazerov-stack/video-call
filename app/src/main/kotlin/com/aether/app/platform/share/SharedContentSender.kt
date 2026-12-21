package com.aether.app.platform.share

import android.content.Context
import android.net.Uri
import com.aether.core.common.dispatchers.AetherDispatchers
import com.aether.core.common.id.Ulid
import com.aether.core.common.log.SafeLogger
import com.aether.core.database.model.AttachmentKind
import com.aether.core.media.document.DocumentPreparer
import com.aether.core.media.image.ImageSendQuality
import com.aether.core.media.pipeline.OutgoingMediaPipeline
import com.aether.core.media.pipeline.PreparedVideo
import com.aether.core.media.storage.MediaWorkspace
import com.aether.core.media.transfer.upload.MediaUploadScheduler
import com.aether.core.media.video.VideoTranscodeRequest
import com.aether.core.sync.chat.ChatRepository
import com.aether.core.sync.chat.MessageRepository
import com.aether.core.sync.chat.OutgoingContent
import com.aether.core.sync.chat.PreparedAttachment
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.withContext

/** How a share reached its conversation. */
enum class ShareDelivery {
    /** Text only: placed in the composer as a draft so the user reviews it before sending. */
    DRAFT,

    /** Media (with the text as caption) queued in the outbox; uploads started. */
    SENT,

    /** Nothing could be read from the shared streams. */
    FAILED,
}

/**
 * Delivers a [SharedContent] to one chat through the same offline-first paths the composer uses: text becomes the
 * chat's draft (synced to linked devices), photos and videos are transcoded into one album message, any other file is
 * sent as a document. Every message is written to the database (and outbox) before its upload starts.
 */
@Singleton
class SharedContentSender @Inject constructor(
    @ApplicationContext private val context: Context,
    private val chats: ChatRepository,
    private val messages: MessageRepository,
    private val pipeline: OutgoingMediaPipeline,
    private val documents: DocumentPreparer,
    private val uploads: MediaUploadScheduler,
    private val workspace: MediaWorkspace,
    private val dispatchers: AetherDispatchers,
) {
    /**
     * [quality] applies to photos; [asDocuments] sends every item as a file exactly as picked (the composer's
     * Document action), even photos and videos.
     */
    suspend fun deliver(
        chatId: Ulid,
        content: SharedContent,
        quality: ImageSendQuality = ImageSendQuality.STANDARD,
        asDocuments: Boolean = false,
    ): ShareDelivery {
        if (content.items.isEmpty()) {
            val text = content.text ?: return ShareDelivery.FAILED
            chats.saveDraft(chatId, text, null)
            return ShareDelivery.DRAFT
        }
        val visualItems = if (asDocuments) emptyList() else content.items.filter { it.isImage || it.isVideo }
        val visual = visualItems.mapNotNull { prepareVisual(it, quality) }
        val files = (content.items - visualItems.toSet()).mapNotNull { prepareDocument(it) }
        if (visual.isEmpty() && files.isEmpty()) return ShareDelivery.FAILED
        var caption = content.text
        if (visual.isNotEmpty()) {
            send(chatId, OutgoingContent.Media(visual, caption))
            caption = null
        }
        files.forEach { file ->
            send(chatId, OutgoingContent.Media(listOf(file), caption))
            caption = null
        }
        return ShareDelivery.SENT
    }

    /** Sends a recorded round video note (already encoded to the 360×360 circle format). */
    suspend fun deliverVideoCircle(chatId: Ulid, circle: PreparedVideo) {
        val attachment = PreparedAttachment(
            kind = AttachmentKind.VIDEO_CIRCLE,
            mimeType = circle.video.mimeType,
            localPath = circle.video.file.absolutePath,
            sizeBytes = circle.video.file.length(),
            width = circle.video.width,
            height = circle.video.height,
            durationMs = circle.video.durationMs,
            thumbHash = circle.placeholder.thumbHash,
        )
        send(chatId, OutgoingContent.Media(listOf(attachment), null))
    }

    private suspend fun send(chatId: Ulid, content: OutgoingContent.Media) {
        val result = messages.send(chatId, content)
        result.pendingUploads.forEach { uploads.enqueue(it) }
    }

    private suspend fun prepareVisual(item: SharedItem, quality: ImageSendQuality): PreparedAttachment? = guarded(item) { uri ->
        if (item.isImage) {
            val image = pipeline.prepareImage(uri, quality, item.mimeType)
            PreparedAttachment(
                kind = AttachmentKind.IMAGE,
                mimeType = image.main.mimeType,
                localPath = image.main.file.absolutePath,
                sizeBytes = image.main.sizeBytes,
                width = image.main.width,
                height = image.main.height,
                thumbHash = image.placeholder.thumbHash,
                microPreviewPath = image.microPreview.file.absolutePath,
            )
        } else {
            val video = pipeline.prepareVideo(VideoTranscodeRequest(uri))
            PreparedAttachment(
                kind = AttachmentKind.VIDEO,
                mimeType = video.video.mimeType,
                localPath = video.video.file.absolutePath,
                sizeBytes = video.video.file.length(),
                width = video.video.width,
                height = video.video.height,
                durationMs = video.video.durationMs,
                thumbHash = video.placeholder.thumbHash,
            )
        }
    }

    private suspend fun prepareDocument(item: SharedItem): PreparedAttachment? = guarded(item) { uri ->
        val document = documents.prepare(uri)
        PreparedAttachment(
            kind = AttachmentKind.DOCUMENT,
            mimeType = document.info.mimeType,
            localPath = document.file.absolutePath,
            sizeBytes = document.info.sizeBytes,
            durationMs = document.info.durationMs,
            fileName = document.info.fileName,
            pageCount = document.info.pageCount,
        )
    }

    /** Opens only other apps' content URIs, or captures the in-app camera wrote to scratch storage; never other paths. */
    private suspend fun guarded(item: SharedItem, prepare: suspend (Uri) -> PreparedAttachment): PreparedAttachment? {
        val uri = Uri.parse(item.uri)
        if (!isReadable(uri)) {
            SafeLogger.w(TAG) { "rejected a shared stream outside the allowed locations" }
            return null
        }
        return try {
            prepare(uri)
        } catch (e: IOException) {
            SafeLogger.w(TAG, e) { "shared stream could not be prepared" }
            null
        } catch (e: SecurityException) {
            SafeLogger.w(TAG, e) { "read grant for a shared stream expired" }
            null
        } catch (e: IllegalArgumentException) {
            SafeLogger.w(TAG, e) { "shared stream is not decodable" }
            null
        }
    }

    private suspend fun isReadable(uri: Uri): Boolean = when (uri.scheme) {
        "content" -> uri.authority != null && !uri.authority.orEmpty().startsWith(context.packageName)
        "file" -> withContext(dispatchers.io) {
            val path = uri.path ?: return@withContext false
            File(path).canonicalFile.startsWith(workspace.scratchDir.canonicalFile)
        }
        else -> false
    }

    private companion object {
        const val TAG = "ShareSender"
    }
}
