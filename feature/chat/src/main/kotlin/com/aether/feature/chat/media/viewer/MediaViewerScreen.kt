package com.aether.feature.chat.media.viewer

import android.app.Activity
import android.content.Intent
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aether.core.designsystem.controls.AetherMeter
import com.aether.core.designsystem.controls.BackPebble
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.media.album.AlbumLightbox
import com.aether.core.media.document.DocumentInfo
import com.aether.core.media.document.DocumentPreview
import com.aether.core.media.thumbnail.ThumbnailLoader
import com.aether.feature.chat.R
import java.io.File
import kotlinx.coroutines.launch

@Composable
fun MediaViewerRoute(onBack: () -> Unit, viewModel: MediaViewerViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    // Survives the activity being recreated while the system's "save as" screen is open.
    var saving by rememberSaveable { mutableIntStateOf(0) }
    val saveAs = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val target = result.data?.data
        if (result.resultCode == Activity.RESULT_OK && target != null) {
            scope.launch {
                val message = if (viewModel.save(saving, target)) R.string.chat_media_saved else R.string.chat_media_save_failed
                Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
            }
        }
    }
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
        onSave = { index ->
            scope.launch {
                viewModel.exportRequest(index)?.let { request ->
                    saving = index
                    val intent = Intent(Intent.ACTION_CREATE_DOCUMENT)
                        .addCategory(Intent.CATEGORY_OPENABLE)
                        .setType(request.mimeType)
                        .putExtra(Intent.EXTRA_TITLE, request.name)
                    saveAs.launch(intent)
                }
            }
        },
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
    onSave: (Int) -> Unit = {},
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
            onSave = onSave,
        )
        is MediaViewerState.Document -> DocumentPage(state, documentPreview, onBack, { onSave(0) }, modifier)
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
    onSave: () -> Unit,
    modifier: Modifier,
) {
    DocumentShell(state.name, onBack, modifier, onSave.takeIf { state.file != null }) {
        val file = state.file
        val info = state.info
        if (file != null && info != null) {
            preview(file, info)
        } else {
            Column(Modifier.fillMaxSize().padding(32.dp), verticalArrangement = Arrangement.Center) {
                Notice(stringResource(R.string.chat_media_downloading))
                AetherMeter(progress = state.progress, modifier = Modifier.fillMaxWidth().padding(top = 16.dp))
            }
        }
    }
}

@Composable
private fun DocumentShell(
    title: String,
    onBack: () -> Unit,
    modifier: Modifier,
    onSave: (() -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    val colors = AetherTheme.colors
    Column(modifier.fillMaxSize().background(colors.canvas).safeDrawingPadding().testTag("media-viewer")) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            BackPebble(onBack, contentDescription = stringResource(R.string.chat_back))
            Text(
                title,
                style = AetherTheme.typography.titleSmall,
                color = colors.ink,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (onSave != null) TextButton(onClick = onSave) { Text(stringResource(R.string.chat_media_save)) }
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
