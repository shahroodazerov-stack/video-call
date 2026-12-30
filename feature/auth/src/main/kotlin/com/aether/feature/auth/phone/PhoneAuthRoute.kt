package com.aether.feature.auth.phone

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalContext
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aether.feature.auth.passkey.CredentialManagerCeremony
import com.aether.feature.auth.sms.SmsUserConsentEffect

@Composable
fun PhoneAuthRoute(
    onExit: (AuthExit) -> Unit,
    onOpenStealthBridges: () -> Unit = {},
    viewModel: PhoneAuthViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val ceremony = remember(context) { CredentialManagerCeremony(context) }
    val currentOnExit by rememberUpdatedState(onExit)
    val currentOnOpenStealth by rememberUpdatedState(onOpenStealthBridges)
    LaunchedEffect(viewModel) { viewModel.exit.collect { currentOnExit(it) } }
    SmsUserConsentEffect(listening = state.step == AuthStep.Code) { viewModel.onCodeChanged(it) }
    val actions = remember(viewModel, ceremony) {
        PhoneAuthActions(
            onSelectCountry = { viewModel.selectCountry(it) },
            onNumberChanged = { viewModel.onNumberChanged(it) },
            onSubmitNumber = viewModel::submitNumber,
            onCodeChanged = viewModel::onCodeChanged,
            onResend = viewModel::resendCode,
            onEditNumber = viewModel::editNumber,
            onPinChanged = viewModel::onPinChanged,
            onCreatePasskeyAccount = { viewModel.createPasskeyAccount(ceremony) },
            onRecoverWithPasskey = { viewModel.recoverWithPasskey(ceremony) },
            onEnrollPasskey = { viewModel.enrollPasskey(ceremony) },
            onSkipEnrollment = viewModel::skipPasskeyEnrollment,
            onCreateAnonymousAccount = viewModel::createAnonymousAccount,
            onOpenStealthBridges = { currentOnOpenStealth() },
            onOpenPasscodeLogin = viewModel::openPasscodeLogin,
            onPasscodeChanged = viewModel::onPasscodeChanged,
            onContinuePasscode = viewModel::continueFromPasscode,
            onDisplayNameChanged = viewModel::onDisplayNameChanged,
            onSubmitPasscodeSignUp = viewModel::submitPasscodeSignUp,
            onBackFromPasscode = viewModel::backFromPasscode,
        )
    }
    PhoneAuthScreen(state, actions)
}
