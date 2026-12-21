package com.aether.feature.chat.media

import android.net.Uri
import androidx.compose.runtime.Stable
import androidx.compose.runtime.staticCompositionLocalOf
import com.aether.core.designsystem.audio.PlaybackSpeed
import com.aether.core.media.playback.AetherMediaDataSource
import com.aether.core.media.playback.VoicePlaybackState
import com.aether.core.media.sticker.StickerImageLoader
import com.aether.core.media.thumbnail.ThumbnailLoader
import com.aether.feature.chat.model.MessageUiModel
import kotlinx.coroutines.flow.StateFlow

/**
 * Media services the bubbles use (voice playback, encrypted streaming, thumbnails, downloads). Provided by the
 * conversation route; absent in previews and screenshot tests, where bubbles render their static placeholders.
 */
@Stable
interface ChatMediaHost {
    val voiceState: StateFlow<VoicePlaybackState>
    val dataSourceFactory: AetherMediaDataSource.Factory
    val thumbnails: ThumbnailLoader

    /** Plays [message]'s voice note followed by the consecutive voice notes in [run] (oldest first). */
    fun playVoice(message: MessageUiModel, run: List<MessageUiModel>)

    fun togglePlayPause()

    fun seekVoice(fraction: Float)

    fun setSpeed(speed: PlaybackSpeed)

    /** Starts (or resumes) the download of an attachment that is not on disk yet. */
    fun download(attachmentId: String)

    /** Playable URI of an attachment: the decrypted local file, or the encrypted streaming URI. */
    fun uriOf(attachmentId: String, localPath: String?): Uri

    /** Animated WebP/Lottie renderer for sticker bubbles; null falls back to a still image. */
    val stickerImages: StickerImageLoader? get() = null

    /** Voice notes being transcribed on the device, by attachment id; null where transcription is not offered. */
    val transcriptions: StateFlow<Map<String, TranscriptionStatus>>? get() = null

    /** Transcribes a downloaded voice note; [allowDownload] confirms the one-time speech-model download. */
    fun transcribe(attachmentId: String, allowDownload: Boolean) = Unit

    /**
     * Renders (once, on the device) the map preview of a location message that arrived without one; the message row
     * updates when it is stored.
     */
    fun renderLocationPreview(messageId: String) = Unit
}

val LocalChatMediaHost = staticCompositionLocalOf<ChatMediaHost?> { null }
