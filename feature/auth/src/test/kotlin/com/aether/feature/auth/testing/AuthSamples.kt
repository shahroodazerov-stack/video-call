package com.aether.feature.auth.testing

import com.aether.feature.auth.phone.AuthError
import com.aether.feature.auth.phone.AuthStep
import com.aether.feature.auth.phone.Country
import com.aether.feature.auth.phone.PhoneAuthActions
import com.aether.feature.auth.phone.PhoneAuthUiState
import kotlinx.collections.immutable.persistentListOf

object AuthSamples {
    val uk = Country("GB", "United Kingdom", 44)
    val countries = persistentListOf(
        Country("AE", "United Arab Emirates", 971),
        Country("DE", "Germany", 49),
        Country("IN", "India", 91),
        uk,
        Country("US", "United States", 1),
    )

    val phone = PhoneAuthUiState(
        countries = countries,
        country = uk,
        number = "07400123456",
        formattedNumber = "07400 123456",
        e164 = "+447400123456",
        internationalNumber = "+44 7400 123456",
    )
    val code = phone.copy(step = AuthStep.Code, code = "1234", resendInSeconds = 42)
    val pin = phone.copy(step = AuthStep.Pin, pin = "123", error = AuthError.WrongPin)
    val enroll = phone.copy(step = AuthStep.EnrollPasskey)

    fun actions(log: MutableList<String> = mutableListOf()) = PhoneAuthActions(
        onSelectCountry = { log += "country:${it.regionCode}" },
        onNumberChanged = { log += "number:$it" },
        onSubmitNumber = { log += "submit" },
        onCodeChanged = { log += "code:$it" },
        onResend = { log += "resend" },
        onEditNumber = { log += "edit" },
        onPinChanged = { log += "pin:$it" },
        onCreatePasskeyAccount = { log += "passkey-create" },
        onRecoverWithPasskey = { log += "passkey-recover" },
        onEnrollPasskey = { log += "enroll" },
        onSkipEnrollment = { log += "skip" },
    )
}
