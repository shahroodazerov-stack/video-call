package com.aether.core.crypto.backup

import com.aether.core.common.ConstantTime
import com.aether.core.common.dispatchers.AetherDispatchers
import com.aether.core.common.hexToBytes
import com.aether.core.common.log.SafeLogger
import com.aether.core.common.time.Clock
import com.aether.core.common.toHex
import com.aether.core.crypto.CryptoException
import com.aether.core.crypto.MalformedDataException
import com.aether.core.crypto.primitives.AesGcm
import com.aether.core.crypto.primitives.CryptoRandom
import com.aether.core.crypto.primitives.Hkdf
import com.aether.core.crypto.primitives.HmacSha256
import com.aether.core.crypto.primitives.Sha
import com.aether.core.crypto.primitives.wipeAll
import com.aether.core.crypto.util.ByteReader
import com.aether.core.crypto.util.ByteWriter
import com.aether.core.crypto.util.MerkleTree
import com.github.luben.zstd.Zstd
import com.github.luben.zstd.ZstdException
import java.io.FileNotFoundException
import java.io.IOException
import java.security.SecureRandom
import kotlinx.coroutines.withContext

/** Shared wire constants and per-chunk crypto for backup creation (056) and restore (057). */
internal object BackupFormat {
    val MAGIC = "AETHERBK".toByteArray()
    const val FORMAT_VERSION = 1
    const val CHUNK_PREFIX = "chunk/"
    const val MANIFEST_PREFIX = "manifest/"
    const val LATEST = "latest"
    const val ZSTD_LEVEL = 3
    private const val CHUNK_INFO = "Aether_Backup_Chunk_v1"
    private val CHUNK_AD = "ABK1".toByteArray()
    private val MANIFEST_AD = "ABM1".toByteArray()

    fun chunkId(keys: BackupKeys, plaintext: ByteArray) = HmacSha256.mac(keys.chunkIdKey, plaintext)

    fun chunkName(id: ByteArray) = CHUNK_PREFIX + id.toHex()

    fun manifestName(backupId: ByteArray) = MANIFEST_PREFIX + backupId.toHex()

    /** Deterministic per-chunk key and nonce: unique per distinct plaintext, so dedupe stays safe. */
    private fun chunkKey(keys: BackupKeys, id: ByteArray): Pair<ByteArray, ByteArray> {
        val okm = Hkdf.derive(keys.chunkKeyBase, id, CHUNK_INFO, 44)
        return okm.copyOfRange(0, 32) to okm.copyOfRange(32, 44).also { wipeAll(okm) }
    }

    fun encryptChunk(keys: BackupKeys, id: ByteArray, compressed: ByteArray): ByteArray {
        val (key, nonce) = chunkKey(keys, id)
        return AesGcm.encrypt(key, nonce, compressed, CHUNK_AD + id).also { wipeAll(key) }
    }

    fun decryptChunk(keys: BackupKeys, id: ByteArray, ciphertext: ByteArray): ByteArray {
        val (key, nonce) = chunkKey(keys, id)
        return try {
            AesGcm.decrypt(key, nonce, ciphertext, CHUNK_AD + id)
        } finally {
            wipeAll(key)
        }
    }

    /** Plain header: magic || version || kdf descriptor; authenticated by [headerMac]. */
    fun header(descriptor: KdfDescriptor): ByteArray =
        ByteWriter().raw(MAGIC).byte(FORMAT_VERSION).raw(descriptor.serialize()).toByteArray()

    fun headerMac(keys: BackupKeys, header: ByteArray) = HmacSha256.mac(keys.headerMacKey, header)

    fun sealManifest(keys: BackupKeys, header: ByteArray, manifest: ByteArray, random: SecureRandom): ByteArray =
        AesGcm.seal(keys.manifestKey, Zstd.compress(manifest, ZSTD_LEVEL), MANIFEST_AD + header, random)

