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
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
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
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.feature.auth.R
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
    Box(modifier.fillMaxSize().background(colors.canvas)) {
        Column(Modifier.fillMaxSize().safeDrawingPadding()) {
            Box(Modifier.fillMaxWidth().height(3.dp)) {
                if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth(), color = colors.accent, trackColor = colors.hairline)
            }
            AnimatedContent(
                targetState = state.step,
                transitionSpec = { fadeIn(motion.fade()) togetherWith fadeOut(motion.fade()) },
                label = "auth-step",
                modifier = Modifier.weight(1f),
            ) { step ->
                Column(
                    Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = 24.dp),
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
                    state.error?.let { ErrorText(it) }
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
    Text(text, style = AetherTheme.typography.headline, color = AetherTheme.colors.ink, modifier = Modifier.semantics { heading() })
}

@Composable
internal fun Body(text: String) {
    Text(text, style = AetherTheme.typography.body, color = AetherTheme.colors.inkSecondary)
}

@Composable
internal fun PrimaryButton(text: String, enabled: Boolean, tag: String, onClick: () -> Unit) {
    val colors = AetherTheme.colors
    Button(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp).testTag(tag),
        shape = RoundedCornerShape(28.dp),
        colors = ButtonDefaults.buttonColors(containerColor = colors.accent, contentColor = colors.onAccent),
    ) { Text(text, style = AetherTheme.typography.bodyEmphasis) }
}

@Composable
private fun PhoneStep(state: PhoneAuthUiState, actions: PhoneAuthActions, onOpenPicker: () -> Unit) {
    val colors = AetherTheme.colors
    Title(stringResource(R.string.auth_phone_title))
    Body(stringResource(R.string.auth_phone_body))
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        val country = state.country
        val description = country?.let { stringResource(R.string.auth_country_button, it.name, it.dialPrefix) }.orEmpty()
        Row(
            Modifier
                .heightIn(min = 56.dp)
                .border(1.dp, colors.hairline, RoundedCornerShape(16.dp))
                .clickable(onClick = onOpenPicker)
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
        )
    }
    PrimaryButton(stringResource(R.string.auth_continue), state.canSubmitNumber, PhoneAuthTestTags.CONTINUE, actions.onSubmitNumber)
    Row(verticalAlignment = Alignment.CenterVertically) {
        HorizontalDivider(Modifier.weight(1f), color = colors.hairline)
        Text(
            stringResource(R.string.auth_or),
            Modifier.padding(horizontal = 12.dp),
            color = colors.inkTertiary,
            style = AetherTheme.typography.caption,
        )
        HorizontalDivider(Modifier.weight(1f), color = colors.hairline)
    }
    OutlinedButton(
        onClick = actions.onCreatePasskeyAccount,
        enabled = !state.busy,
        modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp).testTag(PhoneAuthTestTags.PASSKEY_CREATE),
        shape = RoundedCornerShape(28.dp),
    ) { Text(stringResource(R.string.auth_passkey_create), color = colors.ink) }
    TextButton(
        onClick = actions.onRecoverWithPasskey,
        enabled = !state.busy,
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(PhoneAuthTestTags.PASSKEY_RECOVER),
    ) { Text(stringResource(R.string.auth_passkey_recover), color = colors.accent) }
    actions.onCreateAnonymousAccount?.let { createAnonymous ->
        OutlinedButton(
            onClick = createAnonymous,
            enabled = !state.busy,
            modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp).testTag(PhoneAuthTestTags.ANONYMOUS_CREATE),
            shape = RoundedCornerShape(28.dp),
        ) { Text(stringResource(R.string.auth_anonymous_create), color = colors.ink) }
    }
    actions.onOpenStealthBridges?.let { openBridges ->
        TextButton(
            onClick = openBridges,
            enabled = !state.busy,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(PhoneAuthTestTags.STEALTH_BRIDGES),
        ) { Text(stringResource(R.string.auth_stealth_bridges), color = colors.inkSecondary) }
    }
    PrivacyPolicyLink(stringResource(com.aether.core.designsystem.R.string.aether_privacy_policy_url))
    actions.onOpenPasscodeLogin?.let { openPasscode ->
        TextButton(
            onClick = openPasscode,
            enabled = !state.busy,
            modifier = Modifier.fillMaxWidth().heightIn(min = 44.dp).testTag(PhoneAuthTestTags.PASSCODE_LOGIN),
        ) {
            Text(
                stringResource(R.string.auth_passcode_link),
                color = colors.inkTertiary,
                style = AetherTheme.typography.caption,
            )
        }
    }
}

/** The policy one agrees to by signing up; absent until the build is given its address. */
@Composable
internal fun PrivacyPolicyLink(url: String) {
    if (url.isBlank()) return
    val uriHandler = LocalUriHandler.current
    TextButton(onClick = { uriHandler.openUri(url) }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
        Text(stringResource(R.string.auth_privacy_policy), color = AetherTheme.colors.inkSecondary)
    }
}

