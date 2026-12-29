package com.aether.core.common.media

import com.aether.core.common.id.Ulid

/** Volatile copies of already encrypted notes. Never holds media keys or decoded data. */
object InlineNote {
    const val MIME = "application/x-aether-codec2"
    const val LIMIT = 1024
    private const val TAG_BYTES = 16
    private const val CAPACITY = 16

    val uploaded = Copies()
    val received = Copies()

    class Copies {
        private val entries = LinkedHashMap<Pair<Ulid, Ulid>, ByteArray>()

        @Synchronized
        fun put(id: Ulid, remote: String, length: Long, ciphertext: ByteArray) {
            if (length !in 1L..(LIMIT - TAG_BYTES).toLong() || ciphertext.size.toLong() != length + TAG_BYTES) return
            val media = Ulid.parseOrNull(remote) ?: return
            entries[id to media] = ciphertext.copyOf()
            if (entries.size > CAPACITY) entries.remove(entries.keys.first())
        }

        @Synchronized
        fun get(id: Ulid, remote: String): ByteArray? {
            val media = Ulid.parseOrNull(remote) ?: return null
            return entries[id to media]?.copyOf()
        }
    }
}
