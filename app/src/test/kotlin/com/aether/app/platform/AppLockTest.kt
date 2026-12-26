package com.aether.app.platform

import com.aether.core.common.time.Clock
import com.aether.core.crypto.applock.AppLockState
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AppLockTest {
    private val clock = mockk<Clock>(relaxed = true)

    @Test
    fun `a cold start with the lock on begins locked`() = runTest(UnconfinedTestDispatcher()) {
        val lock = AppLock(clock)
        lock.start(MutableStateFlow(true), backgroundScope)
        assertEquals(AppLockState.Locked, lock.state.value)
        lock.engine.onAuthenticated()
        assertEquals(AppLockState.Unlocked, lock.state.value)
    }

    @Test
    fun `turning the lock on while using the app does not lock at once`() = runTest(UnconfinedTestDispatcher()) {
        val enabled = MutableStateFlow(false)
        val lock = AppLock(clock)
        lock.start(enabled, backgroundScope)
        assertEquals(AppLockState.Disabled, lock.state.value)
        enabled.value = true
        assertEquals(AppLockState.Unlocked, lock.state.value)
    }
}
