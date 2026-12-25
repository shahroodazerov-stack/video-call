package com.aether.feature.auth.profile

import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.aether.core.common.log.SafeLogger
import dagger.hilt.android.lifecycle.HiltViewModel
import java.io.IOException
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

enum class UsernameStatus {
    /** No handle: the user stays reachable only by phone/QR. */
    Empty,
    Invalid,
    Checking,
    Available,
    Taken,

    /** The availability check could not reach the server; the claim on save decides. */
    Unverified,
}

enum class ProfileError { NameRequired, UsernameTaken, UsernameInvalid, PhotoUnreadable, CameraDenied, Network, Unexpected }

/** The avatar studio: the decoded source photo and the current pan/zoom (in viewport units, viewport = 1). */
@Immutable
data class StudioState(val image: ImageBitmap, val crop: CropState) {
    val rect: CropRect get() = AvatarCrop.sourceRect(crop, ProfileSetupViewModel.VIEWPORT)
}

@Immutable
data class ProfileSetupUiState(
    val loading: Boolean = true,
    val displayName: String = "",
    val username: String = "",
    val usernameStatus: UsernameStatus = UsernameStatus.Empty,
    val about: String = "",
    /** The existing avatar file (already set on another run) or null. */
    val avatarPath: String? = null,
    /** The newly cropped avatar, shown until saved. */
    val avatar: ImageBitmap? = null,
    val studio: StudioState? = null,
    val busy: Boolean = false,
    val error: ProfileError? = null,
) {
    val hasAvatar: Boolean get() = avatar != null || avatarPath != null
    val canSave: Boolean
        get() = displayName.isNotBlank() && !busy && !loading &&
            usernameStatus != UsernameStatus.Invalid && usernameStatus != UsernameStatus.Taken
}

/**
 * Phase 083 — first-run profile: display name (required), optional `@username` (validated as typed, availability
 * checked after a short pause, claimed on save), about line, and an avatar cropped in the on-device studio with a
 * live preview. The photo never leaves the device unencrypted: it is rendered to 512 px WebP and uploaded through
 * `:core:media`'s encrypted blob path.
 */
