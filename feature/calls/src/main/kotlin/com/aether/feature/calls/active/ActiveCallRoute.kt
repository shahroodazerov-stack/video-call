package com.aether.feature.calls.active

import android.content.ActivityNotFoundException
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aether.core.designsystem.controls.AetherDialog
import com.aether.core.designsystem.controls.AetherTextButton
import com.aether.core.designsystem.controls.TextButtonRole
import com.aether.core.webrtc.session.CallVideoTracks
import com.aether.feature.calls.R
import com.aether.feature.calls.di.CallsPlatformEntryPoint
import com.aether.feature.calls.pip.rememberCallPip
import com.aether.feature.calls.screenshare.rememberScreenShareLauncher
import com.aether.feature.calls.screenshare.systemAudioShareSupported
import com.aether.feature.calls.ui.CallVideo
import com.aether.feature.calls.ui.WebRtcTrackSource
import com.aether.feature.calls.ui.rememberVoiceMotion
import com.aether.feature.calls.watch.WatchTogetherPanel
import dagger.hilt.android.EntryPointAccessors

/**
 * Stateful 1:1 call route: [ActiveCallScreen] over [ActiveCallViewModel], plus the platform glue (PiP, renderers,
 * MediaProjection consent, Watch-Together picker, in-app banner visibility and runtime permissions). [outgoing] places
 * a call when the route was reached through "start call"; [onFinished] leaves once the call is over.
 */
@Composable
fun ActiveCallRoute(
    onFinished: () -> Unit,
    outgoing: OutgoingCall? = null,
    /** The call whose Answer the user already pressed (in the notification): picked up as soon as it is known. */
    answerCallId: String? = null,
    viewModel: ActiveCallViewModel = hiltViewModel(),
) {
    val context = LocalContext.current
    val platform = remember(context) {
        EntryPointAccessors.fromApplication(context.applicationContext, CallsPlatformEntryPoint::class.java)
    }
    val state by viewModel.state.collectAsStateWithLifecycle()
    val pipSpec by viewModel.pipSpec.collectAsStateWithLifecycle()
    val tracks by viewModel.videoTracks.collectAsState(CallVideoTracks())
    val permissions = rememberCallPermissionGate()
    val inPip = rememberCallPip(pipSpec, platform.pipController())
    CallScreenVisibility(inPip) { platform.ongoingCallBanner().setCallScreenVisible(it) }

    LaunchedEffect(outgoing) {
        if (outgoing != null) {
            permissions.withPermissions(outgoing.video, bluetooth = true) { video ->
                viewModel.startOutgoing(outgoing.peerUserId, video)
            }
        }
    }
    val ringing = state.call?.takeIf { it.incoming }
    LaunchedEffect(answerCallId, ringing?.callId) {
        if (ringing != null && answersRinging(answerCallId, ringing.callId)) {
            permissions.withPermissions(ringing.videoCall) { video -> viewModel.answer(video) }
        }
    }
    CallWindow(watched = state.call?.watched() == true, atTheEar = state.call?.atTheEar() == true)
    LaunchedEffect(state.finished) { if (state.finished) onFinished() }

    var shareDialog by rememberSaveable { mutableStateOf(false) }
    var watchOpen by rememberSaveable { mutableStateOf(false) }
    var addOpen by rememberSaveable { mutableStateOf(false) }
    val share = rememberScreenShareLauncher(viewModel::startScreenShare)
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) viewModel.openWatchMedia(uri)
    }
    val call = state.call ?: return
    val renderContext = remember(platform) { platform.renderContext() }
    val video = CallVideoSlots(
        remote = tracks.remote?.let { track ->
            { modifier ->
                CallVideo(
                    source = WebRtcTrackSource(track),
                    context = renderContext,
                    modifier = modifier,
                    fill = !call.remoteScreenSharing,
                    onResolution = viewModel::onRemoteResolution,
                )
            }
        },
        local = tracks.local?.let { track ->
            { modifier -> CallVideo(WebRtcTrackSource(track), renderContext, modifier, mirror = call.frontCamera) }
        },
    )
    val showWatch = watchOpen || state.watch.open || state.watch.peerStarted
    ActiveCallScreen(
        model = call,
        captions = state.captions,
        inPip = inPip,
        video = video,
        voice = rememberVoiceMotion(remember(platform) { platform.audioTaps() }),
        actions = ActiveCallActions(
            onToggleMute = viewModel::toggleMute,
            onSelectRoute = viewModel::selectRoute,
            onFlipCamera = viewModel::flipCamera,
            onToggleVideo = { permissions.withPermissions(video = true) { if (it) viewModel.toggleVideo() } },
            onToggleSaver = viewModel::toggleSaver,
            onHangUp = viewModel::hangUp,
            onAnswer = { withVideo -> permissions.withPermissions(withVideo) { allowed -> viewModel.answer(allowed) } },
            onDecline = viewModel::decline,
            onAcceptVideo = {
                // Looking at the peer's screen needs no camera.
                if (call.remoteScreenSharing) {
                    viewModel.acceptVideo()
                } else {
                    permissions.withPermissions(video = true) { if (it) viewModel.acceptVideo() else viewModel.declineVideo() }
                }
            },
            onDeclineVideo = viewModel::declineVideo,
            onNoiseMode = viewModel::setNoiseMode,
            onToggleCaptions = viewModel::toggleCaptions,
            onInstallCaptionModel = { viewModel.installCaptionModel() },
            onShareScreen = { if (call.screenSharing) viewModel.stopScreenShare() else shareDialog = true },
            onStopSharing = viewModel::stopScreenShare,
            onWatchTogether = { watchOpen = true },
            onAddPerson = { addOpen = true },
        ),
        watchPanel = if (showWatch) {
            { modifier ->
                WatchTogetherPanel(
                    model = state.watch,
                    peerName = call.peerName,
                    onPick = {
                        runCatching { picker.launch(arrayOf(VIDEO_MIME)) }
                            .onFailure { if (it !is ActivityNotFoundException) throw it }
                    },
                    onClose = {
                        watchOpen = false
                        viewModel.closeWatch()
                    },
                    sessionFactory = viewModel::watchSession,
                    modifier = modifier,
                )
            }
        } else {
            null
        },
    )
    if (addOpen) AddPersonDialog(onAdd = viewModel::addPerson, onDismiss = { addOpen = false })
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