    fun openManifest(keys: BackupKeys, header: ByteArray, sealed: ByteArray): ByteArray {
        val compressed = AesGcm.open(keys.manifestKey, sealed, MANIFEST_AD + header)
        val size = Zstd.getFrameContentSize(compressed)
        if (size <= 0 || size > MAX_MANIFEST) throw com.aether.core.crypto.InvalidMessageException("manifest size")
        return Zstd.decompress(compressed, size.toInt())
    }

    const val MAX_MANIFEST = 256L * 1024 * 1024
    private const val MAX_HEADER = 1024

    /** A stored manifest object: plain header (magic, version, KDF descriptor), its HMAC, and the sealed manifest. */
    class ManifestBlob(val header: ByteArray, val descriptor: KdfDescriptor, val mac: ByteArray, val sealed: ByteArray)

    fun parseManifestBlob(blob: ByteArray): ManifestBlob {
        val r = ByteReader(blob)
        val header = r.bytes(MAX_HEADER)
        val mac = r.raw(32)
        val sealed = r.rest()
        val hr = ByteReader(header)
        if (!hr.raw(MAGIC.size).contentEquals(MAGIC)) throw MalformedDataException("not an Aether backup")
        if (hr.byte() != FORMAT_VERSION) throw MalformedDataException("unsupported backup version")
        val descriptor = KdfDescriptor.read(hr)
        hr.expectEnd()
        return ManifestBlob(header, descriptor, mac, sealed)
    }

    /**
     * The manifest inside [blob] if it was written under [keys] and names [backupId]; null for a manifest of another
     * key (a recovery-key change), a corrupt object, or one stored under the wrong name.
     */
    fun openOwnManifest(keys: BackupKeys, backupId: ByteArray, blob: ByteArray): BackupManifest? = try {
        val parsed = parseManifestBlob(blob)
        if (!ConstantTime.equals(headerMac(keys, parsed.header), parsed.mac)) {
            null
        } else {
            BackupManifest.deserialize(openManifest(keys, parsed.header, parsed.sealed))
                .takeIf { ConstantTime.equals(it.backupId, backupId) }
        }
    } catch (e: CryptoException) {
        SafeLogger.w(TAG) { "unreadable manifest skipped: ${e.javaClass.simpleName}" }
        null
    } catch (e: ZstdException) {
        SafeLogger.w(TAG) { "unreadable manifest skipped: ${e.javaClass.simpleName}" }
        null
    }

    private const val TAG = "BackupFormat"
}

/** What one [BackupEngine.prune] removed. */
data class PruneResult(val retiredGenerations: Int, val deletedChunks: Int) {
    companion object {
        val NONE = PruneResult(0, 0)
    }
}

/**
 * Phase 056 — zero-knowledge incremental backup.
 *
 * Each snapshot stream is split by [ContentDefinedChunker]; every chunk is Zstd-compressed and sealed with
 * AES-256-GCM under a key derived from the backup master key and the chunk's keyed-HMAC id. Chunks already
 * present in the [BackupBlobStore] (same id) are not uploaded again. The manifest (chunk lists, media
 * manifest, Merkle root over chunk ciphertext hashes) is compressed, sealed and stored behind a header that
 * carries only the KDF salt/parameters and an HMAC that lets restore reject a wrong key early.
 */