@Composable
private fun CodeStep(state: PhoneAuthUiState, actions: PhoneAuthActions) {
    val colors = AetherTheme.colors
    Title(stringResource(R.string.auth_code_title))
    Body(stringResource(R.string.auth_code_body, "\u2066${state.internationalNumber ?: state.e164.orEmpty()}\u2069"))
    if (state.pinAccepted) {
        Text(stringResource(R.string.auth_code_pin_accepted), color = colors.accent, style = AetherTheme.typography.bodySmall)
    }
    DigitBoxes(
        value = state.code,
        onValueChange = actions.onCodeChanged,
        label = stringResource(R.string.auth_code_label),
        masked = false,
        enabled = !state.busy,
        tag = PhoneAuthTestTags.CODE,
    )
    Row(horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
        TextButton(onClick = actions.onEditNumber, modifier = Modifier.testTag(PhoneAuthTestTags.EDIT_NUMBER)) {
            Text(stringResource(R.string.auth_code_wrong_number), color = colors.accent)
        }
        val waiting = state.resendInSeconds > 0
        TextButton(
            onClick = actions.onResend,
            enabled = !waiting && !state.busy,
            modifier = Modifier.testTag(PhoneAuthTestTags.RESEND),
        ) {
            Text(
                if (waiting) {
                    stringResource(R.string.auth_code_resend_in, state.resendInSeconds)
                } else {
                    stringResource(R.string.auth_code_resend)
                },
                color = if (waiting) colors.inkTertiary else colors.accent,
            )
        }
    }
}

@Composable
private fun PinStep(state: PhoneAuthUiState, actions: PhoneAuthActions) {
    Title(stringResource(R.string.auth_pin_title))
    Body(stringResource(R.string.auth_pin_body))
    DigitBoxes(
        value = state.pin,
        onValueChange = actions.onPinChanged,
        label = stringResource(R.string.auth_pin_label),
        masked = true,
        enabled = !state.busy,
        tag = PhoneAuthTestTags.PIN,
    )
    TextButton(onClick = actions.onEditNumber, modifier = Modifier.testTag(PhoneAuthTestTags.EDIT_NUMBER)) {
        Text(stringResource(R.string.auth_code_wrong_number), color = AetherTheme.colors.accent)
    }
}

@Composable
private fun EnrollStep(state: PhoneAuthUiState, actions: PhoneAuthActions) {
    Title(stringResource(R.string.auth_enroll_title))
    Body(stringResource(R.string.auth_enroll_body))
    Spacer(Modifier.height(8.dp))
    PrimaryButton(stringResource(R.string.auth_enroll_create), !state.busy, PhoneAuthTestTags.ENROLL, actions.onEnrollPasskey)
    TextButton(
        onClick = actions.onSkipEnrollment,
        enabled = !state.busy,
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(PhoneAuthTestTags.ENROLL_SKIP),
    ) { Text(stringResource(R.string.auth_enroll_skip), color = AetherTheme.colors.accent) }
}

@Composable
private fun PasscodeStep(state: PhoneAuthUiState, actions: PhoneAuthActions) {
    Title(stringResource(R.string.auth_passcode_title))
    Body(stringResource(R.string.auth_passcode_body))
    AuthTextField(
        value = state.passcode,
        onValueChange = actions.onPasscodeChanged,
        label = stringResource(R.string.auth_passcode_label),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword, imeAction = ImeAction.Next),
        keyboardActions = KeyboardActions(onNext = { actions.onContinuePasscode() }, onDone = { actions.onContinuePasscode() }),
        fieldTag = PhoneAuthTestTags.PASSCODE_INPUT,
        textDirection = TextDirection.Ltr,
        visualTransformation = PasswordVisualTransformation(),
    )
    PrimaryButton(
        text = stringResource(R.string.auth_continue),
        enabled = state.canContinuePasscode,
        tag = PhoneAuthTestTags.PASSCODE_CONTINUE,
        onClick = actions.onContinuePasscode,
    )
    TextButton(
        onClick = actions.onBackFromPasscode,
        enabled = !state.busy,
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(PhoneAuthTestTags.PASSCODE_BACK),
    ) { Text(stringResource(R.string.auth_passcode_back), color = AetherTheme.colors.inkSecondary) }
}

