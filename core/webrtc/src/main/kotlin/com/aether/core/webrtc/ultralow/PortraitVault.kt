package com.aether.core.webrtc.ultralow

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** One chunk of an encrypted Talking-Head reference portrait sent over `CallMediaKind.PORTRAIT_CHUNK`. */
data class PortraitTransferChunk(
    val sha256: ByteArray,
    val chunkIndex: Int,
    val totalChunks: Int,
    val bytes: ByteArray,
) {
    fun encode(): ByteArray {
        require(sha256.size == 32)
        val buf = ByteBuffer.allocate(36 + bytes.size)
        buf.put(sha256)
        buf.putShort(chunkIndex.toShort())
        buf.putShort(totalChunks.toShort())
        buf.put(bytes)
        return buf.array()
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PortraitTransferChunk) return false
        return sha256.contentEquals(other.sha256) &&
            chunkIndex == other.chunkIndex &&
            totalChunks == other.totalChunks &&
            bytes.contentEquals(other.bytes)
    }

    override fun hashCode(): Int {
        var r = sha256.contentHashCode()
        r = 31 * r + chunkIndex
        r = 31 * r + totalChunks
        r = 31 * r + bytes.contentHashCode()
        return r
    }

    companion object {
        fun decode(raw: ByteArray): PortraitTransferChunk {
            require(raw.size >= 36) { "truncated portrait chunk" }
            val buf = ByteBuffer.wrap(raw)
            val hash = ByteArray(32).also { buf.get(it) }
            val idx = buf.short.toInt() and 0xFFFF
            val total = buf.short.toInt() and 0xFFFF
            require(total in 1..64 && idx < total) { "invalid portrait chunk indices $idx/$total" }
            val payload = ByteArray(buf.remaining()).also { buf.get(it) }
            return PortraitTransferChunk(hash, idx, total, payload)
        }
    }
}

/**
 * Encrypted per-contact reference portrait vault for Talking-Head video calls.
 *
 * Portraits are encrypted at rest with AES-256-GCM under the app vault key, keyed by contact ID and
 * SHA-256 content hash so subsequent video calls cost **0 bytes** for portrait setup, while supporting
 * 1-tap refresh and full cryptographic wipe on chat or account deletion.
 */
class PortraitVault(
    private val directory: File,
    private val vaultKey32: ByteArray,
    private val rng: SecureRandom = SecureRandom(),
) {
    init {
        require(vaultKey32.size == 32) { "vaultKey32 must be 32 bytes" }
        directory.mkdirs()
    }

    private val incomingAssemblies = mutableMapOf<String, MutableMap<Int, ByteArray>>()
    private val incomingTotals = mutableMapOf<String, Int>()

    /** Stores a portrait encrypted at rest for [contactId] and returns its 32-byte SHA-256 digest. */
    @Synchronized
    fun store(contactId: String, portraitBytes: ByteArray): ByteArray {
        require(portraitBytes.size in 1..MAX_PORTRAIT_BYTES) { "portrait size out of bounds" }
        val hash = sha256(portraitBytes)
        val nonce = ByteArray(12).also { rng.nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(vaultKey32, "AES"), GCMParameterSpec(128, nonce))
        cipher.updateAAD(contactId.encodeToByteArray())
        val ct = cipher.doFinal(portraitBytes)
        val file = fileFor(contactId)
        val blob = ByteBuffer.allocate(32 + 12 + ct.size).put(hash).put(nonce).put(ct).array()
        file.writeBytes(blob)
        return hash
    }

    /** Returns the cached SHA-256 hash if a portrait is already stored for [contactId], else null. */
    @Synchronized
    fun cachedHash(contactId: String): ByteArray? {
        val file = fileFor(contactId)
        if (!file.isFile || file.length() < 44L) return null
        return file.readBytes().copyOfRange(0, 32)
    }

    /** Returns true if we already hold the exact portrait identified by [expectedSha256] (0-byte call resume!). */
    @Synchronized
    fun hasMatchingPortrait(contactId: String, expectedSha256: ByteArray): Boolean {
        val existing = cachedHash(contactId) ?: return false
        return MessageDigest.isEqual(existing, expectedSha256)
    }

    /** Loads and decrypts the cached reference portrait for [contactId], verifying AAD and SHA-256. */
    @Synchronized
    fun load(contactId: String): ByteArray? {
        val file = fileFor(contactId)
        if (!file.isFile) return null
        val blob = file.readBytes()
        if (blob.size < 45) return null
        val storedHash = blob.copyOfRange(0, 32)
        val nonce = blob.copyOfRange(32, 44)
        val ct = blob.copyOfRange(44, blob.size)
        return runCatching {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(vaultKey32, "AES"), GCMParameterSpec(128, nonce))
            cipher.updateAAD(contactId.encodeToByteArray())
            val plain = cipher.doFinal(ct)
            if (MessageDigest.isEqual(sha256(plain), storedHash)) plain else null
        }.getOrNull()
    }

    /** Splits a portrait into bounded `<= 384 B` chunks for E2EE stealth `PORTRAIT_CHUNK` transfer. */
    fun splitForTransfer(portraitBytes: ByteArray, chunkSize: Int = DEFAULT_CHUNK_BYTES): List<PortraitTransferChunk> {
        require(portraitBytes.size in 1..MAX_PORTRAIT_BYTES)
        val hash = sha256(portraitBytes)
        val total = (portraitBytes.size + chunkSize - 1) / chunkSize
        return List(total) { idx ->
            val start = idx * chunkSize
            val end = (start + chunkSize).coerceAtMost(portraitBytes.size)
            PortraitTransferChunk(hash, idx, total, portraitBytes.copyOfRange(start, end))
        }
    }

    /**
     * Feeds an incoming [PortraitTransferChunk]. Once all chunks arrive and match [PortraitTransferChunk.sha256],
     * persists the portrait encrypted for [contactId] and returns the verified plaintext bytes.
     */
    @Synchronized
    fun acceptChunk(contactId: String, chunk: PortraitTransferChunk): ByteArray? {
        val key = "$contactId:${chunk.sha256.joinToString("") { "%02x".format(it) }}"
        val map = incomingAssemblies.getOrPut(key) { mutableMapOf() }
        incomingTotals[key] = chunk.totalChunks
        map[chunk.chunkIndex] = chunk.bytes
        if (map.size < chunk.totalChunks) return null

        val out = ByteArrayOutputStream()
        for (i in 0 until chunk.totalChunks) {
            val part = map[i] ?: return null
            out.write(part)
        }
        incomingAssemblies.remove(key)
        incomingTotals.remove(key)
        val assembled = out.toByteArray()
        if (!MessageDigest.isEqual(sha256(assembled), chunk.sha256)) return null
        store(contactId, assembled)
        return assembled
    }

    /** Deletes one contact's cached reference portrait (e.g. on chat wipe or rotation). */
    @Synchronized
    fun wipeContact(contactId: String) {
        fileFor(contactId).delete()
    }

    /** Deletes all cached reference portraits (e.g. on account deletion). */
    @Synchronized
    fun wipeAll() {
        incomingAssemblies.clear()
        incomingTotals.clear()
        directory.listFiles()?.forEach { it.delete() }
    }

    private fun fileFor(contactId: String): File {
        val digest = sha256(contactId.encodeToByteArray()).joinToString("") { "%02x".format(it) }
        return File(directory, "$digest.portrait.enc")
    }

    companion object {
        const val MAX_PORTRAIT_BYTES: Int = 16_384
        const val DEFAULT_CHUNK_BYTES: Int = 384

        fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)
    }
}
