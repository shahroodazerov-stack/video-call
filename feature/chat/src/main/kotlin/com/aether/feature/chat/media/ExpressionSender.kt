package com.aether.feature.chat.media

import android.graphics.BitmapFactory
import com.aether.core.common.dispatchers.AetherDispatchers
import com.aether.core.database.model.AttachmentKind
import com.aether.core.media.sticker.GifResult
import com.aether.core.media.sticker.GifSearchClient
import com.aether.core.media.sticker.Sticker
import com.aether.core.media.sticker.StickerFormat
import com.aether.core.media.storage.MediaWorkspace
import com.aether.core.sync.chat.PreparedAttachment
import java.io.File
import javax.inject.Inject
import kotlinx.coroutines.withContext

/**
 * Turns a drawer pick into an attachment ready for the E2EE media pipeline. The file is copied into the outgoing
 * workspace first, so deleting a sticker pack or evicting the GIF cache never breaks a queued or sent message.
 */
class ExpressionSender @Inject constructor(
    private val gifs: GifSearchClient,
    private val workspace: MediaWorkspace,
    private val dispatchers: AetherDispatchers,
) {
    suspend fun sticker(sticker: Sticker): PreparedAttachment = withContext(dispatchers.io) {
        val copy = copyOut(sticker.file, sticker.format.extension)
        val (width, height) = if (sticker.format == StickerFormat.WEBP) bounds(copy) else 0 to 0
        PreparedAttachment(
            kind = AttachmentKind.STICKER,
            mimeType = sticker.format.mimeType,
            localPath = copy.absolutePath,
            sizeBytes = copy.length(),
            width = width.takeIf { it > 0 },
            height = height.takeIf { it > 0 },
        )
    }

    suspend fun gif(gif: GifResult): PreparedAttachment {
        val downloaded = gifs.download(gif)
        return withContext(dispatchers.io) {
            val extension = if (gif.sendMimeType == MP4) "mp4" else "gif"
            val copy = copyOut(downloaded, extension)
            val (width, height) = if (extension == "gif") bounds(copy) else gif.previewWidth to gif.previewHeight
            PreparedAttachment(
                kind = AttachmentKind.GIF,
                mimeType = gif.sendMimeType,
                localPath = copy.absolutePath,
                sizeBytes = copy.length(),
                width = width.takeIf { it > 0 },
                height = height.takeIf { it > 0 },
            )
        }
    }

    private fun copyOut(source: File, extension: String): File {
        val target = workspace.newOutgoingFile(extension)
        source.copyTo(target, overwrite = true)
        return target
    }

    private fun bounds(file: File): Pair<Int, Int> {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, options)
        return options.outWidth to options.outHeight
    }

    private companion object {
        const val MP4 = "video/mp4"
    }
}

/** Format of a received sticker file, from its name or, for downloads stored without one, its MIME type. */
fun stickerFormatOf(path: String, mimeType: String): StickerFormat =
    StickerFormat.forFile(path) ?: StickerFormat.entries.firstOrNull { it.mimeType == mimeType } ?: StickerFormat.WEBP
