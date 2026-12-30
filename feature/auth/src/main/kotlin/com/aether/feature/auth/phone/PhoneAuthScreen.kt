package com.aether.feature.auth.phone

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.contentType
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.controls.AetherCeramicCard
import com.aether.core.designsystem.controls.AetherCrystalButton
import com.aether.core.designsystem.controls.AetherSecondaryCeramicButton
import com.aether.core.designsystem.glass.LocalAetherHighContrast
import com.aether.core.designsystem.haptics.HapticEvent
import com.aether.core.designsystem.spatial.KintsugiOrb
import com.aether.core.designsystem.spatial.LocalSpatialLight
import com.aether.core.designsystem.spatial.SpatialLightState
import com.aether.core.designsystem.spatial.carvedCeramicSurface
import com.aether.core.designsystem.tactile.TactilePressSpec
import com.aether.core.designsystem.tactile.TactileSound
import com.aether.core.designsystem.tactile.aetherTactilePress
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.feature.auth.R
import com.aether.feature.auth.ui.AuthAtelierBackground
import com.aether.feature.auth.ui.AuthBackOrb
import com.aether.feature.auth.ui.AuthCarvedTextField
import com.aether.feature.auth.ui.AuthPasscodeVisibilityOrb
import com.aether.feature.auth.ui.AuthQuietLink
import com.aether.feature.auth.ui.rememberAuthErrorShakeDp
import com.aether.feature.auth.ui.resolveKintsugiGemColors
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.toImmutableList

object PhoneAuthTestTags {
    const val COUNTRY = "auth-country"
    const val NUMBER = "auth-number"
    const val CONTINUE = "auth-continue"
    const val PASSKEY_CREATE = "auth-passkey-create"
    const val PASSKEY_RECOVER = "auth-passkey-recover"
    const val ANONYMOUS_CREATE = "auth-anonymous-create"
    const val STEALTH_BRIDGES = "auth-stealth-bridges"
    const val PASSCODE_LOGIN = "auth-passcode-login"
    const val PASSCODE_INPUT = "auth-passcode-input"
    const val PASSCODE_VISIBILITY = "auth-passcode-visibility"
    const val PASSCODE_CONTINUE = "auth-passcode-continue"
    const val PASSCODE_NAME_INPUT = "auth-passcode-name-input"
    const val PASSCODE_SUBMIT = "auth-passcode-submit"
    const val PASSCODE_BACK = "auth-passcode-back"
    const val PICKER = "auth-country-picker"
    const val PICKER_SEARCH = "auth-country-search"
    const val CODE = "auth-code"
    const val RESEND = "auth-resend"
    const val EDIT_NUMBER = "auth-edit-number"
    const val PIN = "auth-pin"
    const val ENROLL = "auth-enroll"
    const val ENROLL_SKIP = "auth-enroll-skip"
    const val ERROR = "auth-error"
    fun country(regionCode: String) = "auth-country-$regionCode"
}

/** Every user intent of the sign-up screen. */
@Stable
class PhoneAuthActions(
    val onSelectCountry: (Country) -> Unit,
    val onNumberChanged: (String) -> Unit,
    val onSubmitNumber: () -> Unit,
    val onCodeChanged: (String) -> Unit,
    val onResend: () -> Unit,
    val onEditNumber: () -> Unit,
    val onPinChanged: (String) -> Unit,
    val onCreatePasskeyAccount: () -> Unit,
    val onRecoverWithPasskey: () -> Unit,
    val onEnrollPasskey: () -> Unit,
    val onSkipEnrollment: () -> Unit,
    val onCreateAnonymousAccount: (() -> Unit)? = null,
    val onOpenStealthBridges: (() -> Unit)? = null,
    val onOpenPasscodeLogin: (() -> Unit)? = null,
    val onPasscodeChanged: (String) -> Unit = {},
    val onContinuePasscode: () -> Unit = {},
    val onDisplayNameChanged: (String) -> Unit = {},
    val onSubmitPasscodeSignUp: () -> Unit = {},
    val onBackFromPasscode: () -> Unit = {},
)

