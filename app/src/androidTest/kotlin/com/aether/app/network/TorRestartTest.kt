package com.aether.app.network

import android.content.Context
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.system.Os
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TorRestartTest {
    @Test
    fun beforeFirstBindOnlyTheLeftoverSocketIsRemoved() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val directory = Files.createTempDirectory(context.cacheDir.toPath(), "ipc").toFile()
        val endpoint = File(directory, "ControlSocket")
        val state = File(directory, "state")
        try {
            state.writeText("saved")
            clearStoppedTorSocket(endpoint)
            LocalSocket().use { socket ->
                socket.bind(LocalSocketAddress(endpoint.absolutePath, LocalSocketAddress.Namespace.FILESYSTEM))
            }
            assertTrue(endpoint.exists())
            clearStoppedTorSocket(endpoint)
            assertFalse(endpoint.exists())
            clearStoppedTorSocket(endpoint)

            Os.symlink(state.absolutePath, endpoint.absolutePath)
            clearStoppedTorSocket(endpoint)
            assertTrue(Files.isSymbolicLink(endpoint.toPath()))
            Files.delete(endpoint.toPath())
            endpoint.writeText("ordinary file")
            clearStoppedTorSocket(endpoint)
            assertEquals("ordinary file", endpoint.readText())
            assertEquals("saved", state.readText())
        } finally {
            directory.deleteRecursively()
        }
    }
}
