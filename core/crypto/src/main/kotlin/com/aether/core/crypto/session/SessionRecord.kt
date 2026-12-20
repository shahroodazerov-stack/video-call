package com.aether.core.crypto.session

import com.aether.core.crypto.MalformedDataException
import com.aether.core.crypto.identity.IdentityKey
import com.aether.core.crypto.pqxdh.PqxdhHeader
import com.aether.core.crypto.ratchet.RatchetState
import com.aether.core.crypto.util.ByteReader
import com.aether.core.crypto.util.ByteWriter

/** One established ratchet with a peer device plus the metadata needed to (re)bootstrap it. */
class SessionState(
    val ratchet: RatchetState,
    val remoteIdentity: IdentityKey,
    val associatedData: ByteArray,
    /** Initiator only: PQXDH header re-sent with every message until the peer replies. */
    val pendingPreKey: PqxdhHeader?,
    /** The initiator's PQXDH ephemeral key — identifies retransmitted PreKey messages. */
    val baseKey: ByteArray,
    val remoteRegistrationId: Int,
    val createdAtMillis: Long,
) {
    fun withRatchet(next: RatchetState, clearPending: Boolean = false) = SessionState(
        next, remoteIdentity, associatedData, if (clearPending) null else pendingPreKey, baseKey, remoteRegistrationId, createdAtMillis,
    )

    internal fun write(w: ByteWriter) {
        w.bytes(ratchet.serialize()).raw(remoteIdentity.serialize()).bytes(associatedData)
            .nullableBytes(pendingPreKey?.serialize()).bytes(baseKey).int(remoteRegistrationId).long(createdAtMillis)
    }

    override fun toString(): String = "SessionState(remote=$remoteIdentity, pending=${pendingPreKey != null}, $ratchet)"

    internal companion object {
        fun read(r: ByteReader): SessionState = SessionState(
            ratchet = RatchetState.deserialize(r.bytes()),
            remoteIdentity = IdentityKey.deserialize(r.raw(IdentityKey.SERIALIZED_BYTES)),
            associatedData = r.bytes(MAX_AD),
            pendingPreKey = r.nullableBytes()?.let { PqxdhHeader.read(ByteReader(it)) },
            baseKey = r.bytes(MAX_AD),
            remoteRegistrationId = r.int(),
            createdAtMillis = r.long(),
        )

        private const val MAX_AD = 1024
    }
}

/**
 * All sessions with one peer device: the [current] one plus up to [MAX_ARCHIVED] previous ones (kept
 * to decrypt in-flight messages after a simultaneous initiation or a session reset).
 */
class SessionRecord(
    val current: SessionState,
    val archived: List<SessionState> = emptyList(),
    /** Plaintexts awaiting the receiver's commit ([Redelivery]); written atomically with the ratchet state. */
    val stash: RedeliveryStash = RedeliveryStash.EMPTY,
) {
    fun promote(newCurrent: SessionState, replacedIndex: Int? = null): SessionRecord {
        val rest = archived.filterIndexed { i, _ -> i != replacedIndex }
        return SessionRecord(newCurrent, (listOf(current) + rest).take(MAX_ARCHIVED), stash)
    }

    /** [updated] replaces the session at [index] (0 = current, else archived[index - 1], which is promoted). */
    fun advanced(index: Int, updated: SessionState): SessionRecord =
        if (index == 0) SessionRecord(updated, archived, stash) else promote(updated, index - 1)

    fun withStash(next: RedeliveryStash): SessionRecord = SessionRecord(current, archived, next)

    fun serialize(): ByteArray {
        val w = ByteWriter(4096).byte(VERSION)
        current.write(w)
        w.int(archived.size)
        archived.forEach { it.write(w) }
        stash.write(w)
        return w.toByteArray()
    }

    companion object {
        private const val VERSION = 2
        private const val VERSION_WITHOUT_STASH = 1
        const val MAX_ARCHIVED = 3

        fun deserialize(bytes: ByteArray): SessionRecord {
            val r = ByteReader(bytes)
            val version = r.byte()
            if (version != VERSION && version != VERSION_WITHOUT_STASH) throw MalformedDataException("session record version")
            val current = SessionState.read(r)
            val n = r.int()
            if (n !in 0..MAX_ARCHIVED) throw MalformedDataException("archived session count")
            val archived = List(n) { SessionState.read(r) }
            val stash = if (version == VERSION) RedeliveryStash.read(r) else RedeliveryStash.EMPTY
            r.expectEnd()
            return SessionRecord(current, archived, stash)
        }
    }
}