@Composable
fun PhoneAuthScreen(state: PhoneAuthUiState, actions: PhoneAuthActions, modifier: Modifier = Modifier) {
    val colors = AetherTheme.colors
    val motion = AetherTheme.motion
    var pickerOpen by rememberSaveable { mutableStateOf(false) }
    val errorShakeDp = rememberAuthErrorShakeDp(state.error)

    Box(modifier.fillMaxSize()) {
        AuthAtelierBackground(spotlightYFraction = 0.18f)
        Column(Modifier.fillMaxSize().safeDrawingPadding()) {
            Box(Modifier.fillMaxWidth().height(3.dp)) {
                if (state.busy) {
                    LinearProgressIndicator(
                        modifier = Modifier.fillMaxWidth(),
                        color = colors.causticGlow,
                        trackColor = colors.hairline.copy(alpha = 0.35f),
                    )
                }
            }
            AnimatedContent(
                targetState = state.step,
                transitionSpec = { fadeIn(motion.fade()) togetherWith fadeOut(motion.fade()) },
                label = "auth-step",
                modifier = Modifier.weight(1f),
            ) { step ->
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 24.dp, vertical = 20.dp)
                        .graphicsLayer { translationX = errorShakeDp.dp.toPx() },
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    when (step) {
                        AuthStep.Phone -> PhoneStep(state, actions, onOpenPicker = { pickerOpen = true })
                        AuthStep.Code -> CodeStep(state, actions)
                        AuthStep.Pin -> PinStep(state, actions)
                        AuthStep.EnrollPasskey -> EnrollStep(state, actions)
                        AuthStep.Passcode -> PasscodeStep(state, actions)
                        AuthStep.PasscodeName -> PasscodeNameStep(state, actions)
                    }
                    if (step != AuthStep.Passcode) {
                        state.error?.let { ErrorText(it) }
                    }
                }
            }
        }
        AnimatedVisibility(pickerOpen, enter = fadeIn(AetherTheme.motion.fade()), exit = fadeOut(AetherTheme.motion.fade())) {
            CountryPicker(
                countries = state.countries,
                onPick = {
                    actions.onSelectCountry(it)
                    pickerOpen = false
                },
                onClose = { pickerOpen = false },
            )
        }
    }
    BackHandler(enabled = state.step == AuthStep.Code || state.step == AuthStep.Pin) { actions.onEditNumber() }
    BackHandler(enabled = state.step == AuthStep.Passcode || state.step == AuthStep.PasscodeName) { actions.onBackFromPasscode() }
}

@Composable
internal fun Title(text: String) {
    Text(
        text = text,
        style = AetherTheme.typography.headline,
        color = AetherTheme.colors.ink,
        modifier = Modifier.semantics { heading() },
    )
}

@Composable
private fun HeroTitle(text: String) {
    Text(
        text = text,
        style = AetherTheme.typography.display,
        color = AetherTheme.colors.ink,
        modifier = Modifier.semantics { heading() },
    )
}

@Composable
internal fun Body(text: String) {
    Text(text, style = AetherTheme.typography.body, color = AetherTheme.colors.inkSecondary)
}

@Composable
internal fun PrimaryButton(
    text: String,
    enabled: Boolean,
    tag: String,
    onClick: () -> Unit,
    loading: Boolean = false,
) {
    AetherCrystalButton(
        text = text,
        onClick = onClick,
        modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp).testTag(tag),
        enabled = enabled,
        loading = loading,
    )
}

