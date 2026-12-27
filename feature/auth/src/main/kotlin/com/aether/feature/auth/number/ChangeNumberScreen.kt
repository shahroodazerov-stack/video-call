package com.aether.feature.auth.number

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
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
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.feature.auth.R
import com.aether.feature.auth.phone.AuthTextField
import com.aether.feature.auth.phone.Body
import com.aether.feature.auth.phone.PrimaryButton
import com.aether.feature.auth.phone.Title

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
    Column(
        Modifier.fillMaxSize().background(AetherTheme.colors.canvas).safeDrawingPadding()
            .verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth(), color = AetherTheme.colors.accent)
        Title(stringResource(R.string.auth_change_title))
        when (state.step) {
            ChangeNumberStep.Number -> {
                Body(stringResource(R.string.auth_change_body))
                Field(state.number, onNumberChanged, R.string.auth_change_number_label, ChangeNumberTestTags.NUMBER, KeyboardType.Phone)
                PrimaryButton(
                    stringResource(R.string.auth_continue),
                    state.number.isNotBlank() && !state.busy,
                    ChangeNumberTestTags.ACTION,
                    onSendCode,
                )
            }
            ChangeNumberStep.Code -> {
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
                val complete = state.code.length == CODE_LENGTH &&
                    (!state.needsPin || state.pin.length == ChangeNumberViewModel.PIN_LENGTH)
                PrimaryButton(stringResource(R.string.auth_change_confirm), complete && !state.busy, ChangeNumberTestTags.ACTION, onConfirm)
            }
            ChangeNumberStep.Done -> Body(stringResource(R.string.auth_change_done))
        }
        state.error?.let {
            Text(
                stringResource(it.text),
                color = AetherTheme.colors.error,
                style = AetherTheme.typography.bodySmall,
                modifier = Modifier.testTag(ChangeNumberTestTags.ERROR).semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
        TextButton(onClick = onBack, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.auth_change_back), color = AetherTheme.colors.accent)
        }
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

private const val CODE_LENGTH = 6
