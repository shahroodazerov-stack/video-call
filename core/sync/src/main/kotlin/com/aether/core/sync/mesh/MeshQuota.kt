package com.aether.core.sync.mesh

import com.aether.core.common.id.Ulid

/** One receive loop owns this table. An endpoint reconnect cannot refresh a device's allowance. */
internal class MeshQuota {
    private class Window(val start: Long, var bytes: Int = 0, var frames: Int = 0)

    private val windows = mutableMapOf<Pair<Ulid, Int>, Window>()

    fun admit(peer: MeshPeer, bytes: Int, now: Long): Boolean {
        if (bytes !in 1..MeshTransport.MAX_PAYLOAD) return false
        windows.entries.removeAll { now - it.value.start >= WINDOW_MS }
        val key = peer.user to peer.device
        if (key !in windows && windows.size >= MAX_DEVICES) return false
        val window = windows.getOrPut(key) { Window(now) }
        if (window.frames >= MAX_FRAMES || bytes > MAX_BYTES - window.bytes) return false
        window.frames++
        window.bytes += bytes
        return true
    }

    fun clear() = windows.clear()

    companion object {
        const val WINDOW_MS = 60_000L
        const val MAX_FRAMES = 256
        const val MAX_BYTES = 2 * 1024 * 1024
        private const val MAX_DEVICES = 64
    }
}