@Composable
private fun PhoneStep(state: PhoneAuthUiState, actions: PhoneAuthActions, onOpenPicker: () -> Unit) {
    val colors = AetherTheme.colors
    Title(stringResource(R.string.auth_phone_title))
    Body(stringResource(R.string.auth_phone_body))
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.Bottom) {
        CountrySelectorPill(country = state.country, onOpenPicker = onOpenPicker)
        AuthTextField(
            value = state.number,
            onValueChange = actions.onNumberChanged,
            label = stringResource(R.string.auth_phone_label),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { actions.onSubmitNumber() }),
            modifier = Modifier.weight(1f),
            fieldTag = PhoneAuthTestTags.NUMBER,
            textDirection = TextDirection.Ltr,
            fieldModifier = Modifier.semantics { contentType = ContentType.PhoneNumber },
            visualTransformation = remember(state.formattedNumber) { PhoneNumberTransformation(state.formattedNumber) },
            isError = state.error == AuthError.InvalidNumber,
            enabled = !state.busy,
        )
    }
    PrimaryButton(
        text = stringResource(R.string.auth_continue),
        enabled = state.canSubmitNumber,
        tag = PhoneAuthTestTags.CONTINUE,
        onClick = actions.onSubmitNumber,
        loading = state.busy,
    )
    Row(verticalAlignment = Alignment.CenterVertically) {
        HorizontalDivider(Modifier.weight(1f), color = colors.hairline.copy(alpha = 0.65f))
        Text(
            stringResource(R.string.auth_or),
            Modifier.padding(horizontal = 14.dp),
            color = colors.inkTertiary,
            style = AetherTheme.typography.caption,
        )
        HorizontalDivider(Modifier.weight(1f), color = colors.hairline.copy(alpha = 0.65f))
    }
    AetherSecondaryCeramicButton(
        text = stringResource(R.string.auth_passkey_create),
        onClick = actions.onCreatePasskeyAccount,
        enabled = !state.busy,
        modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp).testTag(PhoneAuthTestTags.PASSKEY_CREATE),
    )
    actions.onCreateAnonymousAccount?.let { createAnonymous ->
        AetherSecondaryCeramicButton(
            text = stringResource(R.string.auth_anonymous_create),
            onClick = createAnonymous,
            enabled = !state.busy,
            modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp).testTag(PhoneAuthTestTags.ANONYMOUS_CREATE),
        )
    }
    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        AuthQuietLink(
            text = stringResource(R.string.auth_passkey_recover),
            onClick = actions.onRecoverWithPasskey,
            enabled = !state.busy,
            color = colors.accent,
            modifier = Modifier.fillMaxWidth().testTag(PhoneAuthTestTags.PASSKEY_RECOVER),
        )
        actions.onOpenStealthBridges?.let { openBridges ->
            AuthQuietLink(
                text = stringResource(R.string.auth_stealth_bridges),
                onClick = openBridges,
                enabled = !state.busy,
                color = colors.inkSecondary,
                modifier = Modifier.fillMaxWidth().testTag(PhoneAuthTestTags.STEALTH_BRIDGES),
            )
        }
        PrivacyPolicyLink(stringResource(com.aether.core.designsystem.R.string.aether_privacy_policy_url))
        actions.onOpenPasscodeLogin?.let { openPasscode ->
            AuthQuietLink(
                text = stringResource(R.string.auth_passcode_link),
                onClick = openPasscode,
                enabled = !state.busy,
                color = colors.inkSecondary,
                style = AetherTheme.typography.labelSmall,
                modifier = Modifier.fillMaxWidth().testTag(PhoneAuthTestTags.PASSCODE_LOGIN),
            )
        }
    }
}

@Composable
private fun CountrySelectorPill(country: Country?, onOpenPicker: () -> Unit) {
    val colors = AetherTheme.colors
    val light = LocalSpatialLight.current
    val eco = AetherTheme.ecoMode
    val highContrastBorder = colors.ink.takeIf { LocalAetherHighContrast.current }
    val description = country?.let { stringResource(R.string.auth_country_button, it.name, it.dialPrefix) }.orEmpty()
    val wellBase = if (colors.isDark) lerp(colors.surface, colors.canvas, 0.28f) else colors.surface
    val rimColor = highContrastBorder ?: if (colors.isDark) colors.specularHighlight.copy(alpha = 0.42f) else colors.hairline

    Row(
        modifier = Modifier
            .heightIn(min = 58.dp)
            .aetherTactilePress(
                enabled = true,
                spec = CountryPillTactileSpec,
                causticColor = colors.specularHighlight,
            )
            .carvedCeramicSurface(
                shape = CountryPillShape,
                surfaceColor = wellBase,
                elevatedTint = colors.surfaceElevated,
                bevelLightColor = colors.ceramicBevelLight,
                bevelShadowColor = colors.ceramicBevelShadow,
                light = light,
                eco = eco,
                highContrastBorder = highContrastBorder,
            )
            .border(1.dp, rimColor, CountryPillShape)
            .clip(CountryPillShape)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                role = Role.Button,
                onClick = onOpenPicker,
            )
            .padding(horizontal = 14.dp)
            .semantics { contentDescription = description }
            .testTag(PhoneAuthTestTags.COUNTRY),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(country?.flag.orEmpty(), style = AetherTheme.typography.title)
        Text(
            country?.dialPrefix.orEmpty(),
            style = AetherTheme.typography.bodyEmphasis.copy(textDirection = TextDirection.Ltr),
            color = colors.ink,
        )
    }
}

