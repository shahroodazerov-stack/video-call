package com.aether.feature.auth.profile

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aether.core.designsystem.avatar.AetherAvatar
import com.aether.core.designsystem.avatar.AvatarUiModel
import com.aether.core.designsystem.avatar.Monogram
import com.aether.core.designsystem.controls.AetherMeter
import com.aether.core.designsystem.controls.AetherTextButton
import com.aether.core.designsystem.controls.AetherTray
import com.aether.core.designsystem.controls.BubbleSatellites
import com.aether.core.designsystem.controls.TextButtonRole
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.icon.image
import com.aether.core.designsystem.matter.Give
import com.aether.core.designsystem.matter.rememberPress
import com.aether.core.designsystem.matter.soapBubble
import com.aether.core.designsystem.matter.squish
import com.aether.core.designsystem.permission.OpenAppSettingsButton
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.feature.auth.R
import com.aether.feature.auth.ui.AuthPage
import com.aether.feature.auth.ui.AuthTextField
import com.aether.feature.auth.ui.Body
import com.aether.feature.auth.ui.PrimaryButton
import com.aether.feature.auth.ui.Problem
import com.aether.feature.auth.ui.Title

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
@Stable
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
    Box(modifier.fillMaxSize().testTag(ProfileSetupTestTags.ROOT)) {
        AuthPage(
            onBack = onBack,
            backLabel = stringResource(R.string.profile_back),
            backModifier = Modifier.testTag(ProfileSetupTestTags.BACK),
            error = state.error,
        ) {
            Title(stringResource(if (onBack != null) R.string.profile_edit_title else R.string.profile_title))
            AvatarPicker(state, actions)
            AuthTextField(
                value = state.displayName,
                onValueChange = actions.onNameChanged,
                label = stringResource(R.string.profile_name),
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Words, imeAction = ImeAction.Next),
                fieldTag = ProfileSetupTestTags.NAME,
                isError = state.error == ProfileError.NameRequired,
                enabled = !state.busy,
            )
            UsernameField(state, actions)
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                AuthTextField(
                    value = state.about,
                    onValueChange = actions.onAboutChanged,
                    label = stringResource(R.string.profile_about),
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences, imeAction = ImeAction.Done),
                    fieldTag = ProfileSetupTestTags.ABOUT,
                    enabled = !state.busy,
                )
                Text(
                    LTR_ISOLATE +
                        stringResource(R.string.profile_about_count, state.about.length, ProfileSetupViewModel.MAX_ABOUT) +
                        POP_ISOLATE,
                    style = AetherTheme.typography.labelSmall,
                    color = AetherTheme.colors.inkSecondary,
                    modifier = Modifier.align(Alignment.End),
                )
            }
            Body(stringResource(R.string.profile_body))
            state.error?.let { ProfileProblem(it) }
            if (state.error == ProfileError.CameraDenied) OpenAppSettingsButton()
            PrimaryButton(
                text = stringResource(if (onBack != null) R.string.profile_save else R.string.profile_continue),
                enabled = state.canSave,
                tag = ProfileSetupTestTags.CONTINUE,
                onClick = actions.onSave,
                loading = state.busy || state.loading,
            )
        }
        AnimatedVisibility(state.studio != null, enter = fadeIn(AetherTheme.motion.fade()), exit = fadeOut(AetherTheme.motion.fade())) {
            state.studio?.let { AvatarStudio(it, state.busy, actions) }
        }
    }
    BackHandler(enabled = state.studio != null) { actions.onStudioCancelled() }
}

