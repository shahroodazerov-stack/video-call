package com.aether.feature.settings.security

import com.aether.core.common.dispatchers.SingleAetherDispatchers
import com.aether.core.common.time.FakeClock
import com.aether.core.crypto.keystore.InMemorySecureBlobStore
import com.aether.core.crypto.primitives.Argon2Params
import com.aether.core.database.prefs.SecurityPreferences
import com.aether.core.database.prefs.SecurityPreferencesRepository
import com.aether.feature.settings.testing.MainDispatcherExtension
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith

@ExtendWith(MainDispatcherExtension::class)
class PinReminderTest {
    private val fast = Argon2Params(iterations = 1, memoryKiB = 64, parallelism = 1)
    private val clock = FakeClock()
    private val settings = MutableStateFlow(SecurityPreferences())
    private val preferences = mockk<SecurityPreferencesRepository> { every { preferences } returns settings }
    private val pins = TwoStepPinManager(
        InMemorySecureBlobStore(),
        object : TwoStepVerificationGateway {
            override suspend fun setRegistrationLock(token: ByteArray?) = Unit

            override suspend fun accountPhoneNumber(): String? = null
        },
        clock,
        SingleAetherDispatchers(Dispatchers.Unconfined),
        fast,
        lockParams = fast,
    )

    @Test
    fun `due only when enabled, reminders on and a week has passed`() {
        val now = 10 * PinReminderPolicy.INTERVAL_MILLIS
        val status = TwoStepPinStatus(enabled = true, lastVerifiedAtMillis = now - PinReminderPolicy.INTERVAL_MILLIS)
        assertTrue(PinReminderPolicy.isDue(status, remindersOn = true, nowMillis = now))
        assertFalse(PinReminderPolicy.isDue(status, remindersOn = false, nowMillis = now))
        assertFalse(PinReminderPolicy.isDue(status.copy(enabled = false), remindersOn = true, nowMillis = now))
        assertFalse(PinReminderPolicy.isDue(status.copy(lastVerifiedAtMillis = now - 1), remindersOn = true, nowMillis = now))
        assertFalse(PinReminderPolicy.isDue(status.copy(lockedUntilMillis = now + 1), remindersOn = true, nowMillis = now))
    }

    @Test
    fun `a wrong PIN keeps the reminder open and a correct one closes it`() = runTest {
        runBlocking { pins.enable(PIN.toCharArray()) }
        clock.advanceBy(PinReminderPolicy.INTERVAL_MILLIS)
        val vm = PinReminderViewModel(pins, preferences, clock)
        val job = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect {} }

        assertTrue(vm.state.value.due)
        vm.verify("000000".toCharArray())
        runBlocking { pins.refresh() }
        assertTrue(vm.state.value.due)
        assertEquals(true, vm.state.value.wrongAttemptsLeft?.let { it > 0 })

        vm.verify(PIN.toCharArray())
        runBlocking { pins.refresh() }
        assertFalse(vm.state.value.due)
        assertNull(vm.state.value.wrongAttemptsLeft)
        job.cancel()
    }

    @Test
    fun `later hides it and turning reminders off never shows it`() = runTest {
        runBlocking { pins.enable(PIN.toCharArray()) }
        clock.advanceBy(PinReminderPolicy.INTERVAL_MILLIS)
        val vm = PinReminderViewModel(pins, preferences, clock)
        val job = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect {} }
        assertTrue(vm.state.value.due)
        settings.value = SecurityPreferences(twoStepPinReminders = false)
        assertFalse(vm.state.value.due)
        settings.value = SecurityPreferences()
        vm.later()
        assertFalse(vm.state.value.due)
        job.cancel()
    }

    private companion object {
        const val PIN = "482915"
    }
}
