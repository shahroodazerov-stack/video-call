package com.aether.core.media.document

import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import androidx.annotation.OptIn
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import com.aether.core.common.dispatchers.AetherDispatchers
import com.aether.core.common.log.SafeLogger
import com.aether.core.designsystem.bubble.BubbleInk
import com.aether.core.designsystem.bubble.LocalBubbleInk
import com.aether.core.designsystem.bubble.bubbleInset
import com.aether.core.designsystem.controls.AetherRing
import com.aether.core.designsystem.controls.AetherSlider
import com.aether.core.designsystem.controls.OverlayPebble
import com.aether.core.designsystem.controls.PebbleStyle
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.matter.Give
import com.aether.core.designsystem.matter.MatterShape
import com.aether.core.designsystem.matter.squish
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.media.R
import com.aether.core.media.voice.formatVoiceDuration
import java.io.File
import java.io.IOException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** A file in a message: its kind on a small slab, or a ring while it travels; its name, size and pages. */
@Composable
fun DocumentBubble(model: DocumentBubbleModel, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val colors = AetherTheme.colors
    val ink = LocalBubbleInk.current ?: BubbleInk(colors.ink, colors.inkSecondary)
    val resources = LocalContext.current.resources
    val label = stringResource(R.string.media_doc_open)
    Row(
        modifier
            .squish(give = Give.Stiff)
            .clickable(remember { MutableInteractionSource() }, indication = null, onClick = onClick)
            .semantics { contentDescription = "$label ${model.info.fileName}" }
            .padding(start = 9.dp, end = 14.dp, top = 9.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(Modifier.size(52.dp).bubbleInset(ink, BadgeShape), contentAlignment = Alignment.Center) {
            val transferring = model.transfer == DocumentTransfer.UPLOADING || model.transfer == DocumentTransfer.DOWNLOADING
            if (transferring) {
                AetherRing(model.progress, Modifier.size(34.dp), color = ink.primary)
            } else {
                Text(model.info.kind.label, style = AetherTheme.typography.labelSmall, color = ink.primary, maxLines = 1)
            }
        }
        Column(Modifier.weight(1f, fill = false)) {
            Text(
                model.info.fileName,
                style = AetherTheme.typography.bodyEmphasis,
                color = ink.primary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                model.subtitle { n -> resources.getQuantityString(R.plurals.media_doc_pages, n, n) },
                style = AetherTheme.typography.caption,
                color = ink.secondary,
            )
        }
    }
}

/** Full-screen inline preview for PDFs, text/code and audio tracks. */
@Composable
fun DocumentPreview(file: File, info: DocumentInfo, dispatchers: AetherDispatchers, modifier: Modifier = Modifier) {
    when (info.kind) {
        DocumentKind.PDF -> PdfPreview(file, dispatchers, modifier)
        DocumentKind.TEXT, DocumentKind.CODE -> TextPreviewPane(file, info, dispatchers, modifier)
        DocumentKind.AUDIO -> AudioTrackPreview(file, info, dispatchers, modifier)
        else -> Message(stringResource(R.string.media_doc_unreadable), modifier)
    }
}

@Composable
private fun PdfPreview(file: File, dispatchers: AetherDispatchers, modifier: Modifier) {
    val renderer by produceState<PdfPageRenderer?>(null, file) {
        value = try {
            withContext(dispatchers.io) { PdfPageRenderer(file, dispatchers) }
        } catch (e: IOException) {
            SafeLogger.w(TAG, e) { "pdf preview failed" }
            null
        }
    }
    DisposableEffect(renderer) { onDispose { renderer?.close() } }
    val pdf = renderer
    if (pdf == null) {
        Message(stringResource(R.string.media_doc_unreadable), modifier)
        return
    }
    BoxWithConstraints(modifier.fillMaxSize().background(AetherTheme.colors.canvas)) {
        val widthPx = with(LocalDensity.current) { maxWidth.roundToPx() }
        LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(pdf.pageCount) { index ->
                val page by produceState<Bitmap?>(null, pdf, index, widthPx) { value = pdf.render(index, widthPx) }
                val bitmap = page
                if (bitmap != null) {
                    Image(bitmap.asImageBitmap(), null, Modifier.fillMaxWidth(), contentScale = ContentScale.FillWidth)
                } else {
                    Box(Modifier.fillMaxWidth().aspectRatio(A4_RATIO).background(AetherTheme.colors.surface))
                }
            }
        }
    }
}

