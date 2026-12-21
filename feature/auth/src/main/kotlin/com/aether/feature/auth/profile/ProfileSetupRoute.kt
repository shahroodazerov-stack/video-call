package com.aether.feature.auth.profile

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aether.core.media.camera.AetherCameraScreen
import com.aether.core.media.camera.CameraCaptureEngine
import com.aether.core.media.thumbnail.ThumbnailLoader
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject

/** Holds the CameraX engine for the "Take photo" path so it survives recomposition and is scoped to the route. */
@HiltViewModel
class AvatarCameraViewModel @Inject constructor(val engine: CameraCaptureEngine, val thumbnails: ThumbnailLoader) : ViewModel()

@Composable
fun ProfileSetupRoute(onDone: () -> Unit, onBack: (() -> Unit)? = null, viewModel: ProfileSetupViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val currentOnDone by rememberUpdatedState(onDone)
    LaunchedEffect(viewModel) { viewModel.done.collect { currentOnDone() } }
    var cameraOpen by rememberSaveable { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        uri?.let(viewModel::onPhotoChosen)
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) cameraOpen = true else viewModel.onPhotoCaptureFailed()
    }
    val actions = remember(viewModel) {
        ProfileSetupActions(
            onNameChanged = viewModel::onNameChanged,
            onUsernameChanged = viewModel::onUsernameChanged,
            onAboutChanged = viewModel::onAboutChanged,
            onChoosePhoto = { picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) },
            onTakePhoto = {
                val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
                if (granted) cameraOpen = true else permission.launch(Manifest.permission.CAMERA)
            },
            onRemovePhoto = viewModel::onRemovePhoto,
            onSave = viewModel::save,
            onCropGesture = viewModel::onCropGesture,
            onZoomChanged = viewModel::onZoomChanged,
            onStudioCancelled = viewModel::onStudioCancelled,
            onCropConfirmed = viewModel::onCropConfirmed,
        )
    }
    if (cameraOpen) {
        val camera: AvatarCameraViewModel = hiltViewModel()
        BackHandler { cameraOpen = false }
        AetherCameraScreen(
            engine = camera.engine,
            thumbnails = camera.thumbnails,
            onSend = { shots ->
                cameraOpen = false
                val photo = shots.firstOrNull { !it.isVideo }
                if (photo != null) viewModel.onPhotoChosen(photo.uri) else viewModel.onPhotoCaptureFailed()
            },
            onClose = { cameraOpen = false },
        )
    } else {
        ProfileSetupScreen(state, actions, onBack = onBack)
    }
}
