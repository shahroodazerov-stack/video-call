package com.aether.feature.auth.number

import androidx.test.core.app.ApplicationProvider
import com.aether.core.common.dispatchers.SingleAetherDispatchers
import com.aether.core.network.http.ApiException
import com.aether.core.sync.account.PhoneVerification
import com.aether.feature.auth.phone.PhoneNumbers
import io.michaelrocks.libphonenumber.android.PhoneNumberUtil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class ChangeNumberViewModelTest {
    private val dispatcher = UnconfinedTestDispatcher()
    private val numbers = PhoneNumbers(PhoneNumberUtil.createInstance(ApplicationProvider.getApplicationContext<android.content.Context>()))
    private val requested = mutableListOf<String>()
    private val confirmed = mutableListOf<String?>()
    private val failures = ArrayDeque<ApiException>()

    private val gateway = object : ChangeNumberGateway {
        override suspend fun requestCode(phoneE164: String): PhoneVerification {
            requested += phoneE164
            return PhoneVerification("session", 600, phoneE164)
        }

        override suspend fun confirm(verification: PhoneVerification, code: String, pin: CharArray?) {
            confirmed += pin?.let(::String)
            failures.removeFirstOrNull()?.let { throw it }
        }
    }

    @Before
    fun setUp() = Dispatchers.setMain(dispatcher)

    @After
    fun tearDown() = Dispatchers.resetMain()

    private fun viewModel() = ChangeNumberViewModel(gateway, numbers, { "GB" }, SingleAetherDispatchers(dispatcher))

    @Test
    fun aLockedAccountIsAskedForItsPinAndKeepsTheCode() {
        val vm = viewModel()
        vm.onNumberChanged("07400 123456")
        vm.sendCode()
        assertEquals(listOf("+447400123456"), requested)
        failures += ApiException(423, "registration_locked")
        vm.onCodeChanged("123456")
        vm.confirm()
        assertEquals(true, vm.state.value.needsPin)
        assertEquals("123456", vm.state.value.code)
        assertNull(vm.state.value.error)
        vm.onPinChanged("246810")
        vm.confirm()
        assertEquals(listOf(null, "246810"), confirmed)
        assertEquals(ChangeNumberStep.Done, vm.state.value.step)
    }

    @Test
    fun aTakenNumberIsSaidSo() {
        val vm = viewModel()
        vm.onNumberChanged("+447400123456")
        vm.sendCode()
        failures += ApiException(409, "conflict")
        vm.onCodeChanged("123456")
        vm.confirm()
        assertEquals(ChangeNumberError.NumberTaken, vm.state.value.error)
        assertEquals(ChangeNumberStep.Code, vm.state.value.step)
    }

    @Test
    fun anInvalidNumberSendsNothing() {
        val vm = viewModel()
        vm.onNumberChanged("12")
        vm.sendCode()
        assertEquals(ChangeNumberError.InvalidNumber, vm.state.value.error)
        assertEquals(emptyList<String>(), requested)
    }
}
