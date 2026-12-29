package com.aether.core.sync.mesh

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.security.MessageDigest
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** Transfer progress for an offline P2P AI pack transfer over Bluetooth RFCOMM / Wi-Fi Direct. */
data class P2pPackTransferState(
    val packId: String,
    val peerId: String,
    val incoming: Boolean,
    val transferredChunks: Int,
    val totalChunks: Int,
    val verifiedInstalled: Boolean = false,
    val error: String? = null,
) {
    val progress: Float get() = if (totalChunks <= 0) 0f else (transferredChunks.toFloat() / totalChunks).coerceIn(0f, 1f)
}

/**
 * Play-Services-free P2P Offline AI Pack Sharing wire protocol & resumable transfer engine.
 *
 * Allows phones that already have Vosk Persian/English ASR, offline TTS, neural voice enhancer,
 * or standalone Face-Mesh packs to beam them offline over Bluetooth RFCOMM or Wi-Fi Direct
 * ([MeshTransport]) to neighbors trapped in an internet blackout.
 *
 * Frame discriminators (disjoint from [MeshFrame] `0x01..0x04`):
 * - `0x05` `PACK_OFFER`   `[0x05][idLen:1][packId][totalBytes:8][totalChunks:4][sha256:32]`
 * - `0x06` `PACK_REQUEST` `[0x06][idLen:1][packId][startChunk:4]`
 * - `0x07` `PACK_CHUNK`   `[0x07][idLen:1][packId][chunkIndex:4][totalChunks:4][data]`
 * - `0x08` `PACK_ACK`     `[0x08][idLen:1][packId][nextExpectedChunk:4][completed:1]`
 */