/** Parameters of a call placed from a chat ("start call"); never mutated, so a stable composable parameter. */
@Immutable
class OutgoingCall(val peerUserId: ByteArray, val video: Boolean)

/** The in-app ongoing-call banner hides while this screen is in the foreground and not shrunk into PiP. */
@Composable
internal fun CallScreenVisibility(inPip: Boolean, report: (Boolean) -> Unit) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle, inPip) {
        val observer = LifecycleEventObserver { _, _ -> report(lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && !inPip) }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            report(false)
        }
    }
}

@Composable
internal fun ScreenShareDialog(
    onDismiss: () -> Unit,
    onShare: (withAudio: Boolean) -> Unit,
    systemAudio: Boolean = systemAudioShareSupported(),
) {
    AetherDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag(SCREEN_SHARE_DIALOG_TAG),
        title = { Text(stringResource(R.string.call_share_title)) },
        text = { Text(stringResource(R.string.call_share_body)) },
        confirmButton = {
            if (systemAudio) {
                AetherTextButton(
                    onClick = { onShare(true) },
                    role = TextButtonRole.Primary,
                ) { Text(stringResource(R.string.call_share_with_audio)) }
            }
            AetherTextButton(
                onClick = { onShare(false) },
                role = TextButtonRole.Quiet,
            ) { Text(stringResource(R.string.call_share_screen_only)) }
        },
        dismissButton = { AetherTextButton(onClick = onDismiss) { Text(stringResource(R.string.call_cancel)) } },
    )
}

internal const val SCREEN_SHARE_DIALOG_TAG = "call-share-dialog"
private const val VIDEO_MIME = "video/*"

/**
 * The launching activity is exported, so an Answer request can come from any app: it only picks up the call it names,
 * whose random id other apps cannot know.
 */
internal fun answersRinging(requestedCallId: String?, ringingCallId: String): Boolean = requestedCallId == ringingCallId
