package com.aether.feature.auth.profile

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.avatar.AetherAvatar
import com.aether.core.designsystem.avatar.AvatarUiModel
import com.aether.core.designsystem.permission.OpenAppSettingsButton
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.feature.auth.R
import com.aether.feature.auth.phone.AuthTextField
import com.aether.feature.auth.phone.Body
import com.aether.feature.auth.phone.PrimaryButton
import com.aether.feature.auth.phone.Title

object ProfileSetupTestTags {
    const val ROOT = "profile-setup"
    const val BACK = "profile-back"
    const val AVATAR = "profile-avatar"
    const val CHOOSE_PHOTO = "profile-photo-choose"
    const val TAKE_PHOTO = "profile-photo-take"
    const val REMOVE_PHOTO = "profile-photo-remove"
    const val NAME = "profile-name"
    const val USERNAME = "profile-username"
    const val USERNAME_STATUS = "profile-username-status"
    const val ABOUT = "profile-about"
    const val CONTINUE = "profile-continue"
    const val ERROR = "profile-error"
    const val STUDIO = "avatar-studio"
    const val STUDIO_VIEWPORT = "avatar-studio-viewport"
    const val STUDIO_ZOOM = "avatar-studio-zoom"
    const val STUDIO_PREVIEW = "avatar-studio-preview"
    const val STUDIO_CANCEL = "avatar-studio-cancel"
    const val STUDIO_USE = "avatar-studio-use"
}

/** Every user intent of the profile setup screen. */
class ProfileSetupActions(
    val onNameChanged: (String) -> Unit,
    val onUsernameChanged: (String) -> Unit,
    val onAboutChanged: (String) -> Unit,
    val onChoosePhoto: () -> Unit,
    val onTakePhoto: () -> Unit,
    val onRemovePhoto: () -> Unit,
    val onSave: () -> Unit,
    val onCropGesture: (panX: Float, panY: Float, zoomChange: Float) -> Unit,
    val onZoomChanged: (Float) -> Unit,
    val onStudioCancelled: () -> Unit,
    val onCropConfirmed: () -> Unit,
)

@Composable
fun ProfileSetupScreen(
    state: ProfileSetupUiState,
    actions: ProfileSetupActions,
    modifier: Modifier = Modifier,
    /** Set when editing an existing profile from Settings: shows a back arrow and "Save" instead of "Continue". */
    onBack: (() -> Unit)? = null,
) {
    val colors = AetherTheme.colors
    Box(modifier.fillMaxSize().background(colors.canvas).testTag(ProfileSetupTestTags.ROOT)) {
        Column(Modifier.fillMaxSize().safeDrawingPadding()) {
            Box(Modifier.fillMaxWidth().height(3.dp)) {
                if (state.busy || state.loading) {
                    LinearProgressIndicator(Modifier.fillMaxWidth(), color = colors.accent, trackColor = colors.hairline)
                }
            }
            Column(
                Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                if (onBack != null) {
                    IconButton(onClick = onBack, modifier = Modifier.testTag(ProfileSetupTestTags.BACK)) {
                        Icon(
                            Icons.AutoMirrored.Rounded.ArrowBack,
                            contentDescription = stringResource(R.string.profile_back),
                            tint = colors.ink,
                        )
                    }
                }
                Title(stringResource(if (onBack != null) R.string.profile_edit_title else R.string.profile_title))
                Body(stringResource(R.string.profile_body))
                AvatarPicker(state, actions)
                AuthTextField(
                    value = state.displayName,
                    onValueChange = actions.onNameChanged,
                    label = stringResource(R.string.profile_name),
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Words, imeAction = ImeAction.Next),
                    fieldTag = ProfileSetupTestTags.NAME,
                )
                UsernameField(state, actions)
                AuthTextField(
                    value = state.about,
                    onValueChange = actions.onAboutChanged,
                    label = stringResource(R.string.profile_about),
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences, imeAction = ImeAction.Done),
                    fieldTag = ProfileSetupTestTags.ABOUT,
                )
                Text(
                    LTR_ISOLATE +
                        stringResource(R.string.profile_about_count, state.about.length, ProfileSetupViewModel.MAX_ABOUT) +
                        POP_ISOLATE,
                    style = AetherTheme.typography.labelSmall,
                    color = colors.inkSecondary,
                    modifier = Modifier.align(Alignment.End),
                )
                state.error?.let { ProfileErrorText(it) }
                if (state.error == ProfileError.CameraDenied) OpenAppSettingsButton()
                PrimaryButton(
                    stringResource(if (onBack != null) R.string.profile_save else R.string.profile_continue),
                    state.canSave,
                    ProfileSetupTestTags.CONTINUE,
                    actions.onSave,
                )
            }
        }
        AnimatedVisibility(state.studio != null, enter = fadeIn(AetherTheme.motion.fade()), exit = fadeOut(AetherTheme.motion.fade())) {
            state.studio?.let { AvatarStudio(it, state.busy, actions) }
        }
    }
    BackHandler(enabled = state.studio != null) { actions.onStudioCancelled() }
}

