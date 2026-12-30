package com.aether.feature.auth.phone

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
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
import androidx.compose.material3.Icon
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
import com.aether.core.designsystem.controls.AetherButton
import com.aether.core.designsystem.controls.AetherMeter
import com.aether.core.designsystem.controls.AetherQuietButton
import com.aether.core.designsystem.controls.AetherRow
import com.aether.core.designsystem.controls.AetherTextField
import com.aether.core.designsystem.controls.AetherTray
import com.aether.core.designsystem.controls.BackPebble
import com.aether.core.designsystem.controls.BubbleLoader
import com.aether.core.designsystem.controls.BubbleSatellites
import com.aether.core.designsystem.controls.EmptyState
import com.aether.core.designsystem.controls.LocalAetherHighContrast
import com.aether.core.designsystem.controls.PlayBubble
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.icon.image
import com.aether.core.designsystem.matter.MatterShape
import com.aether.core.designsystem.matter.squish
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.feature.auth.R
import com.aether.feature.auth.ui.AuthPage
import com.aether.feature.auth.ui.AuthTextField
import com.aether.feature.auth.ui.Body
import com.aether.feature.auth.ui.Centered
import com.aether.feature.auth.ui.OtherWay
import com.aether.feature.auth.ui.PeekPebble
import com.aether.feature.auth.ui.PrimaryButton
import com.aether.feature.auth.ui.Problem
import com.aether.feature.auth.ui.Title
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
    val motion = AetherTheme.motion
    var pickerOpen by rememberSaveable { mutableStateOf(false) }
    Box(modifier.fillMaxSize().background(AetherTheme.colors.canvas)) {
        AnimatedContent(
            targetState = state.step,
            transitionSpec = {
                (fadeIn(motion.fade()) + scaleIn(motion.orbBloom(), initialScale = STEP_FROM)) togetherWith
                    (fadeOut(motion.fade()) + scaleOut(motion.fade(), targetScale = STEP_TO))
            },
            label = "auth-step",
        ) { step ->
            AuthPage(
                onBack = when (step) {
                    AuthStep.Phone, AuthStep.EnrollPasskey -> null
                    AuthStep.Code, AuthStep.Pin -> actions.onEditNumber
                    AuthStep.Passcode, AuthStep.PasscodeName -> actions.onBackFromPasscode
                },
                backLabel = stringResource(R.string.auth_passcode_back),
                backModifier = Modifier.testTag(PhoneAuthTestTags.PASSCODE_BACK),
                error = state.error,
            ) {
                when (step) {
                    AuthStep.Phone -> PhoneStep(state, actions, onOpenPicker = { pickerOpen = true })
                    AuthStep.Code -> CodeStep(state, actions)
                    AuthStep.Pin -> PinStep(state, actions)
                    AuthStep.EnrollPasskey -> EnrollStep(state, actions)
                    AuthStep.Passcode -> PasscodeStep(state, actions)
                    AuthStep.PasscodeName -> PasscodeNameStep(state, actions)
                }
            }
        }
        AnimatedVisibility(pickerOpen, enter = fadeIn(motion.fade()), exit = fadeOut(motion.fade())) {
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
private fun PhoneStep(state: PhoneAuthUiState, actions: PhoneAuthActions, onOpenPicker: () -> Unit) {
    Spacer(Modifier.height(20.dp))
    Title(stringResource(R.string.auth_phone_title))
    Body(stringResource(R.string.auth_phone_body))
    // Phone numbers read left to right, so the country code stands on their left.
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        Row(
            Modifier.padding(top = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.Bottom,
        ) {
            CountryPebble(country = state.country, onClick = onOpenPicker)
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
    }
    state.error?.let { AuthProblem(it) }
    PrimaryButton(
        text = stringResource(R.string.auth_continue),
        enabled = state.canSubmitNumber,
        tag = PhoneAuthTestTags.CONTINUE,
        onClick = actions.onSubmitNumber,
        loading = state.busy,
    )
    Text(
        stringResource(R.string.auth_or),
        style = AetherTheme.typography.label,
        color = AetherTheme.colors.inkSecondary,
        textAlign = TextAlign.Center,
        modifier = Modifier.fillMaxWidth(),
    )
    AetherQuietButton(
        text = stringResource(R.string.auth_passkey_create),
        onClick = actions.onCreatePasskeyAccount,
        enabled = !state.busy,
        modifier = Modifier.fillMaxWidth().testTag(PhoneAuthTestTags.PASSKEY_CREATE),
    )
    actions.onCreateAnonymousAccount?.let { createAnonymous ->
        AetherQuietButton(
            text = stringResource(R.string.auth_anonymous_create),
            onClick = createAnonymous,
            enabled = !state.busy,
            modifier = Modifier.fillMaxWidth().testTag(PhoneAuthTestTags.ANONYMOUS_CREATE),
        )
    }
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        OtherWay(
            text = stringResource(R.string.auth_passkey_recover),
            onClick = actions.onRecoverWithPasskey,
            enabled = !state.busy,
            modifier = Modifier.testTag(PhoneAuthTestTags.PASSKEY_RECOVER),
        )
        actions.onOpenStealthBridges?.let { openBridges ->
            OtherWay(
                text = stringResource(R.string.auth_stealth_bridges),
                onClick = openBridges,
                enabled = !state.busy,
                modifier = Modifier.testTag(PhoneAuthTestTags.STEALTH_BRIDGES),
            )
        }
        PrivacyPolicyLink(stringResource(com.aether.core.designsystem.R.string.aether_privacy_policy_url))
        actions.onOpenPasscodeLogin?.let { openPasscode ->
            OtherWay(
                text = stringResource(R.string.auth_passcode_link),
                onClick = openPasscode,
                enabled = !state.busy,
                modifier = Modifier.testTag(PhoneAuthTestTags.PASSCODE_LOGIN),
            )
        }
    }
}

/** The flag and calling code of the chosen country; pressing it lets one choose another. */
@Composable
private fun CountryPebble(country: Country?, onClick: () -> Unit) {
    val description = country?.let { stringResource(R.string.auth_country_button, it.name, it.dialPrefix) }.orEmpty()
    AetherTray(
        onClick = onClick,
        shape = MatterShape.Capsule,
        matter = AetherTheme.matter.control,
        modifier = Modifier.semantics { contentDescription = description }.testTag(PhoneAuthTestTags.COUNTRY),
    ) {
        Row(
            Modifier.heightIn(min = 54.dp).padding(horizontal = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(country?.flag.orEmpty(), style = AetherTheme.typography.title)
            Text(country?.dialPrefix.orEmpty(), style = AetherTheme.typography.bodyEmphasis, color = AetherTheme.colors.ink)
        }
    }
}

/** The policy one agrees to by signing up; absent until the build is given its address. */
@Composable
internal fun PrivacyPolicyLink(url: String) {
    if (url.isBlank()) return
    val uriHandler = LocalUriHandler.current
    OtherWay(text = stringResource(R.string.auth_privacy_policy), onClick = { uriHandler.openUri(url) })
}

@Composable
private fun CodeStep(state: PhoneAuthUiState, actions: PhoneAuthActions) {
    Title(stringResource(R.string.auth_code_title))
    Body(stringResource(R.string.auth_code_body, "\u2066${state.internationalNumber ?: state.e164.orEmpty()}\u2069"))
    if (state.pinAccepted) Body(stringResource(R.string.auth_code_pin_accepted))
    Spacer(Modifier.height(4.dp))
    DigitWells(
        value = state.code,
        onValueChange = actions.onCodeChanged,
        label = stringResource(R.string.auth_code_label),
        masked = false,
        enabled = !state.busy,
        isError = state.error == AuthError.WrongCode || state.error == AuthError.CodeExpired,
        tag = PhoneAuthTestTags.CODE,
    )
    state.error?.let { AuthProblem(it) }
    if (state.busy) Centered { BubbleLoader() }
    Row(horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
        OtherWay(
            text = stringResource(R.string.auth_code_wrong_number),
            onClick = actions.onEditNumber,
            modifier = Modifier.testTag(PhoneAuthTestTags.EDIT_NUMBER),
        )
        val waiting = state.resendInSeconds > 0
        OtherWay(
            text = if (waiting) {
                stringResource(R.string.auth_code_resend_in, state.resendInSeconds)
            } else {
                stringResource(R.string.auth_code_resend)
            },
            onClick = actions.onResend,
            enabled = !waiting && !state.busy,
            modifier = Modifier.testTag(PhoneAuthTestTags.RESEND),
        )
    }
}

@Composable
private fun PinStep(state: PhoneAuthUiState, actions: PhoneAuthActions) {
    Title(stringResource(R.string.auth_pin_title))
    Body(stringResource(R.string.auth_pin_body))
    Spacer(Modifier.height(4.dp))
    DigitWells(
        value = state.pin,
        onValueChange = actions.onPinChanged,
        label = stringResource(R.string.auth_pin_label),
        masked = true,
        enabled = !state.busy,
        isError = state.error == AuthError.WrongPin,
        tag = PhoneAuthTestTags.PIN,
    )
    state.error?.let { AuthProblem(it) }
    if (state.busy) Centered { BubbleLoader() }
    OtherWay(
        text = stringResource(R.string.auth_code_wrong_number),
        onClick = actions.onEditNumber,
        modifier = Modifier.testTag(PhoneAuthTestTags.EDIT_NUMBER),
    )
}

@Composable
private fun EnrollStep(state: PhoneAuthUiState, actions: PhoneAuthActions) {
    Centered(Modifier.padding(top = 28.dp, bottom = 20.dp)) {
        Box(contentAlignment = Alignment.Center) {
            BubbleSatellites(around = ENROLL_BUBBLE)
            PlayBubble(size = ENROLL_BUBBLE, seed = 4.4f, thickness = ENROLL_FILM) {
                Icon(AetherIcon.Lock.image, contentDescription = null, tint = AetherTheme.colors.ink, modifier = Modifier.size(64.dp))
            }
        }
    }
    Title(stringResource(R.string.auth_enroll_title))
    Body(stringResource(R.string.auth_enroll_body))
    state.error?.let { AuthProblem(it) }
    Spacer(Modifier.height(8.dp))
    PrimaryButton(
        text = stringResource(R.string.auth_enroll_create),
        enabled = !state.busy,
        tag = PhoneAuthTestTags.ENROLL,
        onClick = actions.onEnrollPasskey,
        loading = state.busy,
    )
    Centered {
        OtherWay(
            text = stringResource(R.string.auth_enroll_skip),
            onClick = actions.onSkipEnrollment,
            enabled = !state.busy,
            modifier = Modifier.testTag(PhoneAuthTestTags.ENROLL_SKIP),
        )
    }
}

@Composable
private fun PasscodeStep(state: PhoneAuthUiState, actions: PhoneAuthActions) {
    var visible by rememberSaveable { mutableStateOf(false) }
    Title(stringResource(R.string.auth_passcode_title))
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
        visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
        isError = state.error == AuthError.WrongPasscode,
        enabled = !state.busy,
        trailingContent = {
            PeekPebble(
                visible = visible,
                onToggle = { visible = !visible },
                enabled = !state.busy,
                modifier = Modifier.testTag(PhoneAuthTestTags.PASSCODE_VISIBILITY),
            )
        },
    )
    state.error?.let { AuthProblem(it) }
    PrimaryButton(
        text = stringResource(R.string.auth_continue),
        enabled = state.canContinuePasscode,
        tag = PhoneAuthTestTags.PASSCODE_CONTINUE,
        onClick = actions.onContinuePasscode,
        loading = state.busy,
    )
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        OtherWay(stringResource(R.string.auth_passkey_create), actions.onCreatePasskeyAccount, enabled = !state.busy)
        actions.onOpenStealthBridges?.let { openBridges ->
            OtherWay(stringResource(R.string.auth_stealth_bridges), openBridges, enabled = !state.busy)
        }
    }
}

@Composable
private fun PasscodeNameStep(state: PhoneAuthUiState, actions: PhoneAuthActions) {
    Title(stringResource(R.string.auth_passcode_name_title))
    Body(stringResource(R.string.auth_passcode_name_body))
    Spacer(Modifier.height(4.dp))
    AuthTextField(
        value = state.displayName,
        onValueChange = actions.onDisplayNameChanged,
        label = stringResource(R.string.auth_passcode_name_label),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Text, imeAction = ImeAction.Done),
        keyboardActions = KeyboardActions(onDone = { actions.onSubmitPasscodeSignUp() }),
        fieldTag = PhoneAuthTestTags.PASSCODE_NAME_INPUT,
        enabled = !state.busy,
    )
    state.error?.let { AuthProblem(it) }
    PrimaryButton(
        text = stringResource(R.string.auth_passcode_enter),
        enabled = state.canSubmitPasscodeName,
        tag = PhoneAuthTestTags.PASSCODE_SUBMIT,
        onClick = actions.onSubmitPasscodeSignUp,
        loading = state.busy,
    )
}