class P2pPackSharingEngine(
    private val packsDir: File,
    private val transport: MeshTransport,
    private val catalog: List<OfflineAiPackSpec> = OfflineAiPackCatalog.packs,
    private val chunkSize: Int = DEFAULT_CHUNK_BYTES,
) {
    init {
        require(chunkSize in 1024..MAX_CHUNK_BYTES) { "chunkSize out of transport bounds" }
        packsDir.mkdirs()
    }

    private data class IncomingAssembly(
        val packId: String,
        val expectedSha256: ByteArray,
        val totalBytes: Long,
        val totalChunks: Int,
        val partFile: File,
        var nextChunk: Int = 0,
    )

    private val incomingAssemblies = mutableMapOf<String, IncomingAssembly>()
    private val _transfers = MutableStateFlow<Map<String, P2pPackTransferState>>(emptyMap())
    val transfers: StateFlow<Map<String, P2pPackTransferState>> = _transfers.asStateFlow()

    /** Lists IDs of packs currently installed locally and available to share with nearby phones. */
    fun installedPackIds(): Set<String> = catalog
        .filter { installedFile(it.id).isFile }
        .map { it.id }
        .toSet()

    /** Returns the installed file path for [packId]. */
    fun installedFile(packId: String): File = File(packsDir, "$packId.pack")

    /** Advertises a locally installed pack to [peerId] over Bluetooth / Wi-Fi Direct. */
    suspend fun offerInstalledPack(peerId: String, packId: String): Boolean {
        val file = installedFile(packId)
        if (!file.isFile) return false
        val totalBytes = file.length()
        if (totalBytes <= 0L) return false
        val totalChunks = ((totalBytes + chunkSize - 1L) / chunkSize).toInt()
        val sha256 = sha256File(file)
        val frame = encodeOffer(packId, totalBytes, totalChunks, sha256)
        transport.send(peerId, frame)
        return true
    }

    /** Processes one raw mesh frame from [peerId]. Returns `true` if handled as a P2P pack frame. */
    suspend fun handleIncomingFrame(peerId: String, payload: ByteArray): Boolean {
        if (payload.isEmpty()) return false
        return when (payload[0]) {
            FRAME_PACK_OFFER -> {
                handleOffer(peerId, payload)
                true
            }
            FRAME_PACK_REQUEST -> {
                handleRequest(peerId, payload)
                true
            }
            FRAME_PACK_CHUNK -> {
                handleChunk(peerId, payload)
                true
            }
            FRAME_PACK_ACK -> {
                handleAck(peerId, payload)
                true
            }
            else -> false
        }
    }

    private suspend fun handleOffer(peerId: String, raw: ByteArray) {
        val offer = decodeOffer(raw) ?: return
        val spec = catalog.firstOrNull { it.id == offer.packId } ?: return
        if (installedFile(offer.packId).isFile) return

        // Enforce pinned SHA-256 digest unless catalog explicitly marks a locally provisioned pack.
        val expectedHash = if (spec.allowCustomDigestForLocalBundle) {
            offer.sha256
        } else {
            hexToBytes(spec.sha256Hex)
        }
        if (!MessageDigest.isEqual(offer.sha256, expectedHash)) {
            updateTransfer(
                P2pPackTransferState(
                    packId = offer.packId,
                    peerId = peerId,
                    incoming = true,
                    transferredChunks = 0,
                    totalChunks = offer.totalChunks,
                    error = "SHA-256 mismatch against pinned catalog",
                ),
            )
            return
        }

        val partFile = File(packsDir, "${offer.packId}.part")
        val existingChunks = if (partFile.isFile) (partFile.length() / chunkSize).toInt().coerceAtMost(offer.totalChunks) else 0
        incomingAssemblies[offer.packId] = IncomingAssembly(
            packId = offer.packId,
            expectedSha256 = expectedHash,
            totalBytes = offer.totalBytes,
            totalChunks = offer.totalChunks,
            partFile = partFile,
            nextChunk = existingChunks,
        )
        updateTransfer(
            P2pPackTransferState(
                packId = offer.packId,
                peerId = peerId,
                incoming = true,
                transferredChunks = existingChunks,
                totalChunks = offer.totalChunks,
            ),
        )
        transport.send(peerId, encodeRequest(offer.packId, existingChunks))
    }

    private suspend fun handleRequest(peerId: String, raw: ByteArray) {
        val req = decodeRequest(raw) ?: return
        val file = installedFile(req.packId)
        if (!file.isFile) return
        val totalBytes = file.length()
        val totalChunks = ((totalBytes + chunkSize - 1L) / chunkSize).toInt()
        val start = req.startChunk.coerceIn(0, totalChunks)

        RandomAccessFile(file, "r").use { raf ->
            val buf = ByteArray(chunkSize)
            for (idx in start until totalChunks) {
                raf.seek(idx.toLong() * chunkSize)
                val read = raf.read(buf)
                if (read <= 0) break
                val slice = if (read == buf.size) buf else buf.copyOf(read)
                transport.send(peerId, encodeChunk(req.packId, idx, totalChunks, slice))
                updateTransfer(
                    P2pPackTransferState(
                        packId = req.packId,
                        peerId = peerId,
                        incoming = false,
                        transferredChunks = idx + 1,
                        totalChunks = totalChunks,
                    ),
                )
            }
        }
    }

    private suspend fun handleChunk(peerId: String, raw: ByteArray) {
        val chunk = decodeChunk(raw) ?: return
        val assembly = incomingAssemblies[chunk.packId] ?: return
        if (chunk.index != assembly.nextChunk || chunk.totalChunks != assembly.totalChunks) return

        RandomAccessFile(assembly.partFile, "rw").use { raf ->
            raf.seek(chunk.index.toLong() * chunkSize)
            raf.write(chunk.data)
        }
        assembly.nextChunk = chunk.index + 1

        val completed = assembly.nextChunk >= assembly.totalChunks
        if (!completed) {
            updateTransfer(
                P2pPackTransferState(
                    packId = assembly.packId,
                    peerId = peerId,
                    incoming = true,
                    transferredChunks = assembly.nextChunk,
                    totalChunks = assembly.totalChunks,
                ),
            )
            if (assembly.nextChunk % ACK_INTERVAL_CHUNKS == 0) {
                transport.send(peerId, encodeAck(assembly.packId, assembly.nextChunk, completed = false))
            }
            return
        }

        // Verify exact size and full SHA-256 digest before atomic promotion!
        val actualDigest = sha256File(assembly.partFile)
        val valid = assembly.partFile.length() == assembly.totalBytes &&
            MessageDigest.isEqual(actualDigest, assembly.expectedSha256)
        incomingAssemblies.remove(assembly.packId)

        if (valid) {
            val finalFile = installedFile(assembly.packId)
            finalFile.delete()
            val promoted = assembly.partFile.renameTo(finalFile)
            if (!promoted) {
                assembly.partFile.copyTo(finalFile, overwrite = true)
                assembly.partFile.delete()
            }
            updateTransfer(
                P2pPackTransferState(
                    packId = assembly.packId,
                    peerId = peerId,
                    incoming = true,
                    transferredChunks = assembly.totalChunks,
                    totalChunks = assembly.totalChunks,
                    verifiedInstalled = true,
                ),
            )
            transport.send(peerId, encodeAck(assembly.packId, assembly.totalChunks, completed = true))
        } else {
            assembly.partFile.delete()
            updateTransfer(
                P2pPackTransferState(
                    packId = assembly.packId,
                    peerId = peerId,
                    incoming = true,
                    transferredChunks = 0,
                    totalChunks = assembly.totalChunks,
                    error = "Corrupted P2P transfer: SHA-256 verification failed",
                ),
            )
        }
    }

    private fun handleAck(peerId: String, raw: ByteArray) {
        val ack = decodeAck(raw) ?: return
        _transfers.update { map ->
            val prev = map[ack.packId] ?: return@update map
            map + (
                ack.packId to prev.copy(
                    peerId = peerId,
                    transferredChunks = ack.nextExpectedChunk,
                    verifiedInstalled = ack.completed,
                )
                )
        }
    }

    private fun updateTransfer(state: P2pPackTransferState) {
        _transfers.update { it + (state.packId to state) }
    }

    private data class DecodedOffer(val packId: String, val totalBytes: Long, val totalChunks: Int, val sha256: ByteArray)
    private data class DecodedRequest(val packId: String, val startChunk: Int)
    private data class DecodedChunk(val packId: String, val index: Int, val totalChunks: Int, val data: ByteArray)
    private data class DecodedAck(val packId: String, val nextExpectedChunk: Int, val completed: Boolean)

    companion object {
        const val FRAME_PACK_OFFER: Byte = 5
        const val FRAME_PACK_REQUEST: Byte = 6
        const val FRAME_PACK_CHUNK: Byte = 7
        const val FRAME_PACK_ACK: Byte = 8
        const val DEFAULT_CHUNK_BYTES: Int = 24 * 1024
        const val MAX_CHUNK_BYTES: Int = MeshTransport.MAX_PAYLOAD - 256
        private const val ACK_INTERVAL_CHUNKS: Int = 8

        fun encodeOffer(packId: String, totalBytes: Long, totalChunks: Int, sha256: ByteArray): ByteArray {
            val idBytes = packId.encodeToByteArray()
            require(idBytes.size in 1..127 && sha256.size == 32)
            return ByteBuffer.allocate(2 + idBytes.size + 8 + 4 + 32)
                .put(FRAME_PACK_OFFER)
                .put(idBytes.size.toByte())
                .put(idBytes)
                .putLong(totalBytes)
                .putInt(totalChunks)
                .put(sha256)
                .array()
        }

        private fun decodeOffer(raw: ByteArray): DecodedOffer? {
            if (raw.size < 47 || raw[0] != FRAME_PACK_OFFER) return null
            val buf = ByteBuffer.wrap(raw, 1, raw.size - 1)
            val idLen = buf.get().toInt() and 0xFF
            if (idLen == 0 || buf.remaining() != idLen + 8 + 4 + 32) return null
            val id = ByteArray(idLen).also { buf.get(it) }.decodeToString()
            val totalBytes = buf.long
            val totalChunks = buf.int
            val sha = ByteArray(32).also { buf.get(it) }
            if (totalBytes <= 0L || totalChunks <= 0) return null
            return DecodedOffer(id, totalBytes, totalChunks, sha)
        }

        fun encodeRequest(packId: String, startChunk: Int): ByteArray {
            val idBytes = packId.encodeToByteArray()
            require(idBytes.size in 1..127)
            return ByteBuffer.allocate(2 + idBytes.size + 4)
                .put(FRAME_PACK_REQUEST)
                .put(idBytes.size.toByte())
                .put(idBytes)
                .putInt(startChunk)
                .array()
        }

        private fun decodeRequest(raw: ByteArray): DecodedRequest? {
            if (raw.size < 7 || raw[0] != FRAME_PACK_REQUEST) return null
            val buf = ByteBuffer.wrap(raw, 1, raw.size - 1)
            val idLen = buf.get().toInt() and 0xFF
            if (idLen == 0 || buf.remaining() != idLen + 4) return null
            val id = ByteArray(idLen).also { buf.get(it) }.decodeToString()
            val start = buf.int
            if (start < 0) return null
            return DecodedRequest(id, start)
        }

        fun encodeChunk(packId: String, index: Int, totalChunks: Int, data: ByteArray): ByteArray {
            val idBytes = packId.encodeToByteArray()
            require(idBytes.size in 1..127)
            return ByteBuffer.allocate(2 + idBytes.size + 8 + data.size)
                .put(FRAME_PACK_CHUNK)
                .put(idBytes.size.toByte())
                .put(idBytes)
                .putInt(index)
                .putInt(totalChunks)
                .put(data)
                .array()
        }

        private fun decodeChunk(raw: ByteArray): DecodedChunk? {
            if (raw.size < 11 || raw[0] != FRAME_PACK_CHUNK) return null
            val buf = ByteBuffer.wrap(raw, 1, raw.size - 1)
            val idLen = buf.get().toInt() and 0xFF
            if (idLen == 0 || buf.remaining() <= idLen + 8) return null
            val id = ByteArray(idLen).also { buf.get(it) }.decodeToString()
            val idx = buf.int
            val total = buf.int
            if (idx < 0 || total <= 0 || idx >= total) return null
            val data = ByteArray(buf.remaining()).also { buf.get(it) }
            return DecodedChunk(id, idx, total, data)
        }

        fun encodeAck(packId: String, nextExpectedChunk: Int, completed: Boolean): ByteArray {
            val idBytes = packId.encodeToByteArray()
            require(idBytes.size in 1..127)
            return ByteBuffer.allocate(2 + idBytes.size + 5)
                .put(FRAME_PACK_ACK)
                .put(idBytes.size.toByte())
                .put(idBytes)
                .putInt(nextExpectedChunk)
                .put(if (completed) 1.toByte() else 0.toByte())
                .array()
        }

        private fun decodeAck(raw: ByteArray): DecodedAck? {
            if (raw.size < 8 || raw[0] != FRAME_PACK_ACK) return null
            val buf = ByteBuffer.wrap(raw, 1, raw.size - 1)
            val idLen = buf.get().toInt() and 0xFF
            if (idLen == 0 || buf.remaining() != idLen + 5) return null
            val id = ByteArray(idLen).also { buf.get(it) }.decodeToString()
            val next = buf.int
            val done = buf.get().toInt() != 0
            return DecodedAck(id, next, done)
        }

        fun sha256File(file: File): ByteArray {
            val md = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buf = ByteArray(8192)
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    md.update(buf, 0, n)
                }
            }
            return md.digest()
        }

        fun hexToBytes(hex: String): ByteArray {
            require(hex.length % 2 == 0)
            return ByteArray(hex.length / 2) { i ->
                hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
            }
        }
    }
}