/** The policy one agrees to by signing up; absent until the build is given its address. */
@Composable
internal fun PrivacyPolicyLink(url: String) {
    if (url.isBlank()) return
    val uriHandler = LocalUriHandler.current
    AuthQuietLink(
        text = stringResource(R.string.auth_privacy_policy),
        onClick = { uriHandler.openUri(url) },
        color = AetherTheme.colors.inkSecondary,
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun CodeStep(state: PhoneAuthUiState, actions: PhoneAuthActions) {
    val colors = AetherTheme.colors
    AuthBackOrb(
        onClick = actions.onEditNumber,
        contentDescription = stringResource(R.string.auth_passcode_back),
        enabled = !state.busy,
    )
    Spacer(Modifier.height(4.dp))
    Title(stringResource(R.string.auth_code_title))
    Body(stringResource(R.string.auth_code_body, "\u2066${state.internationalNumber ?: state.e164.orEmpty()}\u2069"))
    if (state.pinAccepted) {
        Text(stringResource(R.string.auth_code_pin_accepted), color = colors.accent, style = AetherTheme.typography.bodySmall)
    }
    Spacer(Modifier.height(4.dp))
    DigitBoxes(
        value = state.code,
        onValueChange = actions.onCodeChanged,
        label = stringResource(R.string.auth_code_label),
        masked = false,
        enabled = !state.busy,
        isError = state.error == AuthError.WrongCode || state.error == AuthError.CodeExpired,
        tag = PhoneAuthTestTags.CODE,
    )
    Row(horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
        AuthQuietLink(
            text = stringResource(R.string.auth_code_wrong_number),
            onClick = actions.onEditNumber,
            color = colors.accent,
            modifier = Modifier.testTag(PhoneAuthTestTags.EDIT_NUMBER),
        )
        val waiting = state.resendInSeconds > 0
        AuthQuietLink(
            text = if (waiting) {
                stringResource(R.string.auth_code_resend_in, state.resendInSeconds)
            } else {
                stringResource(R.string.auth_code_resend)
            },
            onClick = actions.onResend,
            enabled = !waiting && !state.busy,
            color = colors.accent,
            modifier = Modifier.testTag(PhoneAuthTestTags.RESEND),
        )
    }
}

@Composable
private fun PinStep(state: PhoneAuthUiState, actions: PhoneAuthActions) {
    AuthBackOrb(
        onClick = actions.onEditNumber,
        contentDescription = stringResource(R.string.auth_passcode_back),
        enabled = !state.busy,
    )
    Spacer(Modifier.height(4.dp))
    Title(stringResource(R.string.auth_pin_title))
    Body(stringResource(R.string.auth_pin_body))
    Spacer(Modifier.height(4.dp))
    DigitBoxes(
        value = state.pin,
        onValueChange = actions.onPinChanged,
        label = stringResource(R.string.auth_pin_label),
        masked = true,
        enabled = !state.busy,
        isError = state.error == AuthError.WrongPin,
        tag = PhoneAuthTestTags.PIN,
    )
    AuthQuietLink(
        text = stringResource(R.string.auth_code_wrong_number),
        onClick = actions.onEditNumber,
        color = AetherTheme.colors.accent,
        modifier = Modifier.testTag(PhoneAuthTestTags.EDIT_NUMBER),
    )
}

@Composable
private fun EnrollStep(state: PhoneAuthUiState, actions: PhoneAuthActions) {
    val colors = AetherTheme.colors
    val eco = AetherTheme.ecoMode
    val gem = remember(colors) { resolveKintsugiGemColors(colors) }
    Spacer(Modifier.height(12.dp))
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        KintsugiOrb(
            modifier = Modifier.size(88.dp),
            primaryColor = gem.primary,
            deepColor = gem.deep,
            goldColor = gem.gold,
            showOrbitalRing = false,
            interactiveTilt = !eco,
        )
    }
    Spacer(Modifier.height(8.dp))
    Title(stringResource(R.string.auth_enroll_title))
    Body(stringResource(R.string.auth_enroll_body))
    Spacer(Modifier.height(8.dp))
    PrimaryButton(
        text = stringResource(R.string.auth_enroll_create),
        enabled = !state.busy,
        tag = PhoneAuthTestTags.ENROLL,
        onClick = actions.onEnrollPasskey,
        loading = state.busy,
    )
    AuthQuietLink(
        text = stringResource(R.string.auth_enroll_skip),
        onClick = actions.onSkipEnrollment,
        enabled = !state.busy,
        color = colors.inkSecondary,
        modifier = Modifier.fillMaxWidth().testTag(PhoneAuthTestTags.ENROLL_SKIP),
    )
}

@Composable
private fun PasscodeStep(state: PhoneAuthUiState, actions: PhoneAuthActions) {
    val colors = AetherTheme.colors
    var passcodeVisible by rememberSaveable { mutableStateOf(false) }

    AuthBackOrb(
        onClick = actions.onBackFromPasscode,
        contentDescription = stringResource(R.string.auth_passcode_back),
        enabled = !state.busy,
        modifier = Modifier.testTag(PhoneAuthTestTags.PASSCODE_BACK),
    )
    Spacer(Modifier.height(4.dp))
    HeroTitle(stringResource(R.string.auth_passcode_title))
    Body(stringResource(R.string.auth_passcode_body))
    Spacer(Modifier.height(4.dp))
    AuthTextField(
        value = state.passcode,
        onValueChange = actions.onPasscodeChanged,
        label = stringResource(R.string.auth_passcode_label),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword, imeAction = ImeAction.Next),
        keyboardActions = KeyboardActions(onNext = { actions.onContinuePasscode() }, onDone = { actions.onContinuePasscode() }),
        fieldTag = PhoneAuthTestTags.PASSCODE_INPUT,
        textDirection = TextDirection.Ltr,
        visualTransformation = if (passcodeVisible) VisualTransformation.None else PasswordVisualTransformation(),
        isError = state.error == AuthError.WrongPasscode,
        centerText = true,
        enabled = !state.busy,
        trailingContent = {
            AuthPasscodeVisibilityOrb(
                visible = passcodeVisible,
                onToggle = { passcodeVisible = !passcodeVisible },
                enabled = !state.busy,
                modifier = Modifier.testTag(PhoneAuthTestTags.PASSCODE_VISIBILITY),
            )
        },
    )
    PrimaryButton(
        text = stringResource(R.string.auth_continue),
        enabled = state.canContinuePasscode,
        tag = PhoneAuthTestTags.PASSCODE_CONTINUE,
        onClick = actions.onContinuePasscode,
        loading = state.busy,
    )
    state.error?.let { ErrorText(it) }
    Spacer(Modifier.height(4.dp))
    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        AuthQuietLink(
            text = stringResource(R.string.auth_passkey_create),
            onClick = actions.onCreatePasskeyAccount,
            enabled = !state.busy,
            color = colors.inkSecondary,
            modifier = Modifier.fillMaxWidth(),
        )
        actions.onOpenStealthBridges?.let { openBridges ->
            AuthQuietLink(
                text = stringResource(R.string.auth_stealth_bridges),
                onClick = openBridges,
                enabled = !state.busy,
                color = colors.inkSecondary,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun PasscodeNameStep(state: PhoneAuthUiState, actions: PhoneAuthActions) {
    AuthBackOrb(
        onClick = actions.onBackFromPasscode,
        contentDescription = stringResource(R.string.auth_passcode_back),
        enabled = !state.busy,
        modifier = Modifier.testTag(PhoneAuthTestTags.PASSCODE_BACK),
    )
    Spacer(Modifier.height(12.dp))
    HeroTitle(stringResource(R.string.auth_passcode_name_title))
    Body(stringResource(R.string.auth_passcode_name_body))
    Spacer(Modifier.height(10.dp))
    AuthTextField(
        value = state.displayName,
        onValueChange = actions.onDisplayNameChanged,
        label = stringResource(R.string.auth_passcode_name_label),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Text, imeAction = ImeAction.Done),
        keyboardActions = KeyboardActions(onDone = { actions.onSubmitPasscodeSignUp() }),
        fieldTag = PhoneAuthTestTags.PASSCODE_NAME_INPUT,
        enabled = !state.busy,
    )
    Spacer(Modifier.height(6.dp))
    PrimaryButton(
        text = stringResource(R.string.auth_passcode_enter),
        enabled = state.canSubmitPasscodeName,
        tag = PhoneAuthTestTags.PASSCODE_SUBMIT,
        onClick = actions.onSubmitPasscodeSignUp,
        loading = state.busy,
    )
}

/** Six sculpted carved-ceramic digit cells over one invisible text field (OTP/PIN); [masked] shows dots instead of digits. */
@Composable
private fun DigitBoxes(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    masked: Boolean,
    enabled: Boolean,
    isError: Boolean,
    tag: String,
) {
    BasicTextField(
        value = value,
        onValueChange = onValueChange,
        enabled = enabled,
        singleLine = true,
        keyboardOptions = KeyboardOptions(
            keyboardType = if (masked) KeyboardType.NumberPassword else KeyboardType.Number,
            imeAction = ImeAction.Done,
        ),
        modifier = Modifier
            .fillMaxWidth()
            .semantics {
                contentDescription = label
                if (!masked) contentType = ContentType.SmsOtpCode
            }
            .testTag(tag),
        decorationBox = {
            // Codes and PINs read left to right in every locale.
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                DigitCells(value = value, masked = masked, isError = isError)
            }
        },
    )
}

@Composable
private fun DigitCells(value: String, masked: Boolean, isError: Boolean) {
    val colors = AetherTheme.colors
    val eco = AetherTheme.ecoMode
    val light = if (eco) SpatialLightState.StudioDefault else LocalSpatialLight.current
    val highContrastBorder = colors.ink.takeIf { LocalAetherHighContrast.current }
    val wellBase = if (colors.isDark) lerp(colors.surface, colors.canvas, 0.28f) else colors.surface

    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally)) {
        repeat(CELLS) { index ->
            val char = value.getOrNull(index)
            val active = index == value.length
            val borderModifier = when {
                isError -> Modifier.border(1.25.dp, colors.error.copy(alpha = 0.85f), DigitCellShape)
                active -> Modifier.border(
                    width = 1.5.dp,
                    brush = Brush.linearGradient(listOf(colors.specularHighlight, colors.causticGlow)),
                    shape = DigitCellShape,
                )
                char != null -> Modifier.border(
                    width = 1.dp,
                    color = if (colors.isDark) colors.specularHighlight.copy(alpha = 0.45f) else colors.accent.copy(alpha = 0.45f),
                    shape = DigitCellShape,
                )
                else -> Modifier.border(
                    width = 1.dp,
                    color = if (colors.isDark) colors.specularHighlight.copy(alpha = 0.22f) else colors.hairline,
                    shape = DigitCellShape,
                )
            }
            Box(
                modifier = Modifier
                    .weight(1f)
                    .widthIn(max = 50.dp)
                    .height(58.dp)
                    .carvedCeramicSurface(
                        shape = DigitCellShape,
                        surfaceColor = wellBase,
                        elevatedTint = colors.surfaceElevated,
                        bevelLightColor = colors.ceramicBevelLight,
                        bevelShadowColor = colors.ceramicBevelShadow,
                        light = light,
                        eco = eco,
                        highContrastBorder = highContrastBorder,
                    )
                    .then(borderModifier),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = when {
                        char == null -> ""
                        masked -> "\u2022"
                        else -> char.toString()
                    },
                    style = AetherTheme.typography.title,
                    color = colors.ink,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

@Composable
private fun ErrorText(error: AuthError) {
    val colors = AetherTheme.colors
    val text = when (error) {
        AuthError.InvalidNumber -> stringResource(R.string.auth_error_invalid_number)
        AuthError.WrongCode -> stringResource(R.string.auth_error_wrong_code)
        AuthError.CodeExpired -> stringResource(R.string.auth_error_code_expired)
        is AuthError.RateLimited -> error.retryAfterSeconds?.let { stringResource(R.string.auth_error_rate_limited_seconds, it.toInt()) }
            ?: stringResource(R.string.auth_error_rate_limited)
        AuthError.WrongPin -> stringResource(R.string.auth_error_wrong_pin)
        AuthError.WrongPasscode -> stringResource(R.string.auth_error_wrong_passcode)
        AuthError.AccountSuspended -> stringResource(R.string.auth_error_suspended)
        AuthError.SmsUnavailable -> stringResource(R.string.auth_error_sms_unavailable)
        AuthError.NoPasskey -> stringResource(R.string.auth_error_no_passkey)
        AuthError.PasskeyFailed -> stringResource(R.string.auth_error_passkey_failed)
        AuthError.PasskeyInUse -> stringResource(R.string.auth_error_passkey_in_use)
        AuthError.Network -> stringResource(R.string.auth_error_network)
        AuthError.Unexpected -> stringResource(R.string.auth_error_unexpected)
    }
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(ErrorSurfaceShape)
            .background(colors.error.copy(alpha = 0.10f))
            .border(1.dp, colors.error.copy(alpha = 0.30f), ErrorSurfaceShape)
            .padding(horizontal = 14.dp, vertical = 10.dp),
    ) {
        Text(
            text = text,
            color = colors.error,
            style = AetherTheme.typography.bodySmall,
            modifier = Modifier.testTag(PhoneAuthTestTags.ERROR).semantics { liveRegion = LiveRegionMode.Polite },
        )
    }
}

@Composable
private fun CountryPicker(countries: ImmutableList<Country>, onPick: (Country) -> Unit, onClose: () -> Unit) {
    val colors = AetherTheme.colors
    var query by rememberSaveable { mutableStateOf("") }
    val filtered = remember(countries, query) { CountrySearch.filter(countries, query).toImmutableList() }
    BackHandler(onBack = onClose)
    Box(Modifier.fillMaxSize().testTag(PhoneAuthTestTags.PICKER)) {
        AuthAtelierBackground(spotlightYFraction = 0.14f)
        Column(Modifier.fillMaxSize().safeDrawingPadding()) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 14.dp),
                verticalAlignment = Alignment.Bottom,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                AuthTextField(
                    value = query,
                    onValueChange = { query = it },
                    label = stringResource(R.string.auth_country_search),
                    modifier = Modifier.weight(1f),
                    fieldTag = PhoneAuthTestTags.PICKER_SEARCH,
                )
                AuthQuietLink(
                    text = stringResource(R.string.auth_country_close),
                    onClick = onClose,
                    color = colors.accent,
                    modifier = Modifier.padding(bottom = 4.dp),
                )
            }
            if (filtered.isEmpty()) {
                Text(stringResource(R.string.auth_country_empty, query), Modifier.padding(24.dp), color = colors.inkSecondary)
            }
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(horizontal = 20.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(filtered, key = { it.regionCode }) { country ->
                    AetherCeramicCard(
                        shape = CountryRowShape,
                        onClick = { onPick(country) },
                        modifier = Modifier.fillMaxWidth().testTag(PhoneAuthTestTags.country(country.regionCode)),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = 16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(14.dp),
                        ) {
                            Text(country.flag, style = AetherTheme.typography.title)
                            Text(country.name, Modifier.weight(1f), style = AetherTheme.typography.body, color = colors.ink)
                            Text(
                                country.dialPrefix,
                                style = AetherTheme.typography.bodyEmphasis.copy(textDirection = TextDirection.Ltr),
                                color = colors.inkSecondary,
                            )
                        }
                    }
                }
            }
        }
    }
}

