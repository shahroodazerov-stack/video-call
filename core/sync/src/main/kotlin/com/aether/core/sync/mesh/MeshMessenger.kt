package com.aether.core.sync.mesh

import com.aether.core.common.id.Ulid
import com.aether.core.common.id.UlidGenerator
import com.aether.core.common.log.SafeLogger
import com.aether.core.network.relay.DeviceCredentials
import com.aether.core.proto.wire.EncryptedMessage
import com.aether.core.proto.wire.serverFrame
import com.aether.core.sync.engine.SyncEngine
import com.aether.core.sync.outbox.DeviceAddress
import com.aether.core.sync.outbox.OutboundEnvelopeSealer
import com.aether.core.sync.outbox.OutboxPayload
import com.aether.core.sync.outbox.SealResult
import com.google.protobuf.InvalidProtocolBufferException
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** A connected, identified mesh neighbour. */
data class MeshPeer(val endpointId: String, val user: Ulid, val device: Int)

/** An already-encrypted media object (a voice note sealed with its attachment media key). */
class MeshBlob(val mediaId: ByteArray, val encrypted: ByteArray)

/** Receives voice-note ciphertext that arrived over the mesh, keyed by `MediaAttachment.media_id`. */
fun interface MeshBlobSink {
    suspend fun store(mediaId: ByteArray, encrypted: ByteArray)
}

sealed interface MeshSendResult {
    data class Delivered(val peers: List<MeshPeer>) : MeshSendResult

    /** None of the recipient's devices is connected over the mesh. */
    data object NoReachablePeer : MeshSendResult

    /** No ratchet session with these devices yet (sessions need prekeys, which need the server). */
    data class MissingSessions(val devices: List<DeviceAddress>) : MeshSendResult

    data object TooLarge : MeshSendResult
}

/**
 * Phase 077 — end-to-end encrypted text and small voice notes over the local mesh when there is no internet.
 *
 * Envelopes are sealed by the same [OutboundEnvelopeSealer] as relay sends (pairwise Double Ratchet, compressed
 * before encryption) and arrive as ordinary `EncryptedMessage`s, applied by [SyncEngine.processBatch] exactly
 * like server deliveries. Because the message id is the de-duplication key everywhere, the outbox may still
 * deliver the same message via the relay later: the copy that arrives second is ignored.
 *
 * Peers announce `(user, device)` in a hello; envelopes whose sender fields disagree with the hello are dropped,
 * and a forged hello gains nothing because decryption needs the claimed device's ratchet session.
 */