/** Your own bubble: empty until there is a name, then your letters, then your picture. Pressing it picks a picture. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AvatarPicker(state: ProfileSetupUiState, actions: ProfileSetupActions) {
    val label = stringResource(R.string.profile_avatar_label)
    val chooseLabel = stringResource(R.string.profile_photo_choose)
    val rendered = state.avatar
    val press = rememberPress()
    Column(
        modifier = Modifier.fillMaxWidth().padding(vertical = 10.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(22.dp),
    ) {
        Box(contentAlignment = Alignment.Center) {
            BubbleSatellites(around = AVATAR)
            Box(
                Modifier
                    .size(AVATAR)
                    .squish(press, give = Give.Soft)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        role = Role.Button,
                        onClickLabel = chooseLabel,
                        onClick = actions.onChoosePhoto,
                    )
                    .semantics { contentDescription = label }
                    .testTag(ProfileSetupTestTags.AVATAR),
                contentAlignment = Alignment.Center,
            ) {
                when {
                    rendered != null -> Image(
                        bitmap = rendered,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize().soapBubble(filled = true, press = press).clip(CircleShape),
                    )
                    state.displayName.isNotBlank() || state.avatarPath != null -> AetherAvatar(
                        AvatarUiModel(
                            id = "self",
                            displayName = state.displayName.ifBlank { "?" },
                            imageUrl = state.avatarPath?.let { "file://$it" },
                        ),
                        size = AVATAR,
                        contentDescription = null,
                        press = press,
                    )
                    else -> Box(
                        Modifier.fillMaxSize().soapBubble(flowing = true, seed = 2.2f, press = press),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            AetherIcon.Camera.image,
                            contentDescription = null,
                            tint = AetherTheme.colors.ink,
                            modifier = Modifier.size(44.dp),
                        )
                    }
                }
            }
        }
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            AetherTextButton(
                onClick = actions.onChoosePhoto,
                enabled = !state.busy,
                role = TextButtonRole.Quiet,
                modifier = Modifier.testTag(ProfileSetupTestTags.CHOOSE_PHOTO),
            ) { Text(chooseLabel) }
            AetherTextButton(
                onClick = actions.onTakePhoto,
                enabled = !state.busy,
                role = TextButtonRole.Quiet,
                modifier = Modifier.testTag(ProfileSetupTestTags.TAKE_PHOTO),
            ) { Text(stringResource(R.string.profile_photo_take)) }
            if (state.hasAvatar) {
                AetherTextButton(
                    onClick = actions.onRemovePhoto,
                    enabled = !state.busy,
                    role = TextButtonRole.Danger,
                    modifier = Modifier.testTag(ProfileSetupTestTags.REMOVE_PHOTO),
                ) { Text(stringResource(R.string.profile_photo_remove)) }
            }
        }
    }
}

@Composable
private fun UsernameField(state: ProfileSetupUiState, actions: ProfileSetupActions) {
    val colors = AetherTheme.colors
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        AuthTextField(
            value = state.username,
            onValueChange = actions.onUsernameChanged,
            label = stringResource(R.string.profile_username),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii, autoCorrectEnabled = false, imeAction = ImeAction.Next),
            fieldTag = ProfileSetupTestTags.USERNAME,
            textDirection = TextDirection.Ltr,
            isError = state.usernameStatus == UsernameStatus.Invalid || state.usernameStatus == UsernameStatus.Taken,
            enabled = !state.busy,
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
private fun ProfileProblem(error: ProfileError) {
    val text = when (error) {
        ProfileError.NameRequired -> stringResource(R.string.profile_error_name_required)
        ProfileError.UsernameTaken -> stringResource(R.string.profile_error_username_taken)
        ProfileError.UsernameInvalid -> stringResource(R.string.profile_error_username_invalid)
        ProfileError.CameraDenied -> stringResource(R.string.profile_error_camera)
        ProfileError.PhotoUnreadable -> stringResource(R.string.profile_error_photo)
        ProfileError.Network -> stringResource(R.string.auth_error_network)
        ProfileError.Unexpected -> stringResource(R.string.auth_error_unexpected)
    }
    Problem(text, ProfileSetupTestTags.ERROR)
}

private val AVATAR = 164.dp
private const val LTR_ISOLATE = "\u2066"
private const val POP_ISOLATE = "\u2069"
