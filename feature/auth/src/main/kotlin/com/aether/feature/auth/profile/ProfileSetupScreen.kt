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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LinearProgressIndicator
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
import com.aether.core.designsystem.controls.AetherCeramicCard
import com.aether.core.designsystem.haptics.HapticEvent
import com.aether.core.designsystem.permission.OpenAppSettingsButton
import com.aether.core.designsystem.spatial.KintsugiOrb
import com.aether.core.designsystem.tactile.TactilePressSpec
import com.aether.core.designsystem.tactile.TactileSound
import com.aether.core.designsystem.tactile.aetherTactilePress
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.feature.auth.R
import com.aether.feature.auth.phone.AuthTextField
import com.aether.feature.auth.phone.Body
import com.aether.feature.auth.phone.PrimaryButton
import com.aether.feature.auth.phone.Title
import com.aether.feature.auth.ui.AuthActionPill
import com.aether.feature.auth.ui.AuthAtelierBackground
import com.aether.feature.auth.ui.AuthBackOrb
import com.aether.feature.auth.ui.AuthConvexAvatarBezel
import com.aether.feature.auth.ui.rememberAuthErrorShakeDp
import com.aether.feature.auth.ui.resolveKintsugiGemColors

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
    val colors = AetherTheme.colors
    val errorShakeDp = rememberAuthErrorShakeDp(state.error)

    Box(modifier.fillMaxSize().testTag(ProfileSetupTestTags.ROOT)) {
        AuthAtelierBackground(spotlightYFraction = 0.16f)
        Column(Modifier.fillMaxSize().safeDrawingPadding()) {
            Box(Modifier.fillMaxWidth().height(3.dp)) {
                if (state.busy || state.loading) {
                    LinearProgressIndicator(
                        modifier = Modifier.fillMaxWidth(),
                        color = colors.causticGlow,
                        trackColor = colors.hairline.copy(alpha = 0.35f),
                    )
                }
            }
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 24.dp, vertical = 20.dp)
                    .graphicsLayer { translationX = errorShakeDp.dp.toPx() },
                verticalArrangement = Arrangement.spacedBy(18.dp),
            ) {
                if (onBack != null) {
                    AuthBackOrb(
                        onClick = onBack,
                        contentDescription = stringResource(R.string.profile_back),
                        modifier = Modifier.testTag(ProfileSetupTestTags.BACK),
                    )
                }
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Title(stringResource(if (onBack != null) R.string.profile_edit_title else R.string.profile_title))
                    Body(stringResource(R.string.profile_body))
                }
                AvatarPicker(state, actions)
                AetherCeramicCard(shape = ProfileCardShape, modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(18.dp),
                        verticalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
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
                                keyboardOptions = KeyboardOptions(
                                    capitalization = KeyboardCapitalization.Sentences,
                                    imeAction = ImeAction.Done,
                                ),
                                fieldTag = ProfileSetupTestTags.ABOUT,
                                enabled = !state.busy,
                            )
                            Text(
                                LTR_ISOLATE +
                                    stringResource(R.string.profile_about_count, state.about.length, ProfileSetupViewModel.MAX_ABOUT) +
                                    POP_ISOLATE,
                                style = AetherTheme.typography.labelSmall,
                                color = colors.inkSecondary,
                                modifier = Modifier.align(Alignment.End),
                            )
                        }
                    }
                }
                state.error?.let { ProfileErrorText(it) }
                if (state.error == ProfileError.CameraDenied) OpenAppSettingsButton()
                Spacer(Modifier.height(2.dp))
                PrimaryButton(
                    text = stringResource(if (onBack != null) R.string.profile_save else R.string.profile_continue),
                    enabled = state.canSave,
                    tag = ProfileSetupTestTags.CONTINUE,
                    onClick = actions.onSave,
                    loading = state.busy,
                )
            }
        }
        AnimatedVisibility(state.studio != null, enter = fadeIn(AetherTheme.motion.fade()), exit = fadeOut(AetherTheme.motion.fade())) {
            state.studio?.let { AvatarStudio(it, state.busy, actions) }
        }
    }
    BackHandler(enabled = state.studio != null) { actions.onStudioCancelled() }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AvatarPicker(state: ProfileSetupUiState, actions: ProfileSetupActions) {
    val colors = AetherTheme.colors
    val eco = AetherTheme.ecoMode
    val label = stringResource(R.string.profile_avatar_label)
    val chooseLabel = stringResource(R.string.profile_photo_choose)
    val gem = remember(colors) { resolveKintsugiGemColors(colors) }
    val rendered = state.avatar
    val hasPhoto = rendered != null || state.avatarPath != null

    Column(
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        AuthConvexAvatarBezel(
            size = AVATAR_BEZEL_SIZE,
            showGlassDome = hasPhoto,
            modifier = Modifier
                .aetherTactilePress(
                    enabled = true,
                    spec = AvatarPickerTactileSpec,
                    causticColor = colors.causticGlow,
                )
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    role = Role.Button,
                    onClickLabel = chooseLabel,
                    onClick = actions.onChoosePhoto,
                )
                .semantics { contentDescription = label }
                .testTag(ProfileSetupTestTags.AVATAR),
        ) {
            when {
                rendered != null -> {
                    Image(
                        bitmap = rendered,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
                state.avatarPath != null -> {
                    val model = AvatarUiModel(
                        id = "self",
                        displayName = state.displayName.ifBlank { "?" },
                        imageUrl = "file://${state.avatarPath}",
                    )
                    AetherAvatar(model, Modifier.fillMaxSize(), size = AVATAR_INNER_SIZE, contentDescription = null)
                }
                else -> {
                    val initials = remember(state.displayName) {
                        if (state.displayName.isBlank()) "" else Monogram.initials(state.displayName)
                    }
                    KintsugiOrb(
                        modifier = Modifier.fillMaxSize().scale(KINTSUGI_FILL_SCALE),
                        primaryColor = gem.primary,
                        deepColor = gem.deep,
                        goldColor = gem.gold,
                        showOrbitalRing = false,
                        interactiveTilt = !eco,
                    ) {
                        if (initials.isNotEmpty()) {
                            Text(
                                text = initials,
                                color = Color.White,
                                fontSize = 36.sp,
                                fontWeight = FontWeight.SemiBold,
                                style = AetherTheme.typography.display.copy(
                                    shadow = Shadow(
                                        color = Color.Black.copy(alpha = 0.42f),
                                        offset = Offset(0f, 2f),
                                        blurRadius = 4f,
                                    ),
                                ),
                                maxLines = 1,
                            )
                        }
                    }
                }
            }
        }
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            AuthActionPill(
                text = chooseLabel,
                onClick = actions.onChoosePhoto,
                enabled = !state.busy,
                modifier = Modifier.testTag(ProfileSetupTestTags.CHOOSE_PHOTO),
            )
            AuthActionPill(
                text = stringResource(R.string.profile_photo_take),
                onClick = actions.onTakePhoto,
                enabled = !state.busy,
                modifier = Modifier.testTag(ProfileSetupTestTags.TAKE_PHOTO),
            )
            if (state.hasAvatar) {
                AuthActionPill(
                    text = stringResource(R.string.profile_photo_remove),
                    onClick = actions.onRemovePhoto,
                    enabled = !state.busy,
                    destructive = true,
                    modifier = Modifier.testTag(ProfileSetupTestTags.REMOVE_PHOTO),
                )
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
private fun ProfileErrorText(error: ProfileError) {
    val colors = AetherTheme.colors
    val text = when (error) {
        ProfileError.NameRequired -> stringResource(R.string.profile_error_name_required)
        ProfileError.UsernameTaken -> stringResource(R.string.profile_error_username_taken)
        ProfileError.UsernameInvalid -> stringResource(R.string.profile_error_username_invalid)
        ProfileError.CameraDenied -> stringResource(R.string.profile_error_camera)
        ProfileError.PhotoUnreadable -> stringResource(R.string.profile_error_photo)
        ProfileError.Network -> stringResource(R.string.auth_error_network)
        ProfileError.Unexpected -> stringResource(R.string.auth_error_unexpected)
    }
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(ErrorCardShape)
            .background(colors.error.copy(alpha = 0.10f))
            .border(1.dp, colors.error.copy(alpha = 0.30f), ErrorCardShape)
            .padding(horizontal = 14.dp, vertical = 10.dp),
    ) {
        Text(
            text = text,
            color = colors.error,
            style = AetherTheme.typography.bodySmall,
            modifier = Modifier.testTag(ProfileSetupTestTags.ERROR).semantics { liveRegion = LiveRegionMode.Polite },
        )
    }
}

private val AVATAR_BEZEL_SIZE = 120.dp
private val AVATAR_INNER_SIZE = 112.dp
private const val KINTSUGI_FILL_SCALE = 1.08f
private val ProfileCardShape = RoundedCornerShape(24.dp)
private val ErrorCardShape = RoundedCornerShape(14.dp)
private val AvatarPickerTactileSpec = TactilePressSpec(
    pressedScale = 0.94f,
    maxTiltDegrees = 6.0f,
    rippleMaxRadiusDp = 128f,
    hapticEvent = HapticEvent.OrbLift,
    sound = TactileSound.SoftChime,
)
private const val LTR_ISOLATE = "\u2066"
private const val POP_ISOLATE = "\u2069"