class MeshMessenger(
    private val transport: MeshTransport,
    private val sealer: OutboundEnvelopeSealer,
    private val engine: SyncEngine,
    private val credentials: DeviceCredentials,
    private val blobs: MeshBlobSink?,
    private val ids: UlidGenerator,
) {
    private val _peers = MutableStateFlow<Map<String, MeshPeer>>(emptyMap())
    private val transfers = HashMap<Pair<String, Ulid>, Transfer>()

    val peers: StateFlow<Map<String, MeshPeer>> = _peers.asStateFlow()

    fun start(scope: CoroutineScope): Job = scope.launch {
        transport.events.collect { event ->
            // Every event comes from a nearby device: one that cannot be handled (a full disk while storing a voice
            // note, a database error) is logged and dropped, never allowed to end listening for the rest.
            try {
                handle(event)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                SafeLogger.w(TAG, e) { "mesh event dropped" }
            }
        }
    }

    private suspend fun handle(event: MeshEvent) = when (event) {
        is MeshEvent.Connected -> hello(event.endpointId)
        is MeshEvent.Disconnected -> forget(event.endpointId)
        is MeshEvent.Received -> receive(event.endpointId, event.bytes)
    }

    suspend fun send(envelope: OutboxPayload.Envelope, voiceNote: MeshBlob? = null): MeshSendResult {
        if (voiceNote != null && (voiceNote.encrypted.size > MAX_BLOB_BYTES || voiceNote.mediaId.size > MeshFrame.MAX_MEDIA_ID)) {
            return MeshSendResult.TooLarge
        }
        // There is no relay on the mesh to fan a Sender-Key envelope out: peers always get pairwise envelopes.
        val sealed = when (val result = sealer.seal(envelope.pairwise())) {
            is SealResult.Sealed -> result.envelopes
            is SealResult.MissingSessions -> return MeshSendResult.MissingSessions(result.devices)
            SealResult.NoDevices, is SealResult.Deferred -> return MeshSendResult.NoReachablePeer
        }
        val byDevice = _peers.value.values.associateBy { it.user to it.device }
        val routes = sealed.mapNotNull { msg ->
            val user = Ulid.fromBytes(msg.recipient.toByteArray())
            byDevice[user to msg.recipientDevice]?.let { it to MeshFrame.encode(MeshFrame.Envelope(msg.toByteArray())) }
        }
        if (routes.isEmpty()) return MeshSendResult.NoReachablePeer
        if (routes.any { it.second.size > MeshTransport.MAX_PAYLOAD }) return MeshSendResult.TooLarge
        val delivered = routes.filter { (peer, frame) ->
            (voiceNote == null || sendBlob(peer, voiceNote)) && transport.send(peer.endpointId, frame)
        }.map { it.first }
        return if (delivered.isEmpty()) MeshSendResult.NoReachablePeer else MeshSendResult.Delivered(delivered)
    }

    private suspend fun sendBlob(peer: MeshPeer, blob: MeshBlob): Boolean {
        val transfer = ids.next()
        val chunks = blob.encrypted.toList().chunked(MeshFrame.CHUNK_DATA).ifEmpty { listOf(emptyList()) }
        return chunks.withIndex().all { (i, chunk) ->
            val frame = MeshFrame.BlobChunk(transfer, i, chunks.size, blob.mediaId, chunk.toByteArray())
            transport.send(peer.endpointId, MeshFrame.encode(frame))
        }
    }

    private suspend fun hello(endpointId: String) {
        val frame = MeshFrame.Hello(credentials.userId(), credentials.deviceId())
        transport.send(endpointId, MeshFrame.encode(frame))
    }

    private fun forget(endpointId: String) {
        _peers.update { it - endpointId }
        synchronized(transfers) { transfers.keys.removeAll { it.first == endpointId } }
    }

    private suspend fun receive(endpointId: String, bytes: ByteArray) {
        when (val frame = MeshFrame.decode(bytes)) {
            is MeshFrame.Hello -> _peers.update { it + (endpointId to MeshPeer(endpointId, frame.user, frame.device)) }
            is MeshFrame.Envelope -> deliver(endpointId, frame)
            is MeshFrame.BlobChunk -> chunk(endpointId, frame)
            null -> SafeLogger.d(TAG) { "malformed mesh frame dropped" }
        }
    }

    private suspend fun deliver(endpointId: String, frame: MeshFrame.Envelope) {
        val peer = _peers.value[endpointId] ?: return
        val message = try {
            EncryptedMessage.parseFrom(frame.encryptedMessage)
        } catch (_: InvalidProtocolBufferException) {
            return
        }
        val sender = runCatching { Ulid.fromBytes(message.senderUser.toByteArray()) }.getOrNull()
        val self = credentials.userId()
        val addressedToUs = runCatching { Ulid.fromBytes(message.recipient.toByteArray()) }.getOrNull() == self &&
            (message.recipientDevice == 0 || message.recipientDevice == credentials.deviceId())
        if (sender != peer.user || message.senderDevice != peer.device || !addressedToUs) {
            SafeLogger.w(TAG) { "mesh envelope with mismatched addressing dropped" }
            return
        }
        // Mesh deliveries have no server mailbox row, so there is nothing to acknowledge.
        engine.processBatch(listOf(serverFrame { deliver = message })) { }
    }

    private suspend fun chunk(endpointId: String, frame: MeshFrame.BlobChunk) {
        if (_peers.value[endpointId] == null || frame.count > MAX_CHUNKS) return
        val complete = synchronized(transfers) {
            val key = endpointId to frame.transferId
            val transfer = transfers.getOrPut(key) { Transfer(frame.mediaId, frame.count) }
            if (transfer.count != frame.count || !transfer.mediaId.contentEquals(frame.mediaId)) return
            transfer.chunks[frame.index] = frame.data
            transfer.bytes += frame.data.size
            if (transfer.bytes > MAX_BLOB_BYTES || transfers.size > MAX_TRANSFERS) {
                transfers.remove(key)
                return
            }
            if (transfer.chunks.size == transfer.count) transfers.remove(key) else null
        } ?: return
        val out = ByteArrayOutputStream(complete.bytes)
        for (i in 0 until complete.count) out.write(complete.chunks.getValue(i))
        blobs?.store(complete.mediaId, out.toByteArray())
    }

    private class Transfer(val mediaId: ByteArray, val count: Int) {
        val chunks = HashMap<Int, ByteArray>()
        var bytes = 0
    }

    companion object {
        /** Small voice notes only: ~60 s of 16 kbps Opus plus AEAD overhead. */
        const val MAX_BLOB_BYTES = 512 * 1024
        private const val MAX_CHUNKS = MAX_BLOB_BYTES / MeshFrame.CHUNK_DATA + 1
        private const val MAX_TRANSFERS = 16
        private const val TAG = "MeshMessenger"
    }
}
