package com.aether.feature.auth.number

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aether.core.designsystem.controls.AetherCeramicCard
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.feature.auth.R
import com.aether.feature.auth.phone.AuthTextField
import com.aether.feature.auth.phone.Body
import com.aether.feature.auth.phone.PrimaryButton
import com.aether.feature.auth.phone.Title
import com.aether.feature.auth.ui.AuthAtelierBackground
import com.aether.feature.auth.ui.AuthBackOrb
import com.aether.feature.auth.ui.AuthQuietLink
import com.aether.feature.auth.ui.rememberAuthErrorShakeDp

object ChangeNumberTestTags {
    const val NUMBER = "change-number-field"
    const val CODE = "change-number-code"
    const val PIN = "change-number-pin"
    const val ACTION = "change-number-action"
    const val ERROR = "change-number-error"
}

@Composable
fun ChangeNumberRoute(onBack: () -> Unit, viewModel: ChangeNumberViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    BackHandler(enabled = state.step == ChangeNumberStep.Code) { viewModel.back() }
    ChangeNumberScreen(
        state = state,
        onNumberChanged = viewModel::onNumberChanged,
        onCodeChanged = viewModel::onCodeChanged,
        onPinChanged = viewModel::onPinChanged,
        onSendCode = viewModel::sendCode,
        onConfirm = viewModel::confirm,
        onBack = { if (!viewModel.back()) onBack() },
    )
}

@Composable
fun ChangeNumberScreen(
    state: ChangeNumberUiState,
    onNumberChanged: (String) -> Unit,
    onCodeChanged: (String) -> Unit,
    onPinChanged: (String) -> Unit,
    onSendCode: () -> Unit,
    onConfirm: () -> Unit,
    onBack: () -> Unit,
) {
    val colors = AetherTheme.colors
    val errorShakeDp = rememberAuthErrorShakeDp(state.error)
    Box(Modifier.fillMaxSize()) {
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
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 24.dp, vertical = 20.dp)
                    .graphicsLayer { translationX = errorShakeDp.dp.toPx() },
                verticalArrangement = Arrangement.spacedBy(18.dp),
            ) {
                AuthBackOrb(
                    onClick = onBack,
                    contentDescription = stringResource(R.string.auth_change_back),
                    enabled = !state.busy,
                )
                Title(stringResource(R.string.auth_change_title))
                when (state.step) {
                    ChangeNumberStep.Number -> {
                        Body(stringResource(R.string.auth_change_body))
                        AetherCeramicCard(shape = ChangeNumberCardShape, modifier = Modifier.fillMaxWidth()) {
                            Box(Modifier.fillMaxWidth().padding(18.dp)) {
                                Field(
                                    state.number,
                                    onNumberChanged,
                                    R.string.auth_change_number_label,
                                    ChangeNumberTestTags.NUMBER,
                                    KeyboardType.Phone,
                                )
                            }
                        }
                        PrimaryButton(
                            text = stringResource(R.string.auth_continue),
                            enabled = state.number.isNotBlank() && !state.busy,
                            tag = ChangeNumberTestTags.ACTION,
                            onClick = onSendCode,
                            loading = state.busy,
                        )
                    }
                    ChangeNumberStep.Code -> {
                        AetherCeramicCard(shape = ChangeNumberCardShape, modifier = Modifier.fillMaxWidth()) {
                            Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                                Field(state.code, onCodeChanged, R.string.auth_code_label, ChangeNumberTestTags.CODE, KeyboardType.Number)
                                if (state.needsPin) {
                                    Body(stringResource(R.string.auth_change_pin_body))
                                    Field(
                                        state.pin,
                                        onPinChanged,
                                        R.string.auth_pin_label,
                                        ChangeNumberTestTags.PIN,
                                        KeyboardType.NumberPassword,
                                        PasswordVisualTransformation(),
                                    )
                                }
                            }
                        }
                        val complete = state.code.length == CODE_LENGTH &&
                            (!state.needsPin || state.pin.length == ChangeNumberViewModel.PIN_LENGTH)
                        PrimaryButton(
                            text = stringResource(R.string.auth_change_confirm),
                            enabled = complete && !state.busy,
                            tag = ChangeNumberTestTags.ACTION,
                            onClick = onConfirm,
                            loading = state.busy,
                        )
                    }
                    ChangeNumberStep.Done -> Body(stringResource(R.string.auth_change_done))
                }
                state.error?.let { ChangeNumberErrorBanner(it) }
                AuthQuietLink(
                    text = stringResource(R.string.auth_change_back),
                    onClick = onBack,
                    color = colors.inkSecondary,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

@Composable
private fun ChangeNumberErrorBanner(error: ChangeNumberError) {
    val colors = AetherTheme.colors
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(ErrorBoxShape)
            .background(colors.error.copy(alpha = 0.10f))
            .border(1.dp, colors.error.copy(alpha = 0.30f), ErrorBoxShape)
            .padding(horizontal = 14.dp, vertical = 10.dp),
    ) {
        Text(
            stringResource(error.text),
            color = colors.error,
            style = AetherTheme.typography.bodySmall,
            modifier = Modifier.testTag(ChangeNumberTestTags.ERROR).semantics { liveRegion = LiveRegionMode.Polite },
        )
    }
}

@Composable
private fun Field(
    value: String,
    onChange: (String) -> Unit,
    label: Int,
    tag: String,
    type: KeyboardType,
    transformation: VisualTransformation = VisualTransformation.None,
) {
    AuthTextField(
        value = value,
        onValueChange = onChange,
        label = stringResource(label),
        keyboardOptions = KeyboardOptions(keyboardType = type),
        fieldTag = tag,
        textDirection = TextDirection.Ltr,
        visualTransformation = transformation,
    )
}

private val ChangeNumberError.text: Int
    get() = when (this) {
        ChangeNumberError.InvalidNumber -> R.string.auth_error_invalid_number
        ChangeNumberError.WrongCode -> R.string.auth_error_wrong_code
        ChangeNumberError.WrongPin -> R.string.auth_error_wrong_pin
        ChangeNumberError.NumberTaken -> R.string.auth_change_error_taken
        ChangeNumberError.RateLimited -> R.string.auth_error_rate_limited
        ChangeNumberError.NotPrimary -> R.string.auth_change_error_primary
        ChangeNumberError.Network -> R.string.auth_error_network
        ChangeNumberError.Unexpected -> R.string.auth_error_unexpected
    }

private val ChangeNumberCardShape = RoundedCornerShape(24.dp)
private val ErrorBoxShape = RoundedCornerShape(14.dp)
private const val CODE_LENGTH = 6
