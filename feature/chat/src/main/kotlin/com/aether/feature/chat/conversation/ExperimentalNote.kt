package com.aether.feature.chat.conversation

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.aether.core.designsystem.controls.AetherTextButton
import com.aether.core.media.voice.LowRateVoice
import com.aether.feature.chat.R
import com.aether.feature.chat.media.ChatMediaViewModel
import com.aether.feature.chat.media.LocalChatMediaHost
import com.aether.feature.chat.model.AttachmentUi
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

@Composable
internal fun ExperimentalNote(media: ChatMediaViewModel, reply: String?, close: () -> Unit) {
    val note = media.recorder.reviewedNote() ?: return
    if (note.durationMs > 60_000) return
    val scope = rememberCoroutineScope()
    var data by remember(note) { mutableStateOf<ByteArray?>(null) }
    var sending by remember(note) { mutableStateOf(false) }
    var failed by remember(note) { mutableStateOf(false) }
    LaunchedEffect(note) {
        if (withContext(Dispatchers.IO) { LowRateVoice.available }) {
            try {
                data = withContext(Dispatchers.IO) { LowRateVoice.encode(note.file, LowRateVoice.Mode.LOW) }
                failed = data == null
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                failed = true
            }
        }
    }
    if (failed) PanelText(stringResource(R.string.note_unavailable))
    data?.let { bytes ->
        PanelText(stringResource(R.string.note_warning, bytes.size))
        PlayNote { bytes }
        AetherTextButton(
            enabled = !sending,
            onClick = {
                sending = true
                scope.launch {
                    try {
                        if (media.sendExperimental(note, bytes, reply)) close() else failed = true
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        failed = true
                    } finally {
                        sending = false
                    }
                }
            },
        ) { Text(stringResource(R.string.note_send)) }
    }
}

@Composable
internal fun NoteDocument(attachment: AttachmentUi) {
    val host = LocalChatMediaHost.current
    val path = attachment.localPath
    Column {
        PanelText(stringResource(R.string.note_label))
        if (path == null) {
            AetherTextButton(onClick = { host?.download(attachment.id) }) { Text(stringResource(R.string.note_download)) }
        } else {
            PlayNote {
                File(path).inputStream().use { input ->
                    val buffer = ByteArray(LowRateVoice.MAX_BYTES + 1)
                    var count = 0
                    while (count < buffer.size) {
                        val n = input.read(buffer, count, buffer.size - count)
                        if (n < 0) break
                        count += n
                    }
                    buffer.copyOf(count)
                }
            }
        }
    }
}

@Composable
private fun PlayNote(read: () -> ByteArray) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var job by remember { mutableStateOf<Job?>(null) }
    var failed by remember { mutableStateOf(false) }
    AetherTextButton(
        onClick = {
            if (job != null) {
                job?.cancel()
            } else {
                job = scope.launch {
                    failed = false
                    try {
                        withContext(Dispatchers.IO) {
                            playExperimentalNote(context, checkNotNull(LowRateVoice.decode(read())))
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        failed = true
                    } finally {
                        job = null
                    }
                }
            }
        },
    ) { Text(stringResource(if (job == null) R.string.note_play else R.string.note_stop)) }
    if (failed) PanelText(stringResource(R.string.note_unavailable))
}

/** Playback of already verified, decoded low-rate notes. */
suspend fun playExperimentalNote(context: Context, samples: ShortArray) = coroutineScope {
    require(samples.size in 1..480_000)
    val manager = checkNotNull(context.getSystemService(AudioManager::class.java))
    val attrs = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
    val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
        .setAudioAttributes(attrs).setOnAudioFocusChangeListener { if (it < 0) cancel() }.build()
    check(manager.requestAudioFocus(focus) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
    try {
        val format = AudioFormat.Builder().setSampleRate(8_000).setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build()
        val track = AudioTrack.Builder().setAudioAttributes(attrs).setAudioFormat(format)
            .setBufferSizeInBytes(samples.size * 2).setTransferMode(AudioTrack.MODE_STATIC).build()
        try {
            check(track.write(samples, 0, samples.size) == samples.size)
            track.play()
            withTimeout(65_000) { while (track.playbackHeadPosition < samples.size) delay(50) }
        } finally {
            track.release()
        }
    } finally {
        manager.abandonAudioFocusRequest(focus)
    }
}
