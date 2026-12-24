package com.aether.core.webrtc.e2ee

import com.aether.core.common.wipe
import com.aether.core.crypto.primitives.CryptoRandom
import com.aether.core.crypto.primitives.Hkdf
import java.util.concurrent.CopyOnWriteArraySet

/** A media key for one participant at one ring index. */
class ParticipantKey(val participantId: String, val keyIndex: Int, val material: ByteArray) {
    override fun toString(): String = "ParticipantKey($participantId, index=$keyIndex, material=[REDACTED])"
}

fun interface KeyRingListener {
    fun onKey(key: ParticipantKey)
}

/**
 * Per-call media key schedule (Phase 146).
 *
 * Every participant encrypts its own media with its *sender key*. The local sender key is random 256-bit material,
 * distributed to the other participants over the Signal channel (Double Ratchet for 1:1, Sender Keys for groups) by
 * [CallKeyDistributor]. Keys advance with a one-way HKDF ratchet (`k' = HKDF(k, "Aether call key ratchet")`) so a
 * late joiner or a leaked key cannot decrypt earlier media; a fresh random key is drawn whenever the membership
 * changes. Indices cycle through a ring of [RING_SIZE] slots, the same ring the native frame cryptor keeps.
 */
class CallMediaKeyRing(
    val localParticipantId: String,
    /**
     * The key of a call link. Mixed into every media key, so that a participant the server slipped into the room, which
     * is sent keys like everyone else, cannot use them without holding the link.
     */
    private val linkKey: ByteArray? = null,
) {
    private val listeners = CopyOnWriteArraySet<KeyRingListener>()
    private val keys = HashMap<String, ParticipantKey>()

    fun addListener(listener: KeyRingListener) {
        listeners += listener
        synchronized(this) { keys.values.toList() }.forEach(listener::onKey)
    }

    fun removeListener(listener: KeyRingListener) {
        listeners -= listener
    }

    /** Draws a fresh random local key at the next ring index (call start, member joined or left) and returns what to send. */
    fun rotateLocal(): ParticipantKey {
        val current = synchronized(this) { keys[localParticipantId] }
        val next = ParticipantKey(localParticipantId, nextIndex(current), CryptoRandom.bytes(KEY_BYTES))
        install(ParticipantKey(next.participantId, next.keyIndex, mixed(next.material)))
        return next
    }

    /** Ratchets the local key forward (periodic forward secrecy without a redistribution round trip). */
    fun ratchetLocal(): ParticipantKey {
        val current = synchronized(this) { keys[localParticipantId] } ?: return rotateLocal()
        val next = ParticipantKey(localParticipantId, nextIndex(current), ratchet(current.material))
        install(next)
        return next
    }

    /**
     * Installs a key a peer sent over the Signal channel and reports whether it was taken. Peer input never throws
     * here: [CallKeyEnvelope] already checked the key's shape, and a key claiming to be this device's own is ignored,
     * so one bad envelope cannot stop the call from taking every later key.
     */
    fun acceptRemote(incoming: IncomingCallKey): Boolean {
        if (incoming.fromParticipant == localParticipantId) return false
        val envelope = incoming.envelope
        installRemote(incoming.fromParticipant, envelope.keyIndex, envelope.material)
        return true
    }

    /** Installs a key received from a remote participant over the Signal channel. */
    fun installRemote(participantId: String, keyIndex: Int, material: ByteArray) {
        require(participantId != localParticipantId) { "remote key for the local participant" }
        require(material.size == KEY_BYTES) { "media keys are 32 bytes" }
        require(keyIndex in 0 until RING_SIZE) { "key index out of ring" }
        install(ParticipantKey(participantId, keyIndex, mixed(material.copyOf())))
    }

    /**
     * Applies a remote ratchet step locally (the sender announced it advanced [steps] times): receivers derive the
     * same key without another key message.
     */
    fun ratchetRemote(participantId: String, steps: Int = 1): ParticipantKey? {
        var key = synchronized(this) { keys[participantId] } ?: return null
        repeat(steps) { key = ParticipantKey(participantId, nextIndex(key), ratchet(key.material)) }
        install(key)
        return key
    }

    fun current(participantId: String): ParticipantKey? = synchronized(this) { keys[participantId] }

    fun forget(participantId: String) {
        synchronized(this) { keys.remove(participantId) }?.material?.wipe()
    }

    fun clear() {
        synchronized(this) { keys.values.toList().also { keys.clear() } }.forEach { it.material.wipe() }
    }

    private fun mixed(material: ByteArray): ByteArray =
        if (linkKey == null) material else Hkdf.derive(material, linkKey, LINK_INFO, KEY_BYTES)

    private fun install(key: ParticipantKey) {
        synchronized(this) { keys[key.participantId] = key }
        listeners.forEach { it.onKey(key) }
    }

    companion object {
        const val KEY_BYTES = 32
        const val RING_SIZE = 16
        private const val LINK_INFO = "Aether call link"
        private const val RATCHET_INFO = "Aether call key ratchet"

        fun ratchet(material: ByteArray): ByteArray = Hkdf.derive(material, null, RATCHET_INFO, KEY_BYTES)

        private fun nextIndex(current: ParticipantKey?): Int = if (current == null) 0 else (current.keyIndex + 1) % RING_SIZE

        /** SFrame key id for a participant key: 4-bit ring index plus a stable participant tag. */
        fun sframeKeyId(participantTag: Int, keyIndex: Int): Long = (participantTag.toLong() shl 4) or keyIndex.toLong()
    }
}
