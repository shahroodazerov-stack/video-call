package com.aether.core.media.trim

import android.graphics.Bitmap
import android.net.Uri
import android.view.TextureView
import androidx.annotation.OptIn
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import com.aether.core.common.log.SafeLogger
import com.aether.core.designsystem.controls.AetherButton
import com.aether.core.designsystem.controls.OverlayNote
import com.aether.core.designsystem.matter.MatterShape
import com.aether.core.designsystem.matter.drawMatter
import com.aether.core.designsystem.matter.rememberStudioLight
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.media.R
import com.aether.core.media.ui.MediaChip
import com.aether.core.media.video.VideoInfo
import com.aether.core.media.video.VideoPreset
import com.aether.core.media.voice.formatVoiceDuration
import java.io.IOException
import kotlin.math.abs
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Video trimmer: looping preview of the selected range, filmstrip timeline with frame-snapped start/end handles,
 * mute toggle, Video / GIF / WebP-loop output switch and a live estimated-size badge. [onDone] receives the export.
 */
@OptIn(UnstableApi::class)
@Composable
fun VideoTrimmerScreen(
    source: Uri,
    trimmer: VideoTrimmer,
    preset: VideoPreset,
    onDone: (TrimResult) -> Unit,
    modifier: Modifier = Modifier,
    maxLengthMs: Long? = null,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val info by produceState<VideoInfo?>(null, source) {
        value = try {
            trimmer.info(source)
        } catch (e: IOException) {
            SafeLogger.w(TAG, e) { "unreadable video" }
            null
        }
    }
    val fps by produceState(0f, source) { value = trimmer.frameRate(source) }
    val strip by produceState<List<Bitmap?>>(emptyList(), source) { value = trimmer.filmstrip(source, FILMSTRIP_FRAMES) }
    val video = info ?: return
    var range by remember(video, fps) { mutableStateOf(TrimRange.full(video.durationMs, fps)) }
    var mute by remember { mutableStateOf(!video.hasAudio) }
    var output by remember { mutableStateOf(TrimOutput.VIDEO) }
    var exporting by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val player = remember(source) {
        ExoPlayer.Builder(context).build().apply {
            setMediaItem(MediaItem.fromUri(source))
            repeatMode = Player.REPEAT_MODE_OFF
            prepare()
            playWhenReady = true
        }
    }
    DisposableEffect(player) { onDispose { player.release() } }
    LaunchedEffect(player, mute, output) { player.volume = if (mute || output != TrimOutput.VIDEO) 0f else 1f }
    LaunchedEffect(player, range) {
        player.seekTo(range.startMs)
        while (true) {
            if (player.currentPosition >= range.endMs || player.playbackState == Player.STATE_ENDED) {
                player.seekTo(range.startMs)
                player.play()
            }
            delay(LOOP_POLL_MS)
        }
    }
    val estimate = TrimEstimator.estimate(output, range, preset, mute, video.displayWidth, video.displayHeight)
    val colors = AetherTheme.colors

    Column(modifier.fillMaxSize().background(colors.canvas).padding(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
            AndroidView(
                factory = { TextureView(it).also(player::setVideoTextureView) },
                modifier = Modifier.aspectRatio(video.displayWidth.toFloat() / video.displayHeight).clip(RoundedCornerShape(22.dp)),
            )
            OverlayNote(
                "${formatVoiceDuration(range.lengthMs)} · ${formatApproxBytes(estimate)}",
                Modifier.align(Alignment.TopEnd).padding(10.dp),
            )
        }
        Timeline(
            strip,
            range,
            onStart = { range = range.withStart(it, maxLengthMs) },
            onEnd = { range = range.withEnd(it, maxLengthMs) },
        )
        if (failed) {
            Text(
                stringResource(R.string.media_trim_failed),
                style = AetherTheme.typography.label,
                color = colors.error,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
        // Four choices are wider than a small phone, so they scroll; the way out keeps a line of its own.
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (video.hasAudio && output == TrimOutput.VIDEO) {
                val sound = stringResource(if (mute) R.string.media_trim_mute else R.string.media_trim_unmute)
                MediaChip(sound, mute, choice = true) { mute = !mute }
            }
            TrimOutput.entries.forEach { o -> MediaChip(stringResource(o.label()), output == o, choice = true) { output = o } }
        }
        AetherButton(
            text = stringResource(if (exporting) R.string.media_trim_exporting else R.string.media_trim_done),
            onClick = {
                if (exporting) return@AetherButton
                exporting = true
                failed = false
                player.pause()
                scope.launch {
                    try {
                        onDone(trimmer.export(source, range, output, mute, preset))
                    } catch (e: IOException) {
                        SafeLogger.w(TAG, e) { "trim export failed" }
                        failed = true
                    } finally {
                        exporting = false
                    }
                }
            },
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun Timeline(strip: List<Bitmap?>, range: TrimRange, onStart: (Float) -> Unit, onEnd: (Float) -> Unit) {
    val startLabel = stringResource(R.string.media_trim_start_handle)
    val endLabel = stringResource(R.string.media_trim_end_handle)
    val frame = AetherTheme.matter.mine
    val grip = AetherTheme.colors.onOutgoingBubble
    val light = rememberStudioLight()
    val current by rememberUpdatedState(range)
    // The range is reset when the frame rate arrives, so the running gesture must call the latest callbacks.
    val currentOnStart by rememberUpdatedState(onStart)
    val currentOnEnd by rememberUpdatedState(onEnd)
    BoxWithConstraints(Modifier.fillMaxWidth().height(68.dp)) {
        val widthPx = constraints.maxWidth.toFloat()
        Row(Modifier.fillMaxSize().padding(vertical = 5.dp).clip(RoundedCornerShape(16.dp))) {
            strip.forEach { still ->
                Box(Modifier.weight(1f).fillMaxHeight().background(AetherTheme.colors.surfaceGlass)) {
                    if (still != null) {
                        Image(still.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                    }
                }
            }
        }
        Canvas(
            Modifier
                .fillMaxSize()
                .testTag(TIMELINE_TAG)
                .pointerInput(widthPx) {
                    var grabbingStart = true
                    detectHorizontalDragGestures(
                        onDragStart = { o ->
                            val f = o.x / widthPx
                            grabbingStart = abs(f - current.startFraction) <= abs(f - current.endFraction)
                        },
                    ) { change, _ ->
                        change.consume()
                        val f = (change.position.x / widthPx).coerceIn(0f, 1f)
                        if (grabbingStart) currentOnStart(f) else currentOnEnd(f)
                    }
                },
        ) {
            val l = range.startFraction * size.width
            val r = range.endFraction * size.width
            val dim = Color.Black.copy(alpha = DIM_ALPHA)
            val pad = 5.dp.toPx()
            val band = size.height - pad * 2f
            drawRect(dim, Offset(0f, pad), Size(l, band))
            drawRect(dim, Offset(r, pad), Size(size.width - r, band))
            val handle = HANDLE_WIDTH.toPx()
            listOf(l, r - handle).forEach { x ->
                drawMatter(frame, MatterShape.Capsule, light, Offset(x, 0f), Size(handle, size.height))
                val nick = Size(2.dp.toPx(), 16.dp.toPx())
                drawRoundRect(
                    grip.copy(alpha = GRIP_ALPHA),
                    Offset(x + (handle - nick.width) / 2f, (size.height - nick.height) / 2f),
                    nick,
                    CornerRadius(nick.width),
                )
            }
        }
        Row(Modifier.fillMaxSize()) {
            Box(Modifier.weight(1f).fillMaxHeight().handle(startLabel, range.startFraction, range.startMs, onStart))
            Box(Modifier.weight(1f).fillMaxHeight().handle(endLabel, range.endFraction, range.endMs, onEnd))
        }
    }
}

/** One trim handle as a slider for screen readers and switches; touches go through to the timeline underneath. */
private fun Modifier.handle(label: String, fraction: Float, atMs: Long, onMove: (Float) -> Unit): Modifier = semantics {
    contentDescription = label
    stateDescription = formatVoiceDuration(atMs)
    progressBarRangeInfo = ProgressBarRangeInfo(fraction, 0f..1f)
    setProgress { target ->
        onMove(target.coerceIn(0f, 1f))
        true
    }
}

private fun TrimOutput.label(): Int = when (this) {
    TrimOutput.VIDEO -> R.string.media_trim_video
    TrimOutput.GIF -> R.string.media_trim_gif
    TrimOutput.WEBP -> R.string.media_trim_webp
}

private const val TAG = "TrimmerScreen"
internal const val TIMELINE_TAG = "trim-timeline"
private const val FILMSTRIP_FRAMES = 10
private const val LOOP_POLL_MS = 40L
private const val DIM_ALPHA = 0.55f
private const val GRIP_ALPHA = 0.5f
private val HANDLE_WIDTH = 18.dp