@Composable
private fun TextPreviewPane(file: File, info: DocumentInfo, dispatchers: AetherDispatchers, modifier: Modifier) {
    val preview by produceState<TextPreview?>(null, file) {
        value = try {
            withContext(dispatchers.io) { TextPreviewLoader.load(file) }
        } catch (e: IOException) {
            SafeLogger.w(TAG, e) { "text preview failed" }
            null
        }
    }
    val text = preview
    when {
        text == null -> Message(stringResource(R.string.media_doc_unreadable), modifier)
        text.isBinary -> Message(stringResource(R.string.media_doc_binary), modifier)
        else -> {
            val colors = AetherTheme.colors
            val palette = CodePalette(colors.tickRead, colors.online, colors.inkTertiary, colors.alert)
            val comments = remember(info.fileName) { CodeHighlighter.lineCommentsFor(info.fileName) }
            val gutter = text.lines.size.toString().length
            LazyColumn(modifier.fillMaxSize().background(colors.canvas).horizontalScroll(rememberScrollState()).padding(8.dp)) {
                itemsIndexed(text.lines) { i, line ->
                    Row {
                        Text(
                            (i + 1).toString().padStart(gutter),
                            fontFamily = FontFamily.Monospace,
                            fontSize = CODE_SIZE.sp,
                            color = colors.inkTertiary,
                            modifier = Modifier.padding(end = 12.dp),
                        )
                        val styled = if (info.kind == DocumentKind.CODE) CodeHighlighter.highlight(line, palette, comments) else null
                        if (styled != null) {
                            Text(styled, fontFamily = FontFamily.Monospace, fontSize = CODE_SIZE.sp, color = colors.ink, softWrap = false)
                        } else {
                            Text(line, fontFamily = FontFamily.Monospace, fontSize = CODE_SIZE.sp, color = colors.ink, softWrap = false)
                        }
                    }
                }
                if (text.truncated) {
                    item {
                        Text(stringResource(R.string.media_doc_truncated), color = colors.inkSecondary, modifier = Modifier.padding(8.dp))
                    }
                }
            }
        }
    }
}

@OptIn(UnstableApi::class)
@Composable
private fun AudioTrackPreview(file: File, info: DocumentInfo, dispatchers: AetherDispatchers, modifier: Modifier) {
    val context = LocalContext.current
    val tags by produceState(Pair<String?, String?>(null, null), file) { value = withContext(dispatchers.io) { readTags(file) } }
    val player = remember(file) {
        ExoPlayer.Builder(context).build().apply {
            setMediaItem(MediaItem.fromUri(android.net.Uri.fromFile(file)))
            prepare()
        }
    }
    DisposableEffect(player) { onDispose { player.release() } }
    var playing by remember { mutableStateOf(false) }
    var position by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(player) {
        while (true) {
            playing = player.isPlaying
            val d = player.duration.takeIf { it > 0 } ?: info.durationMs ?: 0
            position = if (d > 0) player.currentPosition.toFloat() / d else 0f
            delay(POLL_MS)
        }
    }
    val colors = AetherTheme.colors
    Column(
        modifier.fillMaxSize().background(colors.canvas).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(tags.first ?: info.fileName, style = AetherTheme.typography.title, color = colors.ink, maxLines = 2)
        Text(
            tags.second ?: stringResource(R.string.media_doc_unknown_artist),
            style = AetherTheme.typography.body,
            color = colors.inkSecondary,
        )
        val seekLabel = stringResource(R.string.media_doc_seek)
        AetherSlider(
            value = position,
            onValueChange = { f ->
                position = f
                val d = player.duration.takeIf { it > 0 } ?: info.durationMs ?: 0
                player.seekTo((f * d).toLong())
            },
            modifier = Modifier.semantics { contentDescription = seekLabel },
        )
        Text(
            "${formatVoiceDuration(player.currentPosition)} / ${formatVoiceDuration(info.durationMs ?: player.duration.coerceAtLeast(0))}",
            style = AetherTheme.typography.telemetry,
            color = colors.inkSecondary,
        )
        OverlayPebble(
            icon = if (playing) AetherIcon.Pause else AetherIcon.Play,
            label = stringResource(if (playing) R.string.media_pip_pause else R.string.media_pip_play),
            size = 84.dp,
            style = PebbleStyle.Mine,
        ) { if (player.isPlaying) player.pause() else player.play() }
    }
}

private fun readTags(file: File): Pair<String?, String?> {
    val r = MediaMetadataRetriever()
    return try {
        r.setDataSource(file.absolutePath)
        r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE) to r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)
    } catch (e: RuntimeException) {
        SafeLogger.d(TAG) { "no tags: ${e.javaClass.simpleName}" }
        null to null
    } finally {
        r.release()
    }
}

@Composable
private fun Message(text: String, modifier: Modifier) {
    Box(modifier.fillMaxSize().background(AetherTheme.colors.canvas), contentAlignment = Alignment.Center) {
        Text(text, style = AetherTheme.typography.body, color = AetherTheme.colors.inkSecondary)
    }
}

private const val TAG = "DocumentViews"
private const val A4_RATIO = 0.707f
private const val CODE_SIZE = 12
private const val POLL_MS = 250L
private val BadgeShape = MatterShape(16.dp, edge = 8.dp)
