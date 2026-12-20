package com.aether.core.sync.fanout

import com.aether.core.common.id.Ulid
import com.aether.core.crypto.identity.ProtocolAddress
import java.nio.ByteBuffer
import java.util.UUID

/**
 * Who may share a Sender-Key distribution, and when it must be re-keyed (Phase 110). A distribution is any recipient
 * set encrypted to once: a group (distribution id = group id) and, later, a story audience. Implementations read
 * local state only; they never trust what an envelope claims.
 */
interface SenderKeyPolicy {
    /**
     * Monotonic re-key counter of [distribution]: whenever it grows (a member was removed or left) our chain is rotated
     * before the next send, so departed members cannot read anything sent afterwards.
     */
    suspend fun epoch(distribution: Ulid): Long

    /** Whether [sender] may install a chain for [distribution] (pairwise-authenticated SKDM). */
    suspend fun mayDistribute(sender: String, distribution: Ulid): Boolean

    /** Whether a Sender-Key message from [sender] under [distribution] is accepted. */
    suspend fun mayReceive(sender: String, distribution: Ulid): Boolean

    /**
     * Accounts that may write to [distribution], tried when a sender-hidden message names a chain the sender index
     * does not know (chains installed before the index existed). Empty when the set is unknown.
     */
    suspend fun writers(distribution: Ulid): Collection<String> = emptyList()
}

/** This device's protocol address, resolved lazily from the registered credentials. */
fun interface LocalDeviceAddress {
    suspend operator fun invoke(): ProtocolAddress
}

/** Distribution ids on the crypto layer are UUIDs: the ULID's 16 bytes read big-endian (stable for its lifetime). */
object SenderKeyDistributions {
    fun uuidOf(distribution: Ulid): UUID {
        val buffer = ByteBuffer.wrap(distribution.toBytes())
        return UUID(buffer.long, buffer.long)
    }
}