private const val CELLS = 6
private val CountryPillShape = RoundedCornerShape(16.dp)
private val CountryRowShape = RoundedCornerShape(18.dp)
private val DigitCellShape = RoundedCornerShape(14.dp)
private val ErrorSurfaceShape = RoundedCornerShape(14.dp)
private val CountryPillTactileSpec = TactilePressSpec(
    pressedScale = 0.96f,
    maxTiltDegrees = 4.0f,
    rippleMaxRadiusDp = 96f,
    hapticEvent = HapticEvent.CeramicTap,
    sound = TactileSound.CeramicClick,
)

/**
 * Recessed carved-ceramic text field with caption label above it (avoiding Material's floating-label letter-spacing
 * interpolation quirks) and directional turquoise-gold specular focus glow.
 */
@Composable
internal fun AuthTextField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    keyboardActions: KeyboardActions = KeyboardActions.Default,
    fieldTag: String = "",
    textDirection: TextDirection = TextDirection.Content,
    fieldModifier: Modifier = Modifier,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    isError: Boolean = false,
    centerText: Boolean = false,
    enabled: Boolean = true,
    trailingContent: (@Composable () -> Unit)? = null,
) {
    AuthCarvedTextField(
        value = value,
        onValueChange = onValueChange,
        label = label,
        modifier = modifier,
        keyboardOptions = keyboardOptions,
        keyboardActions = keyboardActions,
        fieldTag = fieldTag,
        textDirection = textDirection,
        fieldModifier = fieldModifier,
        visualTransformation = visualTransformation,
        isError = isError,
        centerText = centerText,
        enabled = enabled,
        trailingContent = trailingContent,
    )
}
