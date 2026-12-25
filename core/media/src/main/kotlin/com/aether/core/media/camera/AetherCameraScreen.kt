package com.aether.core.media.camera

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.camera.view.PreviewView
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aether.core.common.log.SafeLogger
import com.aether.core.designsystem.glass.AetherGlassSurface
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.icon.AetherIcons
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.media.R
import com.aether.core.media.editor.PhotoEditorRenderer
import com.aether.core.media.editor.PhotoEditorScreen
import com.aether.core.media.gallery.MediaCaptionField
import com.aether.core.media.thumbnail.MediaThumbnail
import com.aether.core.media.thumbnail.ThumbnailLoader
import com.aether.core.media.voice.formatVoiceDuration
import java.io.IOException
import java.util.Locale
import kotlinx.collections.immutable.ImmutableList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Full-screen in-app camera: tap the preview to focus/meter, pinch to zoom, vertical exposure slider, Auto/Night/HDR
 * modes (only those the device's vendor extensions support), tap the shutter for a photo or hold it for video, and a
 * multi-shot carousel to review/remove captures before [onSend]. A non-null [caption] shows a caption field under the
 * captures. Leaving with unsent captures asks first.
 */
@Composable
fun AetherCameraScreen(
    engine: CameraCaptureEngine,
    thumbnails: ThumbnailLoader,
    onSend: (ImmutableList<CapturedShot>) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    editor: PhotoEditorRenderer? = null,
    caption: String? = null,
    onCaptionChange: (String) -> Unit = {},
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val previewView = remember {
        PreviewView(context).apply { scaleType = PreviewView.ScaleType.FILL_CENTER }
    }
    var carousel by remember { mutableStateOf(ShotCarousel()) }
    var editing by remember { mutableStateOf<Int?>(null) }
    var leaving by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<Int?>(null) }
    val leave = { if (carousel.shots.isEmpty()) onClose() else leaving = true }
    BackHandler { if (editing != null) editing = null else leave() }
    LaunchedEffect(notice) {
        delay(NOTICE_MS)
        notice = null
    }
    LaunchedEffect(engine) { engine.bind(lifecycleOwner, previewView.surfaceProvider) }
    DisposableEffect(engine) { onDispose { engine.unbind() } }
    val state by engine.state.collectAsStateWithLifecycle()
    val colors = AetherTheme.colors

    Box(modifier.fillMaxSize().background(colors.canvas)) {
        AndroidView(
            factory = { previewView },
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(engine) {
                    detectTapGestures { offset -> engine.focus(previewView.meteringPointFactory.createPoint(offset.x, offset.y)) }
                }
                .pointerInput(engine) {
                    detectTransformGestures { _, _, zoom, _ -> if (zoom != 1f) engine.pinch(zoom) }
                },
        )
        if (state.error) CameraError(Modifier.align(Alignment.Center))
        TopBar(state, engine, leave, Modifier.align(Alignment.TopCenter).safeDrawingPadding())
        if (state.exposureMax > state.exposureMin) {
            ExposureSlider(state, engine, Modifier.align(Alignment.CenterEnd).safeDrawingPadding())
        }
        Column(
            Modifier.align(Alignment.BottomCenter).fillMaxWidth().safeDrawingPadding().padding(bottom = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            notice?.let { Notice(stringResource(it)) }
            if (carousel.shots.isNotEmpty()) {
                Carousel(
                    carousel,
                    thumbnails,
                    onSelect = { carousel = carousel.select(it) },
                    onRemove = { carousel = carousel.remove(it) },
                )
                val selectedShot = carousel.shots.getOrNull(carousel.selected)
                if (editor != null && selectedShot != null && !selectedShot.isVideo) EditChip { editing = carousel.selected }
                caption?.let { MediaCaptionField(it, onCaptionChange, Modifier.padding(horizontal = 24.dp)) }
            }
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 24.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RoundIcon(
                    AetherIcon.FlipCamera,
                    stringResource(R.string.media_camera_flip),
                    enabled = state.canFlip,
                    onClick = engine::flip,
                )
                Shutter(
                    state = state,
                    enabled = !carousel.isFull,
                    onPhoto = {
                        scope.launch {
                            try {
                                carousel = carousel.add(engine.takePhoto())
                            } catch (e: IOException) {
                                SafeLogger.w(TAG, e) { "photo failed" }
                                notice = R.string.media_camera_photo_failed
                            }
                        }
                    },
                    onVideoStart = engine::startVideo,
                    onVideoStop = {
                        scope.launch {
                            val clip = engine.stopVideo()
                            if (clip == null) notice = R.string.media_camera_video_failed else carousel = carousel.add(clip)
                        }
                    },
                )
                if (carousel.shots.isNotEmpty()) {
                    Box(
                        Modifier
                            .clip(RoundedCornerShape(20.dp))
                            .background(colors.accent)
                            .clickable(role = Role.Button) { onSend(carousel.shots) }
                            .padding(horizontal = 16.dp, vertical = 10.dp),
                    ) {
                        Text(stringResource(R.string.media_camera_send, carousel.shots.size), color = colors.onAccent)
                    }
                } else {
                    Box(Modifier.size(44.dp))
                }
            }
        }
        val index = editing
        val shot = index?.let { carousel.shots.getOrNull(it) }
        if (editor != null && index != null && shot != null) {
            ShotEditor(
                shot = shot,
                editor = editor,
                scope = scope,
                onClose = { editing = null },
                onFailed = { notice = R.string.media_camera_edit_failed },
                onEdited = { edited -> carousel = carousel.replace(index, edited) },
            )
        }
        if (leaving) DiscardDialog(onDiscard = onClose, onKeep = { leaving = false })
    }
}

