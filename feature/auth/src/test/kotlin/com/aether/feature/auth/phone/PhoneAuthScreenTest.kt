package com.aether.feature.auth.phone

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.text.AnnotatedString
import com.aether.core.designsystem.haptics.AetherHaptics
import com.aether.core.designsystem.haptics.HapticEvent
import com.aether.core.designsystem.haptics.LocalAetherHaptics
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.feature.auth.testing.AuthSamples
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class PhoneAuthScreenTest {
    @get:Rule
    val rule = createComposeRule()

    private val log = mutableListOf<String>()

    private fun show(state: PhoneAuthUiState) = rule.setContent { AetherTheme { PhoneAuthScreen(state, AuthSamples.actions(log)) } }

    @Test
    fun thePrivacyPolicyIsLinkedOnlyOnceItHasAnAddress() {
        val opened = mutableListOf<String>()
        val handler = object : UriHandler {
            override fun openUri(uri: String) {
                opened += uri
            }
        }
        rule.setContent {
            CompositionLocalProvider(LocalUriHandler provides handler) {
                AetherTheme {
                    Column {
                        PrivacyPolicyLink("")
                        PrivacyPolicyLink("https://example.org/privacy")
                    }
                }
            }
        }
        rule.onNodeWithText("سیاست حریم خصوصی").performClick()
        assertEquals(listOf("https://example.org/privacy"), opened)
    }

    @Test
    fun countryPickerSearchesAndPicks() {
        show(AuthSamples.phone)
        rule.onNodeWithTag(PhoneAuthTestTags.COUNTRY).performClick()
        rule.onNodeWithTag(PhoneAuthTestTags.PICKER).assertIsDisplayed()
        rule.onNodeWithTag(PhoneAuthTestTags.PICKER_SEARCH).performTextInput("+49")
        rule.onNodeWithTag(PhoneAuthTestTags.country("DE")).assertIsDisplayed().performClick()
        assertEquals(listOf("country:DE"), log)
        rule.onNodeWithTag(PhoneAuthTestTags.PICKER).assertDoesNotExist()
    }

    @Test
    fun theCursorStaysWithTheDigitsWhenTheNumberIsFormatted() {
        val shown = PhoneNumberTransformation("07400 1").filter(AnnotatedString("074001"))
        assertEquals("07400 1", shown.text.text)
        assertEquals(7, shown.offsetMapping.originalToTransformed(6))
        assertEquals(6, shown.offsetMapping.transformedToOriginal(7))
        assertEquals("0740012", PhoneNumberTransformation("07400 1").filter(AnnotatedString("0740012")).text.text)
    }

    @Test
    fun continueIsOnlyEnabledForAValidNumber() {
        show(AuthSamples.phone.copy(e164 = null))
        rule.onNodeWithTag(PhoneAuthTestTags.CONTINUE).assertIsNotEnabled()
        rule.onNodeWithTag(PhoneAuthTestTags.PASSKEY_CREATE).performScrollTo().performClick()
        rule.onNodeWithTag(PhoneAuthTestTags.PASSKEY_RECOVER).performScrollTo().performClick()
        assertEquals(listOf("passkey-create", "passkey-recover"), log)
    }

    @Test
    fun codeStepShowsTheCountdownAndForwardsDigits() {
        show(AuthSamples.code)
        rule.onNodeWithText("ارسال دوباره پس از 42 ثانیه").assertIsDisplayed()
        rule.onNodeWithTag(PhoneAuthTestTags.RESEND).assertIsNotEnabled()
        rule.onNodeWithTag(PhoneAuthTestTags.CODE).performTextInput("5")
        assertTrue(log.single().startsWith("code:"))
        rule.onNodeWithTag(PhoneAuthTestTags.EDIT_NUMBER).performClick()
        assertEquals("edit", log.last())
    }

    @Test
    fun resendIsEnabledOnceTheCountdownEnds() {
        show(AuthSamples.code.copy(resendInSeconds = 0))
        rule.onNodeWithTag(PhoneAuthTestTags.RESEND).assertIsEnabled().performClick()
        assertEquals(listOf("resend"), log)
    }

    @Test
    fun pinStepMasksDigitsAndShowsTheWrongPinError() {
        show(AuthSamples.pin)
        rule.onNodeWithText("تأیید دومرحله‌ای").assertIsDisplayed()
        val pin = rule.onNodeWithTag(PhoneAuthTestTags.PIN).fetchSemanticsNode().config
        assertTrue(SemanticsProperties.Password in pin)
        assertEquals("•••", pin[SemanticsProperties.EditableText].text)
        rule.onNodeWithTag(PhoneAuthTestTags.ERROR).assertIsDisplayed()
    }

    @Test
    fun enrollmentCanBeSkipped() {
        show(AuthSamples.enroll)
        rule.onNodeWithTag(PhoneAuthTestTags.ENROLL).performScrollTo().performClick()
        rule.onNodeWithTag(PhoneAuthTestTags.ENROLL_SKIP).performScrollTo().performClick()
        assertEquals(listOf("enroll", "skip"), log)
    }

    @Test
    fun passcodeStepSupportsVisibilityToggleBackOrbAndErrorHaptic() {
        val hapticsFired = mutableListOf<HapticEvent>()
        val recordingHaptics = object : AetherHaptics {
            override fun perform(event: HapticEvent) {
                hapticsFired += event
            }

            override fun cancel() = Unit
        }
        var state by mutableStateOf(PhoneAuthUiState(step = AuthStep.Passcode))
        val actions = PhoneAuthActions(
            onSelectCountry = {},
            onNumberChanged = {},
            onSubmitNumber = {},
            onCodeChanged = {},
            onResend = {},
            onEditNumber = {},
            onPinChanged = {},
            onCreatePasskeyAccount = {},
            onRecoverWithPasskey = {},
            onEnrollPasskey = {},
            onSkipEnrollment = {},
            onPasscodeChanged = { value ->
                log += "passcode:$value"
                state = state.copy(passcode = value, error = null)
            },
            onContinuePasscode = { log += "continue-passcode" },
            onBackFromPasscode = { log += "back-passcode" },
        )
        rule.setContent {
            AetherTheme {
                CompositionLocalProvider(LocalAetherHaptics provides recordingHaptics) {
                    PhoneAuthScreen(state, actions)
                }
            }
        }
        rule.onNodeWithTag(PhoneAuthTestTags.PASSCODE_CONTINUE).assertIsNotEnabled()
        val visibilityOrb = rule.onNodeWithTag(PhoneAuthTestTags.PASSCODE_VISIBILITY)
        visibilityOrb.assert(hasContentDescription("نمایش گذرواژه")).performClick()
        visibilityOrb.assert(hasContentDescription("پنهان‌کردن گذرواژه"))
        rule.onNodeWithTag(PhoneAuthTestTags.PASSCODE_INPUT).performTextInput("sample")
        rule.onNodeWithTag(PhoneAuthTestTags.PASSCODE_CONTINUE).assertIsEnabled().performClick()
        rule.onNodeWithTag(PhoneAuthTestTags.PASSCODE_BACK).performClick()

        state = state.copy(error = AuthError.WrongPasscode)
        rule.waitForIdle()
        rule.onNodeWithTag(PhoneAuthTestTags.ERROR).assertIsDisplayed()
        assertTrue(hapticsFired.contains(HapticEvent.ErrorShake))
        assertTrue(log.contains("continue-passcode"))
        assertTrue(log.contains("back-passcode"))
    }
}
