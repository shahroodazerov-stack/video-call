package com.aether.app.platform.camera

import android.Manifest
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.navigation.toRoute
import com.aether.app.R
import com.aether.app.di.ApplicationScope
import com.aether.app.platform.share.PendingShareStore
import com.aether.app.platform.share.SharedContent
import com.aether.app.platform.share.SharedContentSender
import com.aether.app.platform.share.SharedItem
import com.aether.core.common.id.Ulid
import com.aether.core.common.navigation.AetherDestination
import com.aether.core.designsystem.controls.AetherHeader
import com.aether.core.designsystem.controls.DarkStudio
import com.aether.core.designsystem.controls.EmptyState
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.icon.image
import com.aether.core.designsystem.permission.OpenAppSettingsButton
import com.aether.core.designsystem.permission.rememberPermissionGranted
import com.aether.core.designsystem.scaffold.AetherScaffold
import com.aether.core.media.camera.AetherCameraScreen
import com.aether.core.media.camera.CameraCaptureEngine
import com.aether.core.media.camera.CapturedShot
import com.aether.core.media.circle.VideoCircleController
import com.aether.core.media.circle.VideoCircleRecorderOverlay
import com.aether.core.media.editor.PhotoEditorRenderer
import com.aether.core.media.pipeline.PreparedVideo
import com.aether.core.media.thumbnail.ThumbnailLoader
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * Phase 179 — the in-app camera behind the launcher's "Camera" shortcut and the chat composer. Captures go straight
 * to the chat that opened the camera; from the shortcut they become a pending share and the user picks the chat.
 */
@HiltViewModel
class CameraViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    val engine: CameraCaptureEngine,
    val thumbnails: ThumbnailLoader,
    val circles: VideoCircleController,
    val editor: PhotoEditorRenderer,
    private val pending: PendingShareStore,
    private val sender: SharedContentSender,
    @ApplicationScope private val appScope: CoroutineScope,
) : ViewModel() {
    private val route = savedStateHandle.toRoute<AetherDestination.Camera>()
    private val chatId: Ulid? = route.chatId?.let(Ulid::parseOrNull)

    /** The composer's video-message mode: record a round video note for [chatId] instead of opening the full camera. */
    val recordsCircle: Boolean = route.videoCircle && chatId != null

    fun onCircleRecorded(circle: PreparedVideo) {
        val target = chatId ?: return
        appScope.launch { sender.deliverVideoCircle(target, circle) }
    }

    /** Returns where to go next: the chat picker for a shortcut capture, or null (back to the chat) otherwise. */
    fun onCaptured(shots: List<CapturedShot>, caption: String): AetherDestination? {
        val content = contentOf(shots, caption) ?: return null
        val target = chatId
        return if (target == null) {
            pending.put(content)
            AetherDestination.ChatPicker()
        } else {
            // The chat screen is already behind the camera; sending continues after it closes.
            appScope.launch { sender.deliver(target, content) }
            null
        }
    }

    companion object {
        fun contentOf(shots: List<CapturedShot>, caption: String = ""): SharedContent? = shots.takeIf { it.isNotEmpty() }?.let { list ->
            SharedContent(
                text = caption.trim().ifEmpty { null },
                items = list.map { SharedItem(it.uri.toString(), if (it.isVideo) "video/mp4" else "image/jpeg") }.toImmutableList(),
            )
        }
    }
}

@Composable
fun CameraRoute(onNavigate: (AetherDestination) -> Unit, onBack: () -> Unit) {
    val viewModel: CameraViewModel = hiltViewModel()
    var granted by rememberPermissionGranted(Manifest.permission.CAMERA)
    var asked by rememberSaveable { mutableStateOf(false) }
    var caption by rememberSaveable { mutableStateOf("") }
    val permissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        asked = true
        granted = result[Manifest.permission.CAMERA] == true
    }
    LaunchedEffect(Unit) {
        if (!granted && !asked) permissions.launch(arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO))
    }
    BackHandler(onBack = onBack)
    if (granted && viewModel.recordsCircle) {
        DarkStudio {
            Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = SCRIM_ALPHA))) {
                VideoCircleRecorderOverlay(
                    controller = viewModel.circles,
                    onSend = { circle ->
                        viewModel.onCircleRecorded(circle)
                        onBack()
                    },
                    modifier = Modifier.fillMaxSize().safeDrawingPadding(),
                )
            }
        }
    } else if (granted) {
        AetherCameraScreen(
            engine = viewModel.engine,
            thumbnails = viewModel.thumbnails,
            onSend = { shots ->
                val next = viewModel.onCaptured(shots, caption)
                onBack()
                next?.let(onNavigate)
            },
            onClose = onBack,
            editor = viewModel.editor,
            caption = caption,
            onCaptionChange = { caption = it },
        )
    } else {
        CameraPermissionRationale(
            refused = asked,
            onAllow = { permissions.launch(arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)) },
            onClose = onBack,
        )
    }
}

private const val SCRIM_ALPHA = 0.85f

@Composable
private fun CameraPermissionRationale(refused: Boolean, onAllow: () -> Unit, onClose: () -> Unit) {
    AetherScaffold(topBar = { AetherHeader("", onBack = onClose) }) { insets ->
        Column(
            Modifier.fillMaxSize().padding(insets).padding(bottom = 48.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            EmptyState(
                icon = AetherIcon.Camera.image,
                title = stringResource(R.string.camera_permission_title),
                body = stringResource(R.string.camera_permission_body),
                actionLabel = stringResource(R.string.camera_permission_allow),
                onAction = onAllow,
            )
            if (refused) OpenAppSettingsButton()
        }
    }
}
