package com.aether.feature.auth.server

import androidx.lifecycle.SavedStateHandle
import com.aether.core.network.server.ServerCode
import com.aether.core.network.server.ServerCodeStore
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ServerConnectViewModelTest {
    private val mine = ServerCode("A".repeat(43), listOf("192.168.1.23"), 8443)
    private val moved = mine.copy(hosts = listOf("203.0.113.9"))
    private val other = mine.copy(pin = "B".repeat(42) + "A")
    private val store = mockk<ServerCodeStore>(relaxed = true) { every { load() } returns mine }

    private fun model(signedIn: Boolean) =
        ServerConnectViewModel(store, SavedStateHandle(mapOf(ServerConnectViewModel.SIGNED_IN to signedIn)))

    @Test
    fun `anything but a code is refused`() {
        val model = model(signedIn = false)
        assertFalse(model.submit("https://example.org"))
        assertEquals(ServerCodeProblem.NotACode, model.state.value.problem)
    }

    @Test
    fun `a signed-in account only takes a new address of its own server`() {
        val model = model(signedIn = true)
        assertFalse(model.submit(other.encoded))
        assertEquals(ServerCodeProblem.OtherServer, model.state.value.problem)
        assertTrue(model.submit(moved.encoded))
        assertTrue(model.state.value.saved)
        verify(exactly = 1) { store.save(moved) }
    }

    @Test
    fun `before sign-up any server may be chosen`() {
        assertTrue(model(signedIn = false).submit(other.encoded))
        verify { store.save(other) }
    }
}
