package com.aether.core.crypto.group

import com.aether.core.crypto.MalformedDataException
import com.aether.core.crypto.primitives.Ed25519
import com.aether.core.crypto.primitives.wipeAll
import com.aether.core.crypto.session.Redelivery
import com.aether.core.crypto.session.RedeliveryStash
import com.aether.core.crypto.util.ByteReader
import com.aether.core.crypto.util.ByteWriter

/**
 * One sender-key chain (an "epoch" of a sender's key in one group). Receivers hold only the public
 * signing key; the owner also holds [signingPrivate].
 */
class SenderKeyState(
    val keyId: Int,
    internal var iteration: Int,
    internal var chainKey: ByteArray,
    val signingPublic: ByteArray,
    internal val signingPrivate: ByteArray?,
    internal val skipped: LinkedHashMap<Int, ByteArray> = LinkedHashMap(),
) {
    val currentIteration: Int get() = iteration
    val isOwn: Boolean get() = signingPrivate != null

    fun copy() = SenderKeyState(
        keyId, iteration, chainKey.copyOf(), signingPublic.copyOf(), signingPrivate?.copyOf(),
        LinkedHashMap<Int, ByteArray>().also { m -> skipped.forEach { (k, v) -> m[k] = v.copyOf() } },
    )

    fun destroy() {
        wipeAll(chainKey, signingPrivate)
        skipped.values.forEach { wipeAll(it) }
        skipped.clear()
    }

    internal fun write(w: ByteWriter) {
        w.int(keyId).int(iteration).raw(chainKey).raw(signingPublic).nullableBytes(signingPrivate).int(skipped.size)
        skipped.forEach { (i, mk) -> w.int(i).raw(mk) }
    }

    override fun toString() = "SenderKeyState(keyId=$keyId, iteration=$iteration, own=$isOwn)"

    internal companion object {
        fun read(r: ByteReader): SenderKeyState {
            val state = SenderKeyState(
                keyId = r.int(),
                iteration = r.int(),
                chainKey = r.raw(32),
                signingPublic = r.raw(Ed25519.PUBLIC_KEY_BYTES),
                signingPrivate = r.nullableBytes(Ed25519.PRIVATE_KEY_BYTES),
            )
            val n = r.int()
            if (n !in 0..SenderKeyRecord.MAX_SKIPPED) throw MalformedDataException("sender key skipped count")
            repeat(n) { state.skipped[r.int()] = r.raw(32) }
            return state
        }
    }
}

/** All known chains of one sender in one group, newest first, bounded to [MAX_STATES]. */
class SenderKeyRecord(
    val states: List<SenderKeyState>,
    /** Plaintexts awaiting the receiver's commit ([Redelivery]); written atomically with the chain state. */
    val stash: RedeliveryStash = RedeliveryStash.EMPTY,
) {
    fun state(keyId: Int): SenderKeyState? = states.firstOrNull { it.keyId == keyId }

    fun withState(state: SenderKeyState): SenderKeyRecord =
        SenderKeyRecord((listOf(state) + states.filter { it.keyId != state.keyId }).take(MAX_STATES), stash)

    fun replacing(state: SenderKeyState): SenderKeyRecord =
        SenderKeyRecord(states.map { if (it.keyId == state.keyId) state else it }, stash)

    fun withStash(next: RedeliveryStash): SenderKeyRecord = SenderKeyRecord(states, next)

    fun serialize(): ByteArray {
        val w = ByteWriter().byte(VERSION).int(states.size)
        states.forEach { it.write(w) }
        stash.write(w)
        return w.toByteArray()
    }

    companion object {
        private const val VERSION = 2
        private const val VERSION_WITHOUT_STASH = 1
        const val MAX_STATES = 5
        const val MAX_SKIPPED = 2000

        fun deserialize(bytes: ByteArray): SenderKeyRecord {
            val r = ByteReader(bytes)
            val version = r.byte()
            if (version != VERSION && version != VERSION_WITHOUT_STASH) throw MalformedDataException("sender key record version")
            val n = r.int()
            if (n !in 0..MAX_STATES) throw MalformedDataException("sender key state count")
            val states = List(n) { SenderKeyState.read(r) }
            val stash = if (version == VERSION) RedeliveryStash.read(r) else RedeliveryStash.EMPTY
            return SenderKeyRecord(states, stash).also { r.expectEnd() }
        }
    }
}