@HiltViewModel
class ProfileSetupViewModel @Inject constructor(
    private val repository: ProfileRepository,
    private val processor: AvatarProcessor,
) : ViewModel() {
    private val _state = MutableStateFlow(ProfileSetupUiState())
    val state: StateFlow<ProfileSetupUiState> = _state.asStateFlow()

    private val _done = Channel<Unit>(Channel.BUFFERED)

    /** Emits once the profile is saved; the route then opens Home. */
    val done: Flow<Unit> = _done.receiveAsFlow()

    private var source: Bitmap? = null
    private var rendered: RenderedAvatar? = null

    /** The saved photo was removed in this session (not only a newly picked one discarded). */
    private var removedExisting = false
    private var checkJob: Job? = null

    init {
        viewModelScope.launch {
            val current = try {
                repository.current()
            } catch (e: IOException) {
                SafeLogger.w(TAG, e) { "profile unavailable" }
                null
            }
            _state.update { state ->
                state.copy(
                    loading = false,
                    displayName = current?.displayName.orEmpty(),
                    username = current?.username.orEmpty(),
                    usernameStatus = if (current?.username != null) UsernameStatus.Available else UsernameStatus.Empty,
                    about = current?.about.orEmpty(),
                    avatarPath = current?.avatarPath,
                )
            }
        }
    }

    fun onNameChanged(value: String) {
        _state.update { it.copy(displayName = value.take(MAX_NAME), error = null) }
    }

    fun onAboutChanged(value: String) {
        _state.update { it.copy(about = value.replace('\n', ' ').take(MAX_ABOUT), error = null) }
    }

    fun onUsernameChanged(value: String) {
        val text = value.trim().removePrefix("@").take(UsernameRules.MAX)
        checkJob?.cancel()
        val normalized = UsernameRules.normalize(text)
        val status = when {
            text.isEmpty() -> UsernameStatus.Empty
            normalized == null -> UsernameStatus.Invalid
            else -> UsernameStatus.Checking
        }
        _state.update { it.copy(username = text, usernameStatus = status, error = null) }
        if (normalized == null) return
        checkJob = viewModelScope.launch {
            delay(CHECK_DEBOUNCE_MS)
            val result = try {
                if (repository.isUsernameAvailable(normalized)) UsernameStatus.Available else UsernameStatus.Taken
            } catch (e: IOException) {
                SafeLogger.w(TAG, e) { "username check offline" }
                UsernameStatus.Unverified
            }
            _state.update { if (it.username == text) it.copy(usernameStatus = result) else it }
        }
    }

    /** A photo was picked (Photo Picker) or captured (camera): decode it and open the studio. */
    fun onPhotoChosen(uri: Uri) {
        _state.update { it.copy(busy = true, error = null) }
        viewModelScope.launch {
            try {
                val bitmap = processor.load(uri)
                source = bitmap
                val studio = StudioState(bitmap.asImageBitmap(), CropState(bitmap.width, bitmap.height))
                _state.update { it.copy(busy = false, studio = studio) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                SafeLogger.w(TAG, e) { "photo unreadable" }
                _state.update { it.copy(busy = false, error = ProfileError.PhotoUnreadable) }
            } catch (e: IllegalArgumentException) {
                SafeLogger.w(TAG, e) { "photo undecodable" }
                _state.update { it.copy(busy = false, error = ProfileError.PhotoUnreadable) }
            }
        }
    }

    fun onCameraDenied() {
        _state.update { it.copy(error = ProfileError.CameraDenied) }
    }

    fun onPhotoCaptureFailed() {
        _state.update { it.copy(error = ProfileError.PhotoUnreadable) }
    }

    /** Pinch/drag in the studio; pan is in viewport units (pixels / viewport width). */
    fun onCropGesture(panX: Float, panY: Float, zoomChange: Float) {
        _state.update { state ->
            val studio = state.studio ?: return@update state
            state.copy(studio = studio.copy(crop = AvatarCrop.transform(studio.crop, VIEWPORT, panX, panY, zoomChange)))
        }
    }

    fun onZoomChanged(zoom: Float) {
        _state.update { state ->
            val studio = state.studio ?: return@update state
            state.copy(studio = studio.copy(crop = AvatarCrop.transform(studio.crop, VIEWPORT, 0f, 0f, zoom / studio.crop.zoom)))
        }
    }

    fun onStudioCancelled() {
        source = null
        _state.update { it.copy(studio = null) }
    }

    fun onCropConfirmed() {
        val studio = _state.value.studio ?: return
        val bitmap = source ?: return
        _state.update { it.copy(busy = true) }
        viewModelScope.launch {
            try {
                val avatar = processor.render(bitmap, studio.rect)
                rendered = avatar
                source = null
                _state.update { it.copy(busy = false, studio = null, avatar = avatar.preview.asImageBitmap()) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: IllegalStateException) {
                SafeLogger.e(TAG, e) { "avatar render failed" }
                _state.update { it.copy(busy = false, error = ProfileError.Unexpected) }
            }
        }
    }

    fun onRemovePhoto() {
        if (_state.value.avatarPath != null) removedExisting = true
        rendered = null
        _state.update { it.copy(avatar = null, avatarPath = null) }
    }

    fun save() {
        val state = _state.value
        if (state.displayName.isBlank()) {
            _state.update { it.copy(error = ProfileError.NameRequired) }
            return
        }
        if (!state.canSave) return
        _state.update { it.copy(busy = true, error = null) }
        viewModelScope.launch {
            val draft = ProfileDraft(
                state.displayName.trim(),
                state.username.ifBlank { null },
                state.about.ifBlank { null },
                removeAvatar = removedExisting && rendered == null,
            )
            val error = try {
                repository.save(draft, rendered)
                null
            } catch (e: CancellationException) {
                throw e
            } catch (_: UsernameTakenException) {
                ProfileError.UsernameTaken
            } catch (_: InvalidUsernameException) {
                ProfileError.UsernameInvalid
            } catch (e: IOException) {
                SafeLogger.w(TAG, e) { "profile save failed" }
                ProfileError.Network
            }
            when (error) {
                null -> {
                    _state.update { it.copy(busy = false) }
                    _done.send(Unit)
                }
                else -> _state.update {
                    val status = when (error) {
                        ProfileError.UsernameTaken -> UsernameStatus.Taken
                        ProfileError.UsernameInvalid -> UsernameStatus.Invalid
                        else -> it.usernameStatus
                    }
                    it.copy(busy = false, error = error, usernameStatus = status)
                }
            }
        }
    }

    companion object {
        const val VIEWPORT = 1f
        const val MAX_NAME = 64
        const val MAX_ABOUT = 140
        const val CHECK_DEBOUNCE_MS = 400L
        private const val TAG = "ProfileSetup"
    }
}
