package com.aether.core.media.camera

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.camera.view.PreviewView
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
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
import androidx.compose.ui.graphics.Color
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
import com.aether.core.designsystem.controls.AetherDialog
import com.aether.core.designsystem.controls.AetherPebble
import com.aether.core.designsystem.controls.AetherSlider
import com.aether.core.designsystem.controls.AetherTextButton
import com.aether.core.designsystem.controls.EmptyState
import com.aether.core.designsystem.controls.OverlayNote
import com.aether.core.designsystem.controls.OverlayPebble
import com.aether.core.designsystem.controls.PebbleStyle
import com.aether.core.designsystem.controls.TextButtonRole
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.icon.image
import com.aether.core.designsystem.matter.Give
import com.aether.core.designsystem.matter.MatterShape
import com.aether.core.designsystem.matter.matter
import com.aether.core.designsystem.matter.rememberPress
import com.aether.core.designsystem.matter.soapBubble
import com.aether.core.designsystem.matter.squish
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.media.R
import com.aether.core.media.editor.PhotoEditorRenderer
import com.aether.core.media.editor.PhotoEditorScreen
import com.aether.core.media.gallery.MediaCaptionField
import com.aether.core.media.thumbnail.MediaThumbnail
import com.aether.core.media.thumbnail.ThumbnailLoader
import com.aether.core.media.ui.MediaChip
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
                OverlayPebble(
                    AetherIcon.FlipCamera,
                    stringResource(R.string.media_camera_flip),
                    size = 56.dp,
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
                    AetherPebble(
                        onClick = { onSend(carousel.shots) },
                        contentDescription = stringResource(R.string.media_camera_send, carousel.shots.size),
                        size = 56.dp,
                        style = PebbleStyle.Mine,
                    ) { Icon(AetherIcon.Send.image, contentDescription = null, modifier = Modifier.size(25.dp)) }
                } else {
                    Spacer(Modifier.size(56.dp))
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
    EmptyState(AetherIcon.Camera.image, stringResource(R.string.media_camera_error), modifier)
}

@Composable
private fun Notice(text: String) = OverlayNote(text, Modifier.semantics { liveRegion = LiveRegionMode.Polite })

@Composable
private fun DiscardDialog(onDiscard: () -> Unit, onKeep: () -> Unit) {
    AetherDialog(
        onDismissRequest = onKeep,
        title = { Text(stringResource(R.string.media_camera_discard_title)) },
        text = { Text(stringResource(R.string.media_camera_discard_body)) },
        confirmButton = {
            AetherTextButton(onDiscard, role = TextButtonRole.Danger) { Text(stringResource(R.string.media_camera_discard)) }
        },
        dismissButton = { AetherTextButton(onKeep) { Text(stringResource(R.string.media_editor_cancel)) } },
    )
}

@Composable
private fun EditChip(onClick: () -> Unit) =
    MediaChip(stringResource(R.string.media_camera_edit), selected = false, Modifier.testTag("camera-edit"), onClick = onClick)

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
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        OverlayPebble(AetherIcon.Close, stringResource(R.string.media_camera_close), onClick = onClose)
        if (state.hasFlash) FlashButton(state.flash, enabled = !state.isRecording, onClick = engine::cycleFlash)
        Spacer(Modifier.weight(1f))
        if (state.isRecording) OverlayNote(formatVoiceDuration(state.recordedMs), color = AetherTheme.colors.error)
        if (state.availableModes.size > 1) {
            CaptureMode.entries.filter { it in state.availableModes }.forEach { mode ->
                MediaChip(stringResource(mode.label()), selected = mode == state.mode, choice = true) { engine.setMode(mode) }
            }
        }
        OverlayNote(String.format(Locale.ROOT, "%.1f×", state.zoomRatio))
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
        OverlayPebble(icon, stringResource(label), enabled = enabled, onClick = onClick)
        if (flash == FlashMode.AUTO) {
            Text(
                "A",
                style = AetherTheme.typography.caption,
                color = AetherTheme.colors.ink,
                modifier = Modifier.align(Alignment.BottomEnd).padding(end = 9.dp, bottom = 5.dp).clearAndSetSemantics {},
            )
        }
    }
}

@Composable
private fun ExposureSlider(state: CameraUiState, engine: CameraCaptureEngine, modifier: Modifier) {
    val label = stringResource(R.string.media_camera_exposure)
    Column(modifier.padding(end = 8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        OverlayNote(CameraMath.evLabel(state.exposureIndex, state.exposureStepNum, state.exposureStepDen))
        AetherSlider(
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
    val press = rememberPress()
    val size by animateDpAsState(if (state.isRecording) 104.dp else 88.dp, AetherTheme.motion.orbBloom(), label = "shutter")
    val seed by animateDpAsState(if (state.isRecording) 58.dp else 22.dp, AetherTheme.motion.orbBloom(), label = "shutterSeed")
    Box(
        Modifier
            .size(size)
            .squish(press, enabled = enabled, give = Give.Soft)
            .soapBubble(flowing = true, hero = false, seed = SHUTTER_SEED, press = press)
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
        contentAlignment = Alignment.Center,
    ) {
        val core = if (state.isRecording) AetherTheme.matter.danger else AetherTheme.matter.mine
        Spacer(Modifier.size(seed).matter(core, MatterShape.Capsule))
    }
}

@Composable
private fun Carousel(carousel: ShotCarousel, thumbnails: ThumbnailLoader, onSelect: (Int) -> Unit, onRemove: (Int) -> Unit) {
    val removeLabel = stringResource(R.string.media_camera_remove)
    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp), contentPadding = PaddingValues(16.dp, 0.dp)) {
        itemsIndexed(carousel.shots, key = { _, shot -> shot.uri.toString() }) { index, shot ->
            val selected = index == carousel.selected
            val shotName = if (shot.isVideo) R.string.media_camera_shot_video else R.string.media_camera_shot_photo
            val shotLabel = stringResource(shotName, index + 1)
            Box(Modifier.size(66.dp)) {
                Box(
                    Modifier
                        .align(Alignment.BottomStart)
                        .size(58.dp)
                        .squish(give = Give.Soft)
                        .clip(RoundedCornerShape(17.dp))
                        .then(if (selected) Modifier.border(3.dp, AetherTheme.colors.ink, RoundedCornerShape(17.dp)) else Modifier)
                        .selectable(selected = selected, role = Role.Tab) { onSelect(index) }
                        .semantics { contentDescription = shotLabel },
                ) {
                    MediaThumbnail(shot.uri, shot.isVideo, thumbnails, Modifier.fillMaxSize(), maxEdge = 160)
                    if (shot.isVideo) {
                        Text(
                            formatVoiceDuration(shot.durationMs),
                            style = AetherTheme.typography.caption,
                            color = Color.White,
                            modifier = Modifier.align(Alignment.BottomStart).padding(horizontal = 6.dp, vertical = 3.dp),
                        )
                    }
                }
                if (selected) {
                    OverlayPebble(AetherIcon.Close, removeLabel, Modifier.align(Alignment.TopEnd), size = 28.dp) { onRemove(index) }
                }
            }
        }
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
private const val SHUTTER_SEED = 2.6f
private val SliderLength = 180.dp