@Composable
private fun PasscodeNameStep(state: PhoneAuthUiState, actions: PhoneAuthActions) {
    Title(stringResource(R.string.auth_passcode_name_title))
    Body(stringResource(R.string.auth_passcode_name_body))
    AuthTextField(
        value = state.displayName,
        onValueChange = actions.onDisplayNameChanged,
        label = stringResource(R.string.auth_passcode_name_label),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Text, imeAction = ImeAction.Done),
        keyboardActions = KeyboardActions(onDone = { actions.onSubmitPasscodeSignUp() }),
        fieldTag = PhoneAuthTestTags.PASSCODE_NAME_INPUT,
    )
    PrimaryButton(
        text = stringResource(R.string.auth_passcode_enter),
        enabled = state.canSubmitPasscodeName,
        tag = PhoneAuthTestTags.PASSCODE_SUBMIT,
        onClick = actions.onSubmitPasscodeSignUp,
    )
    TextButton(
        onClick = actions.onBackFromPasscode,
        enabled = !state.busy,
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(PhoneAuthTestTags.PASSCODE_BACK),
    ) { Text(stringResource(R.string.auth_passcode_back), color = AetherTheme.colors.inkSecondary) }
}

/** Six digit cells over one invisible text field (OTP/PIN); [masked] shows dots instead of digits. */
@Composable
private fun DigitBoxes(value: String, onValueChange: (String) -> Unit, label: String, masked: Boolean, enabled: Boolean, tag: String) {
    BasicTextField(
        value = value,
        onValueChange = onValueChange,
        enabled = enabled,
        singleLine = true,
        keyboardOptions = KeyboardOptions(
            keyboardType = if (masked) KeyboardType.NumberPassword else KeyboardType.Number,
            imeAction = ImeAction.Done,
        ),
        modifier = Modifier.fillMaxWidth().semantics {
            contentDescription = label
            if (!masked) contentType = ContentType.SmsOtpCode
        }.testTag(tag),
        decorationBox = {
            // Codes and PINs read left to right in every locale.
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) { DigitCells(value, masked) }
        },
    )
}

@Composable
private fun DigitCells(value: String, masked: Boolean) {
    val colors = AetherTheme.colors
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally)) {
        repeat(CELLS) { index ->
            val char = value.getOrNull(index)
            val active = index == value.length
            Box(
                Modifier
                    .size(width = 46.dp, height = 56.dp)
                    .background(colors.surfaceElevated, RoundedCornerShape(14.dp))
                    .border(if (active) 2.dp else 1.dp, if (active) colors.accent else colors.hairline, RoundedCornerShape(14.dp)),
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
    Text(
        text,
        color = AetherTheme.colors.error,
        style = AetherTheme.typography.bodySmall,
        modifier = Modifier.testTag(PhoneAuthTestTags.ERROR).semantics { liveRegion = LiveRegionMode.Polite },
    )
}

@Composable
private fun CountryPicker(countries: ImmutableList<Country>, onPick: (Country) -> Unit, onClose: () -> Unit) {
    val colors = AetherTheme.colors
    var query by rememberSaveable { mutableStateOf("") }
    val filtered = remember(countries, query) { CountrySearch.filter(countries, query).toImmutableList() }
    BackHandler(onBack = onClose)
    Column(Modifier.fillMaxSize().background(colors.canvas).safeDrawingPadding().testTag(PhoneAuthTestTags.PICKER)) {
        Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            AuthTextField(
                value = query,
                onValueChange = { query = it },
                label = stringResource(R.string.auth_country_search),
                modifier = Modifier.weight(1f),
                fieldTag = PhoneAuthTestTags.PICKER_SEARCH,
            )
            TextButton(onClick = onClose) { Text(stringResource(R.string.auth_country_close), color = colors.accent) }
        }
        if (filtered.isEmpty()) {
            Text(stringResource(R.string.auth_country_empty, query), Modifier.padding(24.dp), color = colors.inkSecondary)
        }
        LazyColumn(Modifier.fillMaxSize()) {
            items(filtered, key = { it.regionCode }) { country ->
                Row(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = 56.dp)
                        .clickable { onPick(country) }
                        .padding(horizontal = 24.dp)
                        .testTag(PhoneAuthTestTags.country(country.regionCode)),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    Text(country.flag, style = AetherTheme.typography.title)
                    Text(country.name, Modifier.weight(1f), style = AetherTheme.typography.body, color = colors.ink)
                    Text(country.dialPrefix, style = AetherTheme.typography.body, color = colors.inkSecondary)
                }
            }
        }
    }
}

private const val CELLS = 6

/**
 * Text field whose label is a caption above it: Material's floating label interpolates between type-scale entries
 * that the Aether ramp defines with mixed sp/em letter spacing (see the settings text field).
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
) {
    val colors = AetherTheme.colors
    Column(modifier) {
        Text(label, style = AetherTheme.typography.labelSmall, color = colors.inkSecondary, modifier = Modifier.padding(bottom = 4.dp))
        androidx.compose.material3.OutlinedTextField(
            value = value,
            onValueChange = onValueChange,
            singleLine = true,
            keyboardOptions = keyboardOptions,
            keyboardActions = keyboardActions,
            visualTransformation = visualTransformation,
            textStyle = AetherTheme.typography.body.copy(color = colors.ink, textDirection = textDirection),
            modifier = fieldModifier.fillMaxWidth().testTag(fieldTag).semantics { contentDescription = label },
        )
    }
}