@Composable
private fun AvatarPicker(state: ProfileSetupUiState, actions: ProfileSetupActions) {
    val colors = AetherTheme.colors
    val label = stringResource(R.string.profile_avatar_label)
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(
            Modifier
                .size(AVATAR_SIZE)
                .clip(CircleShape)
                .border(2.dp, colors.accent, CircleShape)
                .clickable(onClickLabel = stringResource(R.string.profile_photo_choose), onClick = actions.onChoosePhoto)
                .semantics { contentDescription = label }
                .testTag(ProfileSetupTestTags.AVATAR),
        ) {
            val rendered = state.avatar
            if (rendered != null) {
                Image(rendered, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
            } else {
                val model = AvatarUiModel(
                    id = "self",
                    displayName = state.displayName.ifBlank { "?" },
                    imageUrl = state.avatarPath?.let { "file://$it" },
                )
                AetherAvatar(model, Modifier.fillMaxSize(), size = AVATAR_SIZE, contentDescription = null)
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            TextButton(actions.onChoosePhoto, Modifier.testTag(ProfileSetupTestTags.CHOOSE_PHOTO)) {
                Text(stringResource(R.string.profile_photo_choose), color = colors.accent)
            }
            TextButton(actions.onTakePhoto, Modifier.testTag(ProfileSetupTestTags.TAKE_PHOTO)) {
                Text(stringResource(R.string.profile_photo_take), color = colors.accent)
            }
            if (state.hasAvatar) {
                TextButton(actions.onRemovePhoto, Modifier.testTag(ProfileSetupTestTags.REMOVE_PHOTO)) {
                    Text(stringResource(R.string.profile_photo_remove), color = colors.error)
                }
            }
        }
    }
}

@Composable
private fun UsernameField(state: ProfileSetupUiState, actions: ProfileSetupActions) {
    val colors = AetherTheme.colors
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        AuthTextField(
            value = state.username,
            onValueChange = actions.onUsernameChanged,
            label = stringResource(R.string.profile_username),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii, autoCorrectEnabled = false, imeAction = ImeAction.Next),
            fieldTag = ProfileSetupTestTags.USERNAME,
            textDirection = TextDirection.Ltr,
        )
        // Bidi isolate: the Latin handle keeps its "@" on the correct side inside right-to-left sentences.
        val handle = "$LTR_ISOLATE@${UsernameRules.normalize(state.username) ?: state.username}$POP_ISOLATE"
        val (text, color) = when (state.usernameStatus) {
            UsernameStatus.Empty -> stringResource(R.string.profile_username_hint) to colors.inkSecondary
            UsernameStatus.Invalid -> stringResource(R.string.profile_username_invalid) to colors.error
            UsernameStatus.Checking -> stringResource(R.string.profile_username_checking) to colors.inkSecondary
            UsernameStatus.Available -> stringResource(R.string.profile_username_available, handle) to colors.online
            UsernameStatus.Taken -> stringResource(R.string.profile_username_taken, handle) to colors.error
            UsernameStatus.Unverified -> stringResource(R.string.profile_username_unverified) to colors.inkSecondary
        }
        Text(
            text,
            style = AetherTheme.typography.bodySmall,
            color = color,
            modifier = Modifier.testTag(ProfileSetupTestTags.USERNAME_STATUS).semantics { liveRegion = LiveRegionMode.Polite },
        )
    }
}

@Composable
private fun ProfileErrorText(error: ProfileError) {
    val text = when (error) {
        ProfileError.NameRequired -> stringResource(R.string.profile_error_name_required)
        ProfileError.UsernameTaken -> stringResource(R.string.profile_error_username_taken)
        ProfileError.UsernameInvalid -> stringResource(R.string.profile_error_username_invalid)
        ProfileError.CameraDenied -> stringResource(R.string.profile_error_camera)
        ProfileError.PhotoUnreadable -> stringResource(R.string.profile_error_photo)
        ProfileError.Network -> stringResource(R.string.auth_error_network)
        ProfileError.Unexpected -> stringResource(R.string.auth_error_unexpected)
    }
    Text(
        text,
        color = AetherTheme.colors.error,
        style = AetherTheme.typography.bodySmall,
        modifier = Modifier.testTag(ProfileSetupTestTags.ERROR).semantics { liveRegion = LiveRegionMode.Polite },
    )
}

private val AVATAR_SIZE = 112.dp
private const val LTR_ISOLATE = "\u2066"
private const val POP_ISOLATE = "\u2069"
