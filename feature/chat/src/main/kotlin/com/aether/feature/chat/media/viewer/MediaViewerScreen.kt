package com.aether.feature.chat.media.viewer

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.media.album.AlbumLightbox
import com.aether.core.media.document.DocumentInfo
import com.aether.core.media.document.DocumentPreview
import com.aether.core.media.thumbnail.ThumbnailLoader
import com.aether.feature.chat.R
import java.io.File

@Composable
fun MediaViewerRoute(onBack: () -> Unit, viewModel: MediaViewerViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    MediaViewerScreen(
        state = state,
        initialIndex = viewModel.initialIndex,
        thumbnails = viewModel.thumbnails,
        documentPreview = { file, info -> DocumentPreview(file, info, viewModel.dispatchers, Modifier.fillMaxSize()) },
        onPlayVideo = { index ->
            viewModel.playVideo(index)
            onBack()
        },
        onBack = onBack,
    )
}

/** Full-screen viewer for one message's media: a zoomable pager for visuals, an in-app preview for documents. */
@Composable
fun MediaViewerScreen(
    state: MediaViewerState,
    thumbnails: ThumbnailLoader,
    documentPreview: @Composable (File, DocumentInfo) -> Unit,
    onPlayVideo: (Int) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    initialIndex: Int = 0,
) {
    when (state) {
        MediaViewerState.Loading -> Box(modifier.fillMaxSize().background(Color.Black))
        is MediaViewerState.Visual -> AlbumLightbox(
            items = state.items,
            initialIndex = initialIndex,
            thumbnails = thumbnails,
            onPlayVideo = onPlayVideo,
            onDismiss = onBack,
            modifier = modifier.safeDrawingPadding().testTag("media-viewer"),
        )
        is MediaViewerState.Document -> DocumentPage(state, documentPreview, onBack, modifier)
        MediaViewerState.Missing -> DocumentShell(stringResource(R.string.chat_media_viewer_title), onBack, modifier) {
            Notice(stringResource(R.string.chat_media_missing))
        }
    }
}

@Composable
private fun DocumentPage(
    state: MediaViewerState.Document,
    preview: @Composable (File, DocumentInfo) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier,
) {
    DocumentShell(state.name, onBack, modifier) {
        val file = state.file
        val info = state.info
        if (file != null && info != null) {
            preview(file, info)
        } else {
            Column(Modifier.fillMaxSize().padding(32.dp), verticalArrangement = Arrangement.Center) {
                Notice(stringResource(R.string.chat_media_downloading))
                val progress = state.progress
                if (progress != null) {
                    LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth().padding(top = 16.dp))
                } else {
                    LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 16.dp))
                }
            }
        }
    }
}

@Composable
private fun DocumentShell(title: String, onBack: () -> Unit, modifier: Modifier, content: @Composable () -> Unit) {
    val colors = AetherTheme.colors
    Column(modifier.fillMaxSize().background(colors.canvas).safeDrawingPadding().testTag("media-viewer")) {
        Row(Modifier.fillMaxWidth().padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = stringResource(R.string.chat_back), tint = colors.ink)
            }
            Text(title, style = AetherTheme.typography.title, color = colors.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Box(Modifier.weight(1f).fillMaxWidth()) { content() }
    }
}

@Composable
private fun Notice(text: String) {
    Text(
        text,
        style = AetherTheme.typography.body,
        color = AetherTheme.colors.inkSecondary,
        modifier = Modifier.fillMaxWidth().padding(16.dp),
    )
}
