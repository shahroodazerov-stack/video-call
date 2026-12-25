package com.aether.feature.calls.group

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aether.feature.calls.active.AddPersonDialog
import com.aether.feature.calls.active.CallScreenVisibility
import com.aether.feature.calls.active.CallWindow
import com.aether.feature.calls.active.ScreenShareDialog
import com.aether.feature.calls.active.rememberCallPermissionGate
import com.aether.feature.calls.di.CallsPlatformEntryPoint
import com.aether.feature.calls.engine.CallTarget
import com.aether.feature.calls.screenshare.rememberScreenShareLauncher
import com.aether.feature.calls.ui.CallVideo
import dagger.hilt.android.EntryPointAccessors

/** Stateful group call route: joins [target] once (after the runtime permissions), then renders [GroupCallScreen]. */
@Composable
fun GroupCallRoute(
    target: CallTarget.Group,
    video: Boolean,
    onFinished: () -> Unit,
    viewModel: GroupCallViewModel = hiltViewModel(),
) {
    val context = LocalContext.current
    val platform = remember(context) {
        EntryPointAccessors.fromApplication(context.applicationContext, CallsPlatformEntryPoint::class.java)
    }
    val renderContext = remember(platform) { platform.renderContext() }
    val model by viewModel.state.collectAsStateWithLifecycle()
    val finished by viewModel.finished.collectAsStateWithLifecycle()
    val permissions = rememberCallPermissionGate()
    LaunchedEffect(target) { permissions.withPermissions(video, bluetooth = true) { allowed -> viewModel.join(target, allowed) } }
    LaunchedEffect(finished) { if (finished) onFinished() }
    CallScreenVisibility(inPip = false) { platform.ongoingCallBanner().setCallScreenVisible(it) }
    CallWindow(watched = model.cameraOn || model.tiles.any { it.cameraOn || it.screenShare }, atTheEar = false)
    var shareDialog by rememberSaveable { mutableStateOf(false) }
    var addOpen by rememberSaveable { mutableStateOf(false) }
    val share = rememberScreenShareLauncher(viewModel::startScreenShare)
    GroupCallScreen(
        model = model,
        actions = GroupCallActions(
            onToggleMic = viewModel::toggleMic,
            onToggleCamera = { permissions.withPermissions(video = true) { if (it) viewModel.toggleCamera() } },
            onShareScreen = { shareDialog = true },
            onStopSharing = viewModel::stopScreenShare,
            onLeave = {
                viewModel.leave()
                onFinished()
            },
            onMode = viewModel::setMode,
            onTogglePin = viewModel::togglePin,
            onPage = viewModel::showPage,
            onToggleSpatial = viewModel::toggleSpatial,
            onToggleHand = viewModel::toggleHand,
            onReact = viewModel::react,
            onToggleCaptions = viewModel::toggleCaptions,
            onInstallCaptionModel = { viewModel.installCaptionModel() },
            onToggleSaver = viewModel::toggleSaver,
            onAddPerson = { addOpen = true },
            onSurfaceSize = viewModel::onSurfaceSize,
        ),
        tileVideo = { tile, modifier ->
            val source = viewModel.videoSource(tile.id, tile.screenShare)
            if (source != null) {
                CallVideo(source, renderContext, modifier, mirror = tile.isLocal && !tile.screenShare, fill = !tile.screenShare)
            }
        },
    )
    if (addOpen) AddPersonDialog(onAdd = viewModel::invite, onDismiss = { addOpen = false })
    if (shareDialog) {
        ScreenShareDialog(
            onDismiss = { shareDialog = false },
            onShare = { audio ->
                shareDialog = false
                share.launch(audio)
            },
        )
    }
}