@Composable
private fun CameraError(modifier: Modifier) {
    Text(
        stringResource(R.string.media_camera_error),
        modifier,
        style = AetherTheme.typography.title,
        color = AetherTheme.colors.ink,
    )
}

@Composable
private fun Notice(text: String) {
    Text(
        text,
        style = AetherTheme.typography.label,
        color = AetherTheme.colors.ink,
        modifier = Modifier
            .background(AetherTheme.colors.surfaceGlass, RoundedCornerShape(16.dp))
            .padding(horizontal = 14.dp, vertical = 8.dp)
            .semantics { liveRegion = LiveRegionMode.Polite },
    )
}

@Composable
private fun DiscardDialog(onDiscard: () -> Unit, onKeep: () -> Unit) {
    AlertDialog(
        onDismissRequest = onKeep,
        title = { Text(stringResource(R.string.media_camera_discard_title)) },
        text = { Text(stringResource(R.string.media_camera_discard_body)) },
        confirmButton = { TextButton(onClick = onDiscard) { Text(stringResource(R.string.media_camera_discard)) } },
        dismissButton = { TextButton(onClick = onKeep) { Text(stringResource(R.string.media_editor_cancel)) } },
    )
}

@Composable
private fun EditChip(onClick: () -> Unit) {
    val colors = AetherTheme.colors
    Box(
        Modifier
            .clip(RoundedCornerShape(16.dp))
            .background(colors.surfaceGlass)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 8.dp)
            .testTag("camera-edit"),
    ) {
        Text(stringResource(R.string.media_camera_edit), color = colors.ink)
    }
}

/**
 * Full-screen editor over the camera; the flattened result replaces the capture in the carousel. The render runs in
 * the camera's [scope], which outlives the editor closing.
 */
@Composable
private fun ShotEditor(
    shot: CapturedShot,
    editor: PhotoEditorRenderer,
    scope: CoroutineScope,
    onClose: () -> Unit,
    onFailed: () -> Unit,
    onEdited: (CapturedShot) -> Unit,
) {
    PhotoEditorScreen(
        source = shot.uri,
        renderer = editor,
        onDone = { document ->
            onClose()
            scope.launch {
                try {
                    val edited = editor.render(shot.uri, document, scratch = true)
                    onEdited(CapturedShot(Uri.fromFile(edited.file), isVideo = false))
                } catch (e: IOException) {
                    SafeLogger.w(TAG, e) { "edit not applied" }
                    onFailed()
                }
            }
        },
        onCancel = onClose,
        modifier = Modifier.fillMaxSize().background(AetherTheme.colors.canvas).safeDrawingPadding(),
    )
}