@Composable
private fun AuthProblem(error: AuthError) {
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
    Problem(text, PhoneAuthTestTags.ERROR)
}

@Composable
private fun CountryPicker(countries: ImmutableList<Country>, onPick: (Country) -> Unit, onClose: () -> Unit) {
    val colors = AetherTheme.colors
    var query by rememberSaveable { mutableStateOf("") }
    val filtered = remember(countries, query) { CountrySearch.filter(countries, query).toImmutableList() }
    BackHandler(onBack = onClose)
    Column(Modifier.fillMaxSize().background(colors.canvas).safeDrawingPadding().testTag(PhoneAuthTestTags.PICKER)) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            BackPebble(onClose, contentDescription = stringResource(R.string.auth_country_close))
            val hint = stringResource(R.string.auth_country_search)
            AetherTextField(
                value = query,
                onValueChange = { query = it },
                placeholder = hint,
                leading = { Icon(AetherIcon.Search.image, contentDescription = null, modifier = Modifier.size(20.dp)) },
                modifier = Modifier.weight(1f).semantics { contentDescription = hint }.testTag(PhoneAuthTestTags.PICKER_SEARCH),
            )
        }
        if (filtered.isEmpty()) {
            EmptyState(icon = AetherIcon.Search.image, title = stringResource(R.string.auth_country_empty, query))
        }
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(vertical = 6.dp)) {
            items(filtered, key = { it.regionCode }) { country ->
                AetherRow(
                    title = country.name,
                    onClick = { onPick(country) },
                    leading = { Text(country.flag, style = AetherTheme.typography.headline) },
                    trailing = {
                        Text(
                            country.dialPrefix,
                            style = AetherTheme.typography.body.copy(textDirection = TextDirection.Ltr),
                            color = colors.inkSecondary,
                        )
                    },
                    modifier = Modifier.testTag(PhoneAuthTestTags.country(country.regionCode)),
                )
            }
        }
    }
}

private const val STEP_FROM = 0.92f
private const val STEP_TO = 1.05f
private val ENROLL_BUBBLE = 212.dp
private const val ENROLL_FILM = 0.2f