class BackupEngine(
    private val blobStore: BackupBlobStore,
    private val source: BackupSnapshotSource,
    private val clock: Clock,
    private val dispatchers: AetherDispatchers,
    private val chunker: ContentDefinedChunker = ContentDefinedChunker(),
    private val random: SecureRandom = CryptoRandom.secure,
    private val retainedGenerations: Int = DEFAULT_RETAINED_GENERATIONS,
) {
    init {
        require(retainedGenerations >= 1) { "at least the newest generation is kept" }
    }

    /**
     * Writes a new generation and retires old ones. When the account's quota refuses an object, every generation but
     * the current `latest` is retired first and the generation is written once more: old generations must not lock
     * out the new one, and chunks already uploaded by the refused attempt are reused, not sent again.
     */
    suspend fun createBackup(keys: BackupKeys, sequence: Long): BackupResult = withContext(dispatchers.io) {
        try {
            writeGeneration(keys, sequence)
        } catch (e: BackupQuotaExceededException) {
            val freed = makeRoom(keys)
            if (freed.retiredGenerations == 0) throw e
            SafeLogger.w(TAG) { "backup quota full: retired ${freed.retiredGenerations} generation(s), retrying" }
            writeGeneration(keys, sequence)
        }
    }

    /** Retires every generation but the one `latest` names. */
    private suspend fun makeRoom(keys: BackupKeys): PruneResult {
        val latest = try {
            blobStore.get(BackupFormat.LATEST)
        } catch (e: FileNotFoundException) {
            SafeLogger.w(TAG, e) { "no earlier backup to make room from" }
            return PruneResult.NONE
        }
        if (latest.size != BACKUP_ID_BYTES) return PruneResult.NONE
        return prune(keys, latest, retain = 1)
    }

    private suspend fun writeGeneration(keys: BackupKeys, sequence: Long): BackupResult {
        var uploaded = 0
        var reused = 0
        var uploadedBytes = 0L
        // Ciphertext hashes of the chunks already stored, by object name. A manifest must name what is stored:
        // compressing the same plaintext again need not give the same bytes after a zstd upgrade.
        val stored = HashMap<String, ByteArray>()
        ownManifests(keys).forEach { (_, manifest) ->
            manifest.streams.forEach { s -> s.chunks.forEach { stored[BackupFormat.chunkName(it.id)] = it.cipherSha256 } }
        }
        val streams = source.streams().map { stream ->
            val refs = mutableListOf<ChunkRef>()
            var total = 0L
            stream.open().use { input ->
                chunker.split(input) { plaintext ->
                    val id = BackupFormat.chunkId(keys, plaintext)
                    val name = BackupFormat.chunkName(id)
                    var cipherSha256 = if (blobStore.exists(name)) stored[name] ?: storedHash(keys, id, name) else null
                    if (cipherSha256 != null) {
                        reused++
                    } else {
                        val compressed = Zstd.compress(plaintext, BackupFormat.ZSTD_LEVEL)
                        val ciphertext = BackupFormat.encryptChunk(keys, id, compressed)
                        blobStore.put(name, ciphertext)
                        uploaded++
                        uploadedBytes += ciphertext.size
                        cipherSha256 = Sha.sha256(ciphertext)
                    }
                    stored[name] = cipherSha256
                    refs += ChunkRef(id, plaintext.size, cipherSha256)
                    total += plaintext.size
                    wipeAll(plaintext)
                }
            }
            StreamManifest(stream.name, total, refs)
        }
        val backupId = CryptoRandom.bytes(16, random)
        val leaves = streams.flatMap { s -> s.chunks.map { MerkleTree.leafHash(it.cipherSha256) } }
        val root = MerkleTree.rootOfLeafHashes(leaves)
        val manifest = BackupManifest(backupId, sequence, clock.nowMillis(), streams, source.mediaManifest(), root)
        val header = BackupFormat.header(keys.descriptor)
        val blob = ByteWriter().bytes(header).raw(BackupFormat.headerMac(keys, header))
            .raw(BackupFormat.sealManifest(keys, header, manifest.serialize(), random)).toByteArray()
        blobStore.put(BackupFormat.manifestName(backupId), blob)
        uploadedBytes += blob.size
        blobStore.put(BackupFormat.LATEST, backupId)
        // The new generation is complete; retiring old ones is best effort and the next backup retries it.
        val pruned = try {
            prune(keys, backupId)
        } catch (e: IOException) {
            SafeLogger.w(TAG) { "prune deferred: ${e.javaClass.simpleName}" }
            PruneResult.NONE
        }
        SafeLogger.i(TAG) {
            "backup seq=$sequence uploaded=$uploaded reused=$reused bytes=$uploadedBytes " +
                "retired=${pruned.retiredGenerations} deleted=${pruned.deletedChunks}"
        }
        return BackupResult(
            backupId.toHex(), sequence, uploaded, reused, uploadedBytes, root, pruned.retiredGenerations, pruned.deletedChunks,
        )
    }

    /**
     * Retires every generation of this key beyond the newest [retain] (by sequence, then creation time; [current] is
     * always kept) and deletes the chunks only retired generations reference.
     *
     * Only known garbage is deleted: a chunk no manifest references (an upload in flight, or one left by an
     * interrupted backup) is never touched, so a concurrent backup cannot lose a chunk it just uploaded. Manifests
     * of another key or that do not open are left alone. Manifests go first, so a failure part-way never leaves a
     * manifest pointing at a missing chunk. A read failure aborts before anything is deleted.
     */
    suspend fun prune(keys: BackupKeys, current: ByteArray, retain: Int = retainedGenerations): PruneResult = withContext(dispatchers.io) {
        val generations = ownManifests(keys)
        val ordered = generations.sortedWith(
            compareByDescending<Pair<String, BackupManifest>> { it.second.backupId.contentEquals(current) }
                .thenByDescending { it.second.sequence }
                .thenByDescending { it.second.createdAtMillis },
        )
        val kept = ordered.take(retain.coerceAtLeast(1))
        val retired = ordered.drop(retain.coerceAtLeast(1))
        if (retired.isEmpty()) return@withContext PruneResult.NONE
        val live = kept.flatMapTo(HashSet()) { (_, m) -> m.chunkNames() }
        val garbage = retired.flatMapTo(LinkedHashSet()) { (_, m) -> m.chunkNames() }.apply { removeAll(live) }
        retired.forEach { (name, _) -> blobStore.delete(name) }
        garbage.forEach { blobStore.delete(it) }
        PruneResult(retired.size, garbage.size)
    }

    /** The manifests of this key, by object name. */
    private suspend fun ownManifests(keys: BackupKeys): List<Pair<String, BackupManifest>> =
        blobStore.list(BackupFormat.MANIFEST_PREFIX).mapNotNull { name ->
            val hex = name.removePrefix(BackupFormat.MANIFEST_PREFIX)
            if (!BACKUP_ID.matches(hex)) return@mapNotNull null
            val blob = try {
                blobStore.get(name)
            } catch (e: FileNotFoundException) {
                SafeLogger.w(TAG, e) { "manifest vanished while reading" }
                return@mapNotNull null
            }
            BackupFormat.openOwnManifest(keys, hex.hexToBytes(), blob)?.let { name to it }
        }

    /**
     * The hash of a stored chunk no manifest names (left by an interrupted backup), or null if it is gone or does not
     * open, in which case it is written again.
     */
    private suspend fun storedHash(keys: BackupKeys, id: ByteArray, name: String): ByteArray? = try {
        val ciphertext = blobStore.get(name)
        wipeAll(BackupFormat.decryptChunk(keys, id, ciphertext))
        Sha.sha256(ciphertext)
    } catch (e: FileNotFoundException) {
        SafeLogger.w(TAG, e) { "chunk vanished, writing it again" }
        null
    } catch (e: CryptoException) {
        SafeLogger.w(TAG, e) { "stored chunk does not open, writing it again" }
        null
    }

    private fun BackupManifest.chunkNames(): Sequence<String> =
        streams.asSequence().flatMap { s -> s.chunks.asSequence().map { BackupFormat.chunkName(it.id) } }

    companion object {
        /** The newest generation plus one fallback. */
        const val DEFAULT_RETAINED_GENERATIONS = 2
        private val BACKUP_ID = Regex("^[0-9a-f]{32}$")
        private const val BACKUP_ID_BYTES = 16
        private const val TAG = "BackupEngine"
    }
}
