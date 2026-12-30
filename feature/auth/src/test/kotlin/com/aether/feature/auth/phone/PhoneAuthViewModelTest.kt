package com.aether.feature.auth.phone

import androidx.lifecycle.SavedStateHandle
import androidx.test.core.app.ApplicationProvider
import com.aether.core.common.dispatchers.SingleAetherDispatchers
import com.aether.core.network.http.ApiException
import com.aether.feature.auth.passkey.NoPasskeyException
import com.aether.feature.auth.passkey.PasskeyCancelledException
import com.aether.feature.auth.testing.FakeAuthRepository
import com.aether.feature.auth.testing.InstantCeremony
import io.michaelrocks.libphonenumber.android.PhoneNumberUtil
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class PhoneAuthViewModelTest {
    private val dispatcher = UnconfinedTestDispatcher()
    private val repository = FakeAuthRepository()
    private val numbers = PhoneNumbers(PhoneNumberUtil.createInstance(ApplicationProvider.getApplicationContext<android.content.Context>()))

    @Before
    fun setUp() = Dispatchers.setMain(dispatcher)

    @After
    fun tearDown() = Dispatchers.resetMain()

    private fun viewModel(saved: SavedStateHandle = SavedStateHandle()) =
        PhoneAuthViewModel(repository, numbers, { "GB" }, SingleAetherDispatchers(dispatcher), saved)

    private fun test(block: suspend TestScope.() -> Unit) = runTest(dispatcher) { block() }

    private fun PhoneAuthViewModel.enterValidNumber() {
        onNumberChanged("07400 123456")
        submitNumber()
    }

    @Test
    fun preselectsTheDeviceRegionAndValidatesAsTheUserTypes() = test {
        val vm = viewModel()
        assertEquals("GB", vm.state.value.country?.regionCode)
        assertTrue(vm.state.value.countries.size > 200)
        vm.onNumberChanged("07400 12")
        assertNull(vm.state.value.e164)
        assertFalse(vm.state.value.canSubmitNumber)
        vm.submitNumber()
        assertEquals(AuthError.InvalidNumber, vm.state.value.error)
        assertTrue(repository.requested.isEmpty())
        vm.onNumberChanged("07400123456")
        assertEquals("07400123456", vm.state.value.number)
        assertEquals("07400 123456", vm.state.value.formattedNumber)
        assertEquals("+447400123456", vm.state.value.e164)
        assertEquals("+44 7400 123456", vm.state.value.internationalNumber)
        vm.selectCountry(vm.state.value.countries.single { it.regionCode == "US" })
        assertNull(vm.state.value.e164)
    }

    @Test
    fun aPastedInternationalNumberPicksItsCountry() = test {
        val vm = viewModel()
        vm.onNumberChanged("+49 30 901820")
        assertEquals("DE", vm.state.value.country?.regionCode)
        assertEquals("30901820", vm.state.value.number)
        assertEquals("+4930901820", vm.state.value.e164)
    }

    @Test
    fun goingBackDropsACodeRequestStillInFlight() = test {
        val vm = viewModel()
        vm.enterValidNumber()
        advanceTimeBy(61_000)
        val gate = CompletableDeferred<Unit>()
        repository.requestGate = gate
        vm.resendCode()
        assertTrue(vm.state.value.busy)
        vm.editNumber()
        gate.complete(Unit)
        assertEquals(AuthStep.Phone, vm.state.value.step)
        assertFalse(vm.state.value.busy)
    }

    @Test
    fun aRestartedProcessStillAcceptsTheCode() = test {
        val saved = SavedStateHandle()
        viewModel(saved).enterValidNumber()
        val vm = viewModel(saved)
        assertEquals(AuthStep.Code, vm.state.value.step)
        assertEquals("+44 7400 123456", vm.state.value.internationalNumber)
        vm.onCodeChanged("123456")
        assertEquals("session-1", repository.verified.single().first)
        assertEquals(AuthStep.EnrollPasskey, viewModel(saved).state.value.step)
    }

    @Test
    fun codeIsVerifiedAutomaticallyAtSixDigitsThenPasskeyEnrollmentIsOffered() = test {
        val vm = viewModel()
        vm.enterValidNumber()
        assertEquals(listOf("+447400123456"), repository.requested)
        assertEquals(AuthStep.Code, vm.state.value.step)
        assertEquals(PhoneAuthViewModel.RESEND_SECONDS, vm.state.value.resendInSeconds)
        vm.onCodeChanged("12345")
        assertTrue(repository.verified.isEmpty())
        vm.onCodeChanged("123456")
        assertEquals("123456", repository.verified.single().second)
        assertNull(repository.verified.single().third)
        assertEquals(AuthStep.EnrollPasskey, vm.state.value.step)
        vm.skipPasskeyEnrollment()
        assertEquals(AuthExit.ProfileSetup, vm.exit.first())
    }

    @Test
    fun resendUnlocksAfterTheCountdown() = test {
        val vm = viewModel()
        vm.enterValidNumber()
        vm.resendCode()
        assertEquals(1, repository.requested.size)
        advanceTimeBy(PhoneAuthViewModel.RESEND_SECONDS * 1_000L + 1)
        assertEquals(0, vm.state.value.resendInSeconds)
        vm.resendCode()
        assertEquals(2, repository.requested.size)
    }

    @Test
    fun wrongCodeClearsTheFieldAndKeepsTheSession() = test {
        val vm = viewModel()
        vm.enterValidNumber()
        repository.verifyFailures += ApiException(401, "bad_code")
        vm.onCodeChanged("000000")
        assertEquals(AuthError.WrongCode, vm.state.value.error)
        assertEquals("", vm.state.value.code)
        vm.onCodeChanged("123456")
        assertEquals(listOf("session-1", "session-1"), repository.verified.map { it.first })
        assertEquals(AuthStep.EnrollPasskey, vm.state.value.step)
    }

    @Test
    fun registrationLockedAccountAsksForThePinThenRetriesWithAFreshCodeAndTheToken() = test {
        val vm = viewModel()
        vm.enterValidNumber()
        repository.verifyFailures += ApiException(423, "registration_locked")
        vm.onCodeChanged("111111")
        assertEquals(AuthStep.Pin, vm.state.value.step)
        assertNull(vm.state.value.error)

        vm.onPinChanged("24681")
        assertTrue(repository.pins.isEmpty())
        vm.onPinChanged("246810")
        assertEquals(listOf("246810" to "+447400123456"), repository.pins)
        assertEquals(2, repository.requested.size)
        assertEquals(AuthStep.Code, vm.state.value.step)
        assertTrue(vm.state.value.pinAccepted)

        vm.onCodeChanged("222222")
        val (session, code, token) = repository.verified.last()
        assertEquals("session-2", session)
        assertEquals("222222", code)
        assertNotNull(token)
        assertArrayEquals(ByteArray(32) { "246810"[it % 6].code.toByte() }, token)
        assertEquals(AuthStep.EnrollPasskey, vm.state.value.step)
    }

    @Test
    fun aWrongPinReturnsToThePinStepWithAnError() = test {
        val vm = viewModel()
        vm.enterValidNumber()
        repository.verifyFailures += ApiException(423, "registration_locked")
        repository.verifyFailures += ApiException(423, "registration_locked")
        vm.onCodeChanged("111111")
        vm.onPinChanged("999999")
        vm.onCodeChanged("222222")
        assertEquals(AuthStep.Pin, vm.state.value.step)
        assertEquals(AuthError.WrongPin, vm.state.value.error)
        assertEquals("", vm.state.value.pin)
    }

    @Test
    fun tooManyAttemptsConsumesTheCodeAndRateLimitsAreReported() = test {
        val vm = viewModel()
        repository.requestFailures += ApiException(429, "rate_limited", retryAfterMillis = 30_000)
        vm.enterValidNumber()
        assertEquals(AuthError.RateLimited(30), vm.state.value.error)
        assertEquals(AuthStep.Phone, vm.state.value.step)
        vm.submitNumber()
        repository.verifyFailures += ApiException(429, "rate_limited")
        vm.onCodeChanged("000000")
        assertEquals(AuthError.CodeExpired, vm.state.value.error)
        assertEquals(0, vm.state.value.resendInSeconds)
        repository.requestFailures += IOException("offline")
        vm.resendCode()
        assertEquals(AuthError.Network, vm.state.value.error)
    }

    @Test
    fun editNumberReturnsToThePhoneStep() = test {
        val vm = viewModel()
        vm.enterValidNumber()
        vm.editNumber()
        assertEquals(AuthStep.Phone, vm.state.value.step)
        assertEquals("+447400123456", vm.state.value.e164)
    }

    @Test
    fun passkeyAccountsExitToProfileSetupAndCancellationIsSilent() = test {
        val vm = viewModel()
        repository.passkeyFailure = PasskeyCancelledException()
        vm.createPasskeyAccount(InstantCeremony)
        assertNull(vm.state.value.error)
        assertFalse(vm.state.value.busy)
        repository.passkeyFailure = NoPasskeyException()
        vm.recoverWithPasskey(InstantCeremony)
        assertEquals(AuthError.NoPasskey, vm.state.value.error)
        repository.passkeyFailure = ApiException(409, "conflict")
        vm.createPasskeyAccount(InstantCeremony)
        assertEquals(AuthError.PasskeyInUse, vm.state.value.error)
        repository.passkeyFailure = null
        vm.recoverWithPasskey(InstantCeremony)
        assertEquals(AuthExit.ProfileSetup, vm.exit.first())
        assertEquals(listOf("create", "recover", "create", "recover"), repository.passkeyCalls)
    }

    @Test
    fun passkeyEnrollmentAfterPhoneSignUpExits() = test {
        val vm = viewModel()
        vm.enterValidNumber()
        vm.onCodeChanged("123456")
        vm.enrollPasskey(InstantCeremony)
        assertEquals(AuthExit.ProfileSetup, vm.exit.first())
        assertEquals(listOf("enroll"), repository.passkeyCalls)
    }

    @Test
    fun anonymousAccountExitsToProfileSetupAndMapsErrors() = test {
        val vm = viewModel()
        repository.anonymousFailure = IOException("blackout")
        vm.createAnonymousAccount()
        assertEquals(AuthError.Network, vm.state.value.error)
        assertFalse(vm.state.value.busy)

        repository.anonymousFailure = null
        vm.createAnonymousAccount()
        assertEquals(AuthExit.ProfileSetup, vm.exit.first())
        assertEquals(2, repository.anonymousCalls)
    }

    @Test
    fun passcodeSignUpCollectsNameAndDropsDirectlyToHome() = test {
        val vm = viewModel()
        vm.openPasscodeLogin()
        assertEquals(AuthStep.Passcode, vm.state.value.step)
        assertFalse(vm.state.value.canContinuePasscode)

        vm.onPasscodeChanged("994411")
        assertTrue(vm.state.value.canContinuePasscode)
        vm.continueFromPasscode()
        assertEquals(AuthStep.PasscodeName, vm.state.value.step)
        assertFalse(vm.state.value.canSubmitPasscodeName)

        vm.onDisplayNameChanged("آرش")
        assertTrue(vm.state.value.canSubmitPasscodeName)

        repository.passcodeFailure = ApiException(401, "invalid_passcode")
        vm.submitPasscodeSignUp()
        assertEquals(AuthStep.Passcode, vm.state.value.step)
        assertEquals(AuthError.WrongPasscode, vm.state.value.error)
        assertEquals("", vm.state.value.passcode)

        vm.onPasscodeChanged("994411")
        vm.continueFromPasscode()
        repository.passcodeFailure = null
        vm.submitPasscodeSignUp()
        assertEquals(AuthExit.Home, vm.exit.first())
        assertEquals(listOf("994411" to "آرش", "994411" to "آرش"), repository.passcodeCalls)
        assertEquals("", vm.state.value.passcode)
    }
}
