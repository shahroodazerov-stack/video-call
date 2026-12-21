package com.aether.feature.chat.media

import android.content.Context
import android.net.Uri
import com.aether.core.common.dispatchers.AetherDispatchers
import com.aether.core.database.model.AttachmentKind
import com.aether.core.media.trim.TrimResult
import com.aether.core.media.trim.VideoTrimmer
import com.aether.core.sync.chat.PreparedAttachment
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import kotlinx.coroutines.withContext

/**
 * A single video picked from the chat gallery goes through the trimmer before it is sent. The trimmer exports either
 * a re-encoded clip (sent as a video) or a looping GIF / animated WebP (sent as a GIF).
 */
class TrimmedClips @Inject constructor(
    @ApplicationContext private val context: Context,
    val trimmer: VideoTrimmer,
    private val dispatchers: AetherDispatchers,
) {
    suspend fun isVideo(uri: Uri): Boolean = withContext(dispatchers.io) {
        context.contentResolver.getType(uri)?.startsWith(VIDEO_PREFIX) == true
    }

    suspend fun attachment(result: TrimResult): PreparedAttachment = withContext(dispatchers.io) { attachmentOf(result) }

    companion object {
        private const val VIDEO_PREFIX = "video/"

        internal fun attachmentOf(result: TrimResult): PreparedAttachment = when (result) {
            is TrimResult.Video -> {
                val video = result.prepared.video
                PreparedAttachment(
                    kind = AttachmentKind.VIDEO,
                    mimeType = video.mimeType,
                    localPath = video.file.absolutePath,
                    sizeBytes = video.file.length(),
                    width = video.width,
                    height = video.height,
                    durationMs = video.durationMs,
                    thumbHash = result.prepared.placeholder.thumbHash,
                )
            }
            is TrimResult.Animation -> PreparedAttachment(
                kind = AttachmentKind.GIF,
                mimeType = result.mimeType,
                localPath = result.file.absolutePath,
                sizeBytes = result.file.length(),
                width = result.width.takeIf { it > 0 },
                height = result.height.takeIf { it > 0 },
            )
        }
    }
}