@Composable
private fun TopBar(state: CameraUiState, engine: CameraCaptureEngine, onClose: () -> Unit, modifier: Modifier) {
    Row(
        modifier.fillMaxWidth().padding(16.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RoundIcon(AetherIcon.Close, stringResource(R.string.media_camera_close), onClick = onClose)
        if (state.hasFlash) FlashButton(state.flash, enabled = !state.isRecording, onClick = engine::cycleFlash)
        if (state.isRecording) {
            Text(formatVoiceDuration(state.recordedMs), style = AetherTheme.typography.telemetry, color = AetherTheme.colors.error)
        }
        if (state.availableModes.size > 1) {
            AetherGlassSurface(shape = RoundedCornerShape(18.dp)) {
                Row(Modifier.padding(4.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    CaptureMode.entries.filter { it in state.availableModes }.forEach { mode ->
                        val selected = mode == state.mode
                        Text(
                            stringResource(mode.label()),
                            style = AetherTheme.typography.label,
                            color = if (selected) AetherTheme.colors.onAccent else AetherTheme.colors.ink,
                            modifier = Modifier
                                .clip(RoundedCornerShape(14.dp))
                                .background(if (selected) AetherTheme.colors.accent else AetherTheme.colors.surfaceGlass)
                                .selectable(selected = selected, role = Role.RadioButton) { engine.setMode(mode) }
                                .padding(horizontal = 12.dp, vertical = 6.dp),
                        )
                    }
                }
            }
        }
        Text(
            String.format(Locale.ROOT, "%.1f×", state.zoomRatio),
            style = AetherTheme.typography.telemetry,
            color = AetherTheme.colors.ink,
        )
    }
}

@Composable
private fun FlashButton(flash: FlashMode, enabled: Boolean, onClick: () -> Unit) {
    val label = when (flash) {
        FlashMode.OFF -> R.string.media_camera_flash_off
        FlashMode.AUTO -> R.string.media_camera_flash_auto
        FlashMode.ON -> R.string.media_camera_flash_on
    }
    Box {
        val icon = if (flash == FlashMode.OFF) AetherIcon.FlashOff else AetherIcon.Flash
        RoundIcon(icon, stringResource(label), enabled = enabled, onClick = onClick)
        if (flash == FlashMode.AUTO) {
            Text(
                "A",
                style = AetherTheme.typography.caption,
                color = AetherTheme.colors.ink,
                modifier = Modifier.align(Alignment.BottomEnd).padding(end = 6.dp, bottom = 2.dp).clearAndSetSemantics {},
            )
        }
    }
}

@Composable
private fun ExposureSlider(state: CameraUiState, engine: CameraCaptureEngine, modifier: Modifier) {
    val label = stringResource(R.string.media_camera_exposure)
    Column(modifier.padding(end = 8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            CameraMath.evLabel(state.exposureIndex, state.exposureStepNum, state.exposureStepDen),
            style = AetherTheme.typography.telemetry,
            color = AetherTheme.colors.ink,
        )
        Slider(
            value = CameraMath.exposureSlider(state.exposureIndex, state.exposureMin, state.exposureMax),
            onValueChange = engine::setExposure,
            valueRange = -1f..1f,
            modifier = Modifier
                .width(SliderLength)
                .height(40.dp)
                .graphicsLayer { rotationZ = -90f }
                .semantics { contentDescription = label },
        )
    }
}

@Composable
private fun Shutter(
    state: CameraUiState,
    enabled: Boolean,
    onPhoto: () -> Unit,
    onVideoStart: () -> Unit,
    onVideoStop: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val label = stringResource(R.string.media_camera_shutter)
    // Screen readers cannot hold, so taking a photo, starting a video and stopping it are separate actions there.
    val photoLabel = stringResource(R.string.media_camera_take_photo)
    val videoLabel = stringResource(R.string.media_camera_record_video)
    val stopLabel = stringResource(R.string.media_camera_stop_video)
    val ring = if (state.isRecording) AetherTheme.colors.error else AetherTheme.colors.ink
    Box(
        Modifier
            .size(if (state.isRecording) 88.dp else 76.dp)
            .border(BorderStroke(4.dp, ring), CircleShape)
            .padding(8.dp)
            .background(if (state.isRecording) AetherTheme.colors.error else AetherTheme.colors.ink, CircleShape)
            .semantics {
                contentDescription = label
                role = Role.Button
                if (!enabled) {
                    disabled()
                } else if (state.isRecording) {
                    onClick(stopLabel) { onVideoStop().let { true } }
                } else {
                    onClick(photoLabel) { onPhoto().let { true } }
                    if (state.videoAvailable) {
                        customActions = listOf(CustomAccessibilityAction(videoLabel) { onVideoStart().let { true } })
                    }
                }
            }
            .pointerInput(enabled, state.videoAvailable) {
                if (!enabled) return@pointerInput
                awaitEachGesture {
                    awaitFirstDown()
                    var holding = false
                    val holdJob: Job? = if (state.videoAvailable) {
                        scope.launch {
                            delay(HOLD_FOR_VIDEO_MS)
                            holding = true
                            onVideoStart()
                        }
                    } else {
                        null
                    }
                    do {
                        val event = awaitPointerEvent()
                    } while (event.changes.any { it.pressed })
                    holdJob?.cancel()
                    if (holding) onVideoStop() else onPhoto()
                }
            },
    )
}

@Composable
private fun Carousel(carousel: ShotCarousel, thumbnails: ThumbnailLoader, onSelect: (Int) -> Unit, onRemove: (Int) -> Unit) {
    val removeLabel = stringResource(R.string.media_camera_remove)
    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp), contentPadding = PaddingValues(16.dp, 0.dp)) {
        itemsIndexed(carousel.shots, key = { _, shot -> shot.uri.toString() }) { index, shot ->
            val selected = index == carousel.selected
            val shotName = if (shot.isVideo) R.string.media_camera_shot_video else R.string.media_camera_shot_photo
            val shotLabel = stringResource(shotName, index + 1)
            Box(
                Modifier
                    .size(56.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .border(if (selected) 2.dp else 0.dp, AetherTheme.colors.accent, RoundedCornerShape(10.dp))
                    .selectable(selected = selected, role = Role.Tab) { onSelect(index) }
                    .semantics { contentDescription = shotLabel },
            ) {
                MediaThumbnail(shot.uri, shot.isVideo, thumbnails, Modifier.fillMaxSize(), maxEdge = 160)
                if (shot.isVideo) {
                    Text(
                        formatVoiceDuration(shot.durationMs),
                        style = AetherTheme.typography.caption,
                        color = AetherTheme.colors.ink,
                        modifier = Modifier.align(Alignment.BottomStart).padding(2.dp),
                    )
                }
                if (selected) {
                    Box(
                        Modifier
                            .align(Alignment.TopEnd)
                            .size(20.dp)
                            .background(AetherTheme.colors.surfaceGlass, CircleShape)
                            .clickable(role = Role.Button) { onRemove(index) }
                            .semantics { contentDescription = removeLabel },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(AetherIcons.vector(AetherIcon.Close), contentDescription = null, tint = AetherTheme.colors.ink)
                    }
                }
            }
        }
    }
}

@Composable
private fun RoundIcon(icon: AetherIcon, label: String, enabled: Boolean = true, onClick: () -> Unit) {
    Box(
        Modifier
            .size(44.dp)
            .background(AetherTheme.colors.surfaceGlass, CircleShape)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = label }
            .graphicsLayer { alpha = if (enabled) 1f else DISABLED_ALPHA },
        contentAlignment = Alignment.Center,
    ) {
        Icon(AetherIcons.vector(icon), contentDescription = null, tint = AetherTheme.colors.ink)
    }
}

private fun CaptureMode.label(): Int = when (this) {
    CaptureMode.AUTO -> R.string.media_camera_mode_auto
    CaptureMode.NIGHT -> R.string.media_camera_mode_night
    CaptureMode.HDR -> R.string.media_camera_mode_hdr
}

private const val TAG = "CameraScreen"
private const val NOTICE_MS = 4_000L
private const val HOLD_FOR_VIDEO_MS = 350L
private const val DISABLED_ALPHA = 0.4f
private val SliderLength = 180.dp
