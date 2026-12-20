package com.aether.core.crypto.backup

import com.aether.core.crypto.MalformedDataException
import com.aether.core.crypto.util.ByteReader
import com.aether.core.crypto.util.ByteWriter
import java.io.IOException
import java.io.InputStream

/** The server refused an object because the account's backup quota is used up. */
class BackupQuotaExceededException(message: String, cause: Throwable? = null) : IOException(message, cause)

/** Opaque, server-side object storage (the server sees only random-looking names and ciphertext). */
interface BackupBlobStore {
    suspend fun exists(name: String): Boolean

    /** @throws BackupQuotaExceededException if the account's quota has no room for [data]. */
    suspend fun put(name: String, data: ByteArray)

    /** @throws java.io.IOException if missing or unreachable. */
    suspend fun get(name: String): ByteArray

    suspend fun list(prefix: String): List<String>

    /** Removes [name]; removing a missing object succeeds. */
    suspend fun delete(name: String)
}

/** One logical stream of the snapshot (e.g. "db" = SQLCipher export, "prefs"). */
class SnapshotStream(val name: String, val open: suspend () -> InputStream)

/** Reference to a media object (already E2EE on the media server) recorded in the backup. */
class MediaManifestEntry(val mediaId: String, val sizeBytes: Long, val sha256: ByteArray, val attachmentPointer: ByteArray)

/** Supplied by the database layer (exporter); `:core:crypto` never reads the DB itself. */
interface BackupSnapshotSource {
    suspend fun streams(): List<SnapshotStream>

    suspend fun mediaManifest(): List<MediaManifestEntry>
}

class ChunkRef(val id: ByteArray, val plainLength: Int, val cipherSha256: ByteArray)

class StreamManifest(val name: String, val totalLength: Long, val chunks: List<ChunkRef>)

/** The encrypted index of one backup generation. */
class BackupManifest(
    val backupId: ByteArray,
    val sequence: Long,
    val createdAtMillis: Long,
    val streams: List<StreamManifest>,
    val media: List<MediaManifestEntry>,
    val merkleRoot: ByteArray,
) {
    /** Merkle leaves: every chunk's ciphertext SHA-256 in manifest order. */
    val leaves: List<ByteArray> get() = streams.flatMap { s -> s.chunks.map { it.cipherSha256 } }

    fun serialize(): ByteArray {
        val w = ByteWriter().byte(VERSION).raw(backupId).long(sequence).long(createdAtMillis).int(streams.size)
        streams.forEach { s ->
            w.string(s.name).long(s.totalLength).int(s.chunks.size)
            s.chunks.forEach { c -> w.raw(c.id).int(c.plainLength).raw(c.cipherSha256) }
        }
        w.int(media.size)
        media.forEach { m -> w.string(m.mediaId).long(m.sizeBytes).raw(m.sha256).bytes(m.attachmentPointer) }
        return w.raw(merkleRoot).toByteArray()
    }

    companion object {
        private const val VERSION = 1
        private const val MAX_ENTRIES = 10_000_000

        fun deserialize(bytes: ByteArray): BackupManifest {
            val r = ByteReader(bytes)
            if (r.byte() != VERSION) throw MalformedDataException("manifest version")
            val id = r.raw(16)
            val seq = r.long()
            val created = r.long()
            val streams = List(bounded(r.int())) {
                val name = r.string()
                val total = r.long()
                StreamManifest(name, total, List(bounded(r.int())) { ChunkRef(r.raw(32), r.int(), r.raw(32)) })
            }
            val media = List(bounded(r.int())) { MediaManifestEntry(r.string(), r.long(), r.raw(32), r.bytes()) }
            val root = r.raw(32)
            r.expectEnd()
            return BackupManifest(id, seq, created, streams, media, root)
        }

        private fun bounded(n: Int): Int = if (n in 0..MAX_ENTRIES) n else throw MalformedDataException("manifest entry count")
    }
}

data class BackupResult(
    val backupIdHex: String,
    val sequence: Long,
    val uploadedChunks: Int,
    val reusedChunks: Int,
    val uploadedBytes: Long,
    val merkleRoot: ByteArray,
    val retiredGenerations: Int = 0,
    val deletedChunks: Int = 0,
)
