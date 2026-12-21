package com.aether.core.crypto.backup

import com.aether.core.common.ConstantTime
import com.aether.core.common.dispatchers.AetherDispatchers
import com.aether.core.common.hexToBytes
import com.aether.core.common.log.SafeLogger
import com.aether.core.common.toHex
import com.aether.core.crypto.InvalidMessageException
import com.aether.core.crypto.MalformedDataException
import com.aether.core.crypto.WrongBackupKeyException
import com.aether.core.crypto.primitives.Sha
import com.aether.core.crypto.primitives.wipeAll
import com.aether.core.crypto.util.MerkleTree
import com.github.luben.zstd.Zstd
import com.github.luben.zstd.ZstdException
import kotlinx.coroutines.withContext

/** Summary handed to the sink before any data arrives. */
class RestoreInfo(
    val backupIdHex: String,
    val sequence: Long,
    val createdAtMillis: Long,
    val streams: List<Pair<String, Long>>,
    val mediaCount: Int,
) {
    val totalBytes: Long get() = streams.sumOf { it.second }
}

/**
 * Receives verified plaintext during restore (implemented by the database layer to hydrate a fresh
 * SQLCipher DB). Data arrives chunk by chunk in stream order; nothing should be made visible to the app
 * until [commit]. [abort] is called on any verification failure.
 */
interface BackupRestoreSink {
    suspend fun begin(info: RestoreInfo)

    suspend fun writeChunk(stream: String, data: ByteArray)

    suspend fun endStream(stream: String, totalLength: Long)

    suspend fun restoreMedia(entries: List<MediaManifestEntry>)

    suspend fun commit()

    suspend fun abort()
}

data class RestoreResult(
    val backupIdHex: String,
    val sequence: Long,
    val createdAtMillis: Long,
    val restoredBytes: Long,
    val chunks: Int,
    val mediaEntries: Int,
)

/**
 * Phase 057 — streaming restore with layered verification:
 * 1. header HMAC (wrong recovery key / passkey detected before touching any data),
 * 2. AEAD-sealed manifest bound to the header,
 * 3. Merkle root recomputed over all chunk ciphertext hashes,
 * 4. per chunk: SHA-256 of downloaded ciphertext, AES-GCM tag, Zstd frame, keyed-HMAC id of plaintext.
 */
class BackupRestorer(
    private val blobStore: BackupBlobStore,
    private val dispatchers: AetherDispatchers,
) {
    /** Reads the (unencrypted) KDF descriptor so the UI knows whether to ask for a recovery key or a passkey. */
    suspend fun descriptor(backupIdHex: String? = null): KdfDescriptor =
        BackupFormat.parseManifestBlob(fetchManifestBlob(resolveId(backupIdHex))).descriptor

    suspend fun restore(
        credential: BackupCredential,
        sink: BackupRestoreSink,
        backupIdHex: String? = null,
        onProgress: (restored: Long, total: Long) -> Unit = { _, _ -> },
    ): RestoreResult = withContext(dispatchers.io) {
        val id = resolveId(backupIdHex)
        val parsed = BackupFormat.parseManifestBlob(fetchManifestBlob(id))
        val keys = withContext(dispatchers.default) { BackupKeys.derive(credential, parsed.descriptor) }
        try {
            if (!ConstantTime.equals(BackupFormat.headerMac(keys, parsed.header), parsed.mac)) throw WrongBackupKeyException()
            val manifest = try {
                BackupManifest.deserialize(BackupFormat.openManifest(keys, parsed.header, parsed.sealed))
            } catch (e: MalformedDataException) {
                throw InvalidMessageException("corrupt manifest", e)
            }
            if (!ConstantTime.equals(manifest.backupId, id)) throw InvalidMessageException("manifest belongs to another backup")
            val root = MerkleTree.rootOfLeafHashes(manifest.leaves.map(MerkleTree::leafHash))
            if (!ConstantTime.equals(root, manifest.merkleRoot)) throw InvalidMessageException("merkle root mismatch")
            hydrate(keys, manifest, sink, onProgress)
        } finally {
            keys.destroy()
        }
    }

    private suspend fun hydrate(
        keys: BackupKeys,
        manifest: BackupManifest,
        sink: BackupRestoreSink,
        onProgress: (Long, Long) -> Unit,
    ): RestoreResult {
        val info = RestoreInfo(
            manifest.backupId.toHex(), manifest.sequence, manifest.createdAtMillis,
            manifest.streams.map { it.name to it.totalLength }, manifest.media.size,
        )
        sink.begin(info)
        var restored = 0L
        var chunks = 0
        try {
            for (stream in manifest.streams) {
                var streamBytes = 0L
                for (ref in stream.chunks) {
                    val plaintext = fetchChunk(keys, ref)
                    sink.writeChunk(stream.name, plaintext)
                    streamBytes += plaintext.size
                    restored += plaintext.size
                    chunks++
                    wipeAll(plaintext)
                    onProgress(restored, info.totalBytes)
                }
                if (streamBytes != stream.totalLength) throw InvalidMessageException("stream length mismatch")
                sink.endStream(stream.name, streamBytes)
            }
            sink.restoreMedia(manifest.media)
            sink.commit()
        } catch (e: Throwable) {
            sink.abort()
            SafeLogger.w(TAG, e) { "restore aborted" }
            throw e
        }
        return RestoreResult(info.backupIdHex, manifest.sequence, manifest.createdAtMillis, restored, chunks, manifest.media.size)
    }

    private suspend fun fetchChunk(keys: BackupKeys, ref: ChunkRef): ByteArray {
        val ciphertext = blobStore.get(BackupFormat.chunkName(ref.id))
        if (!ConstantTime.equals(Sha.sha256(ciphertext), ref.cipherSha256)) throw InvalidMessageException("chunk hash mismatch")
        val compressed = BackupFormat.decryptChunk(keys, ref.id, ciphertext)
        val plaintext = try {
            Zstd.decompress(compressed, ref.plainLength)
        } catch (e: ZstdException) {
            throw InvalidMessageException("chunk decompression failed", e)
        }
        if (plaintext.size != ref.plainLength || !ConstantTime.equals(BackupFormat.chunkId(keys, plaintext), ref.id)) {
            throw InvalidMessageException("chunk id mismatch")
        }
        return plaintext
    }

    private suspend fun resolveId(backupIdHex: String?): ByteArray {
        val id = backupIdHex?.let {
            try {
                it.hexToBytes()
            } catch (e: IllegalArgumentException) {
                throw MalformedDataException("invalid backup id", e)
            }
        } ?: blobStore.get(BackupFormat.LATEST)
        if (id.size != 16) throw MalformedDataException("invalid backup id")
        return id
    }

    private suspend fun fetchManifestBlob(id: ByteArray) = blobStore.get(BackupFormat.manifestName(id))

    private companion object {
        const val TAG = "BackupRestorer"
    }
}
