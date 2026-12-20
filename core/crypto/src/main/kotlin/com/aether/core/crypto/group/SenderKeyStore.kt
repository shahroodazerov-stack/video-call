package com.aether.core.crypto.group

import com.aether.core.common.toHex
import com.aether.core.crypto.MalformedDataException
import com.aether.core.crypto.identity.ProtocolAddress
import com.aether.core.crypto.keystore.InMemorySecureBlobStore
import com.aether.core.crypto.keystore.SecureBlobStore
import com.aether.core.crypto.primitives.Sha
import com.aether.core.crypto.util.ByteReader
import com.aether.core.crypto.util.ByteWriter
import java.util.UUID

interface SenderKeyStore {
    suspend fun loadSenderKey(sender: ProtocolAddress, distributionId: UUID): SenderKeyRecord?

    suspend fun storeSenderKey(sender: ProtocolAddress, distributionId: UUID, record: SenderKeyRecord)

    suspend fun deleteSenderKey(sender: ProtocolAddress, distributionId: UUID)

    /**
     * Devices recorded with [indexSender] as owning chain [keyId] in [distributionId]: normally one, more only if two
     * members drew the same 31-bit chain id. Lets a group message whose envelope names no sender be attributed by its
     * signed chain instead; entries may be stale, so callers still check that the record holds the chain.
     */
    suspend fun sendersOf(distributionId: UUID, keyId: Int): List<ProtocolAddress>

    suspend fun indexSender(sender: ProtocolAddress, distributionId: UUID, keyId: Int)

    suspend fun unindexSender(sender: ProtocolAddress, distributionId: UUID, keyId: Int)
}

/** Phase 048 — [SenderKeyStore] over a sealed [SecureBlobStore]. */
class PersistentSenderKeyStore(private val blobs: SecureBlobStore) : SenderKeyStore {
    override suspend fun loadSenderKey(sender: ProtocolAddress, distributionId: UUID) =
        blobs.read(name(sender, distributionId))?.let(SenderKeyRecord::deserialize)

    override suspend fun storeSenderKey(sender: ProtocolAddress, distributionId: UUID, record: SenderKeyRecord) =
        blobs.write(name(sender, distributionId), record.serialize())

    override suspend fun deleteSenderKey(sender: ProtocolAddress, distributionId: UUID) = blobs.delete(name(sender, distributionId))

    override suspend fun sendersOf(distributionId: UUID, keyId: Int): List<ProtocolAddress> =
        blobs.read(indexName(distributionId, keyId))?.let(::readIndex).orEmpty()

    override suspend fun indexSender(sender: ProtocolAddress, distributionId: UUID, keyId: Int) {
        val current = sendersOf(distributionId, keyId)
        if (sender !in current) blobs.write(indexName(distributionId, keyId), writeIndex(current + sender))
    }

    override suspend fun unindexSender(sender: ProtocolAddress, distributionId: UUID, keyId: Int) {
        val current = sendersOf(distributionId, keyId)
        if (sender !in current) return
        val rest = current - sender
        val name = indexName(distributionId, keyId)
        if (rest.isEmpty()) blobs.delete(name) else blobs.write(name, writeIndex(rest))
    }

    private fun name(sender: ProtocolAddress, distributionId: UUID) =
        "senderkey." + Sha.sha256(sender.serialize(), distributionId.toBytes()).copyOf(16).toHex()

    private fun indexName(distributionId: UUID, keyId: Int) =
        "senderkey-chain." + Sha.sha256(distributionId.toBytes(), ByteWriter().int(keyId).toByteArray()).copyOf(16).toHex()

    private fun writeIndex(senders: List<ProtocolAddress>): ByteArray =
        ByteWriter().int(senders.size).apply { senders.forEach { bytes(it.serialize()) } }.toByteArray()

    private fun readIndex(data: ByteArray): List<ProtocolAddress> = ByteReader(data).run {
        val n = int()
        if (n !in 0..MAX_INDEXED) throw MalformedDataException("sender index size")
        List(n) { ProtocolAddress.deserialize(bytes(MAX_ADDRESS)) }
    }

    companion object {
        private const val MAX_INDEXED = 64
        private const val MAX_ADDRESS = 1024

        fun inMemory() = PersistentSenderKeyStore(InMemorySecureBlobStore())
    }
}
