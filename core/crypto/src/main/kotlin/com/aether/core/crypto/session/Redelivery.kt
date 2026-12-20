package com.aether.core.crypto.session

import com.aether.core.common.ConstantTime
import com.aether.core.crypto.MalformedDataException
import com.aether.core.crypto.primitives.Sha
import com.aether.core.crypto.util.ByteReader
import com.aether.core.crypto.util.ByteWriter
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * Crash-safe receive (rework 031).
 *
 * Decrypting advances a ratchet or Sender-Key chain, and that state is written to the crypto store before the receiver
 * commits the message to its database. If the process dies in between, the relay redelivers the envelope (it was never
 * acknowledged), but its message key is already consumed: the copy fails as a duplicate and the message is lost.
 *
 * While a [Redelivery] element is in the coroutine context, a successful decryption also stashes its plaintext in the
 * **same** record write that advances the chain ([RedeliveryStash], keyed by the envelope [tag] and a digest of the
 * ciphertext). A redelivered envelope with the same tag and ciphertext is answered from the stash without touching the
 * chain; the database's primary key then drops the copy it already holds. A ciphertext replayed under another tag still
 * fails as a duplicate, so the relay cannot make an old message reappear as a new one. Once the receiver has committed,
 * [RedeliveryBatch.settle] removes the batch's entries, so plaintext lives in the crypto store only for that window.
 */
class Redelivery(val tag: ByteArray, val batch: RedeliveryBatch) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<Redelivery>
}

/** A store that stashed plaintexts for [RedeliveryBatch] and removes them by tag once the receiver committed. */
fun interface RedeliveryOwner {
    suspend fun settleRedelivery(key: Any, tags: List<ByteArray>)
}

/** The stash entries one receive batch created or answered from, settled together after the batch committed. */
class RedeliveryBatch {
    private val pending = LinkedHashMap<Pair<RedeliveryOwner, Any>, MutableList<ByteArray>>()

    internal fun register(owner: RedeliveryOwner, key: Any, tag: ByteArray) = synchronized(pending) {
        pending.getOrPut(owner to key) { mutableListOf() } += tag.copyOf()
    }

    /** Removes every registered entry; call only after the decrypted messages are durably stored. */
    suspend fun settle() {
        val snapshot = synchronized(pending) { pending.toMap().also { pending.clear() } }
        snapshot.forEach { (owner, tags) -> owner.first.settleRedelivery(owner.second, tags) }
    }

    val isEmpty: Boolean get() = synchronized(pending) { pending.isEmpty() }
}

/**
 * Plaintexts of recently decrypted messages awaiting the receiver's commit, bounded to [MAX_ENTRIES], [MAX_BYTES] and
 * [MAX_AGE_MILLIS] (oldest dropped first: a crash that outlives the bound degrades to the old behaviour, never worse).
 */
class RedeliveryStash private constructor(private val entries: List<Entry>) {
    private class Entry(val tag: ByteArray, val digest: ByteArray, val savedAtMillis: Long, val plaintext: ByteArray)

    val size: Int get() = entries.size

    fun isEmpty(): Boolean = entries.isEmpty()

    /** The stashed plaintext for this envelope [tag] and exactly this [ciphertext], if any. */
    fun find(tag: ByteArray, ciphertext: ByteArray): ByteArray? {
        val digest = digestOf(ciphertext)
        return entries.firstOrNull { ConstantTime.equals(it.tag, tag) && ConstantTime.equals(it.digest, digest) }?.plaintext?.copyOf()
    }

    fun with(tag: ByteArray, ciphertext: ByteArray, plaintext: ByteArray, nowMillis: Long): RedeliveryStash {
        val digest = digestOf(ciphertext)
        val kept = entries.filter { nowMillis - it.savedAtMillis in 0..MAX_AGE_MILLIS && !ConstantTime.equals(it.tag, tag) }
        var all = kept + Entry(tag.copyOf(), digest, nowMillis, plaintext.copyOf())
        while (all.size > 1 && (all.size > MAX_ENTRIES || all.sumOf { it.plaintext.size } > MAX_BYTES)) all = all.drop(1)
        return RedeliveryStash(all.filter { it.plaintext.size <= MAX_BYTES })
    }

    fun without(tags: List<ByteArray>): RedeliveryStash =
        RedeliveryStash(entries.filterNot { e -> tags.any { ConstantTime.equals(it, e.tag) } })

    internal fun write(w: ByteWriter) {
        w.int(entries.size)
        entries.forEach { w.bytes(it.tag).raw(it.digest).long(it.savedAtMillis).bytes(it.plaintext) }
    }

    override fun toString(): String = "RedeliveryStash(entries=${entries.size})"

    companion object {
        /** At least one receive batch (`SyncConfig.batchSize`) of messages from one sender. */
        const val MAX_ENTRIES = 128

        /** The stash is rewritten with every chain update until settled: keep that write small. */
        const val MAX_BYTES = 64 * 1024
        const val MAX_AGE_MILLIS = 24L * 60 * 60 * 1000
        private const val DIGEST_BYTES = 16
        private const val MAX_TAG = 64

        val EMPTY = RedeliveryStash(emptyList())

        internal fun read(r: ByteReader): RedeliveryStash {
            val n = r.int()
            if (n !in 0..MAX_ENTRIES) throw MalformedDataException("redelivery stash size")
            return RedeliveryStash(List(n) { Entry(r.bytes(MAX_TAG), r.raw(DIGEST_BYTES), r.long(), r.bytes(MAX_BYTES)) })
        }

        private fun digestOf(ciphertext: ByteArray) = Sha.sha256(ciphertext).copyOf(DIGEST_BYTES)
    }
}
