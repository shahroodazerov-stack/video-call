package com.aether.feature.auth.number

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextDirection
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aether.feature.auth.R
import com.aether.feature.auth.ui.AuthPage
import com.aether.feature.auth.ui.AuthTextField
import com.aether.feature.auth.ui.Body
import com.aether.feature.auth.ui.PrimaryButton
import com.aether.feature.auth.ui.Problem
import com.aether.feature.auth.ui.Title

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
    AuthPage(onBack = onBack, backLabel = stringResource(R.string.auth_change_back), error = state.error?.name) {
        Title(stringResource(R.string.auth_change_title))
        when (state.step) {
            ChangeNumberStep.Number -> {
                Body(stringResource(R.string.auth_change_body))
                Field(
                    state.number,
                    onNumberChanged,
                    R.string.auth_change_number_label,
                    ChangeNumberTestTags.NUMBER,
                    KeyboardType.Phone,
                )
                state.error?.let { Problem(stringResource(it.text), ChangeNumberTestTags.ERROR) }
                PrimaryButton(
                    text = stringResource(R.string.auth_continue),
                    enabled = state.number.isNotBlank() && !state.busy,
                    tag = ChangeNumberTestTags.ACTION,
                    onClick = onSendCode,
                    loading = state.busy,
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
                state.error?.let { Problem(stringResource(it.text), ChangeNumberTestTags.ERROR) }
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
