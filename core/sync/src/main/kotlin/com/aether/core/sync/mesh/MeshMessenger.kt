package com.aether.core.sync.mesh

import com.aether.core.common.id.Ulid
import com.aether.core.common.id.UlidGenerator
import com.aether.core.common.log.SafeLogger
import com.aether.core.network.relay.DeviceCredentials
import com.aether.core.proto.WireIds.toByteString
import com.aether.core.proto.wire.EncryptedMessage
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
    /** Nearby queued the bytes. Only a normal recipient receipt can advance delivery state. */
    data class Queued(val peers: List<MeshPeer>) : MeshSendResult

    /** Admitted into the DTN store-and-forward queue and forwarded to any currently connected carriers. */
    data class Carried(val bundleIds: List<Ulid>, val peers: List<MeshPeer>) : MeshSendResult

    /** None of the recipient's devices is connected over the mesh. */
    data object NoReachablePeer : MeshSendResult

    /** No ratchet session with these devices yet (sessions need prekeys, which need the server). */
    data class MissingSessions(val devices: List<DeviceAddress>) : MeshSendResult

    data object TooLarge : MeshSendResult
}

/**
 * Phase 077 — end-to-end encrypted text and small voice notes over the local mesh when there is no internet,
 * extended with carrier-oblivious multi-hop store-and-forward DTN bundles for total RF/IP blackouts.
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
    private val allowed: suspend (MeshPeer) -> Boolean,
    private val nowMillis: () -> Long,
    private val dtn: DtnStore? = null,
) {
    private val _peers = MutableStateFlow<Map<String, MeshPeer>>(emptyMap())
    private val quota = MeshQuota()
    private val transfers = HashMap<Pair<String, Ulid>, Transfer>()

    val peers: StateFlow<Map<String, MeshPeer>> = _peers.asStateFlow()

    fun start(scope: CoroutineScope, intendedPeer: String? = null): Job = scope.launch {
        try {
            transport.events.collect { event ->
                try {
                    handle(event, intendedPeer)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    SafeLogger.w(TAG, e) { "mesh event dropped" }
                }
            }
        } finally {
            _peers.value = emptyMap()
            quota.clear()
            synchronized(transfers) { transfers.clear() }
        }
    }

    private suspend fun handle(event: MeshEvent, intendedPeer: String?) = when (event) {
        is MeshEvent.Connected -> hello(event.endpointId)
        is MeshEvent.Disconnected -> forget(event.endpointId)
        is MeshEvent.Received -> receive(event.endpointId, event.bytes, intendedPeer)
    }

    suspend fun send(envelope: OutboxPayload.Envelope, voiceNote: MeshBlob? = null): MeshSendResult {
        if (voiceNote != null && (voiceNote.encrypted.size > MAX_BLOB_BYTES || voiceNote.mediaId.size > MeshFrame.MAX_MEDIA_ID)) {
            return MeshSendResult.TooLarge
        }
        val now = nowMillis()
        if (envelope.deliverAtMillis > now || envelope.expiresAtMillis in 1L..now) return MeshSendResult.NoReachablePeer
        val destinations = _peers.value.values.filter {
            it.user.toString() in envelope.recipients && (envelope.onlyDevice == 0 || it.device == envelope.onlyDevice) && allowed(it)
        }
        if (destinations.isEmpty()) return MeshSendResult.NoReachablePeer
        // There is no relay on the mesh to fan a Sender-Key envelope out: peers always get pairwise envelopes.
        val sealed = when (val result = sealer.seal(envelope.pairwise())) {
            is SealResult.Sealed -> result.envelopes
            is SealResult.MissingSessions -> return MeshSendResult.MissingSessions(result.devices)
            SealResult.NoDevices, is SealResult.Deferred -> return MeshSendResult.NoReachablePeer
        }
        return route(destinations, sealed, voiceNote)
    }

    /**
     * Multi-hop store-and-forward send for total blackouts: delivers directly if the recipient is currently
     * connected, otherwise admits an end-to-end encrypted [DtnBundle] into [dtn] and forwards it to connected
     * neighbor carriers (and opportunistically to future peers on [MeshFrame.Hello]).
     */
    suspend fun sendDtn(
        envelope: OutboxPayload.Envelope,
        ttlMillis: Long = DEFAULT_DTN_TTL_MS,
        maxHops: Int = DtnStore.DEFAULT_MAX_HOPS,
    ): MeshSendResult {
        val direct = send(envelope)
        if (direct !is MeshSendResult.NoReachablePeer) return direct
        val store = dtn ?: return MeshSendResult.NoReachablePeer
        val now = nowMillis()
        if (envelope.deliverAtMillis > now || envelope.expiresAtMillis in 1L..now) return MeshSendResult.NoReachablePeer
        val sealed = when (val result = sealer.seal(envelope.pairwise())) {
            is SealResult.Sealed -> result.envelopes
            is SealResult.MissingSessions -> return MeshSendResult.MissingSessions(result.devices)
            SealResult.NoDevices, is SealResult.Deferred -> return MeshSendResult.NoReachablePeer
        }
        return admitAndForwardDtn(store, sealed, envelope.expiresAtMillis, now, ttlMillis, maxHops)
    }

    /** Drains carried DTN bundles to the WAN gateway when internet or bridge connectivity returns. */
    suspend fun drainDtnToWan(submitter: suspend (DtnBundle) -> Boolean): Int =
        dtn?.drainToWan(nowMillis(), submitter) ?: 0

    private suspend fun admitAndForwardDtn(
        store: DtnStore,
        sealed: List<EncryptedMessage>,
        envelopeExpiry: Long,
        now: Long,
        ttlMillis: Long,
        maxHops: Int,
    ): MeshSendResult {
        val expiry = if (envelopeExpiry > 0L) envelopeExpiry else now + ttlMillis
        val bundles = sealed.map { msg ->
            val raw = msg.toByteArray()
            if (raw.size > MeshFrame.MAX_DTN_ENVELOPE || raw.size > DtnStore.MAX_BUNDLE_BYTES) {
                return MeshSendResult.TooLarge
            }
            DtnBundle(
                bundleId = ids.next(),
                recipientUser = Ulid.fromBytes(msg.recipient.toByteArray()),
                recipientDevice = msg.recipientDevice,
                expiresAtMillis = expiry,
                hopCount = 0,
                maxHops = maxHops,
                encryptedEnvelope = raw,
            )
        }
        val admitted = bundles.filter { store.admit(it, now) }
        if (admitted.isEmpty()) return MeshSendResult.NoReachablePeer
        val carriers = LinkedHashSet<MeshPeer>()
        for (bundle in admitted) {
            carriers.addAll(forwardBundleToPeers(store, bundle, excludeEndpoint = null))
        }
        return MeshSendResult.Carried(admitted.map { it.bundleId }, carriers.toList())
    }

    private suspend fun route(destinations: List<MeshPeer>, sealed: List<EncryptedMessage>, voiceNote: MeshBlob?): MeshSendResult {
        val byDevice = destinations.associateBy { it.user to it.device }
        val routes = sealed.mapNotNull { msg ->
            val user = Ulid.fromBytes(msg.recipient.toByteArray())
            byDevice[user to msg.recipientDevice]?.let { it to MeshFrame.encode(MeshFrame.Envelope(msg.toByteArray())) }
        }
        if (routes.isEmpty()) return MeshSendResult.NoReachablePeer
        if (routes.any { it.second.size > MeshTransport.MAX_PAYLOAD }) return MeshSendResult.TooLarge
        val delivered = routes.filter { (peer, frame) ->
            active(peer) && (voiceNote == null || sendBlob(peer, voiceNote)) &&
                active(peer) && transport.send(peer.endpointId, frame)
        }.map { it.first }
        return if (delivered.isEmpty()) MeshSendResult.NoReachablePeer else MeshSendResult.Queued(delivered)
    }

    private suspend fun active(peer: MeshPeer): Boolean = _peers.value[peer.endpointId] == peer && allowed(peer)

    private suspend fun sendBlob(peer: MeshPeer, blob: MeshBlob): Boolean {
        val transfer = ids.next()
        val chunks = blob.encrypted.toList().chunked(MeshFrame.CHUNK_DATA).ifEmpty { listOf(emptyList()) }
        return chunks.withIndex().all { (i, chunk) ->
            val frame = MeshFrame.BlobChunk(transfer, i, chunks.size, blob.mediaId, chunk.toByteArray())
            active(peer) && transport.send(peer.endpointId, MeshFrame.encode(frame))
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

    private suspend fun receive(endpointId: String, bytes: ByteArray, intendedPeer: String?) {
        val frame = MeshFrame.decode(bytes)
        if (frame != null && frame !is MeshFrame.Hello) {
            val peer = _peers.value[endpointId] ?: return
            if (!quota.admit(peer, bytes.size, monotonicMillis())) return
        }
        when (frame) {
            is MeshFrame.Hello -> onHello(endpointId, frame, intendedPeer)
            is MeshFrame.Envelope -> deliver(endpointId, frame)
            is MeshFrame.BlobChunk -> chunk(endpointId, frame)
            is MeshFrame.Dtn -> handleDtn(endpointId, frame.bundle)
            null -> SafeLogger.d(TAG) { "malformed mesh frame dropped" }
        }
    }

    private suspend fun onHello(endpointId: String, frame: MeshFrame.Hello, intendedPeer: String?) {
        val peer = MeshPeer(endpointId, frame.user, frame.device)
        if (_peers.value[endpointId]?.let { it != peer } == true) {
            forget(endpointId)
            return
        }
        if ((intendedPeer == null || peer.user.toString() == intendedPeer) && allowed(peer)) {
            _peers.update { it + (endpointId to peer) }
            flushDtnToPeer(peer)
        } else {
            forget(endpointId)
        }
    }

    private suspend fun flushDtnToPeer(peer: MeshPeer) {
        val store = dtn ?: return
        val pending = store.bundlesForPeer(peer.endpointId, nowMillis())
        for (bundle in pending) {
            if (!active(peer)) break
            val encoded = MeshFrame.encode(MeshFrame.Dtn(bundle))
            if (encoded.size <= MeshTransport.MAX_PAYLOAD && transport.send(peer.endpointId, encoded)) {
                store.markSentTo(bundle.bundleId, peer.endpointId)
            }
        }
    }

    private suspend fun handleDtn(endpointId: String, bundle: DtnBundle) {
        val peer = _peers.value[endpointId] ?: return
        if (!active(peer)) return
        val now = nowMillis()
        if (bundle.expiresAtMillis in 1L..now) return
        if (dtn?.isSeen(bundle.bundleId) == true) return
        val selfUser = credentials.userId()
        val selfDevice = credentials.deviceId()
        val forSelf = bundle.recipientUser == selfUser && (bundle.recipientDevice == 0 || bundle.recipientDevice == selfDevice)
        if (forSelf) {
            deliverDtnToSelf(bundle, now, selfUser, selfDevice)
        } else {
            carryDtnBundle(endpointId, bundle, now)
        }
    }

    private suspend fun deliverDtnToSelf(bundle: DtnBundle, now: Long, selfUser: Ulid, selfDevice: Int) {
        dtn?.markDeliveredLocally(bundle.bundleId)
        val message = try {
            EncryptedMessage.parseFrom(bundle.encryptedEnvelope)
        } catch (_: InvalidProtocolBufferException) {
            return
        }
        if (message.deliverAt > now || message.expiresAt in 1L..now) return
        val matchingDevice = message.recipientDevice == 0 || message.recipientDevice == selfDevice
        if (message.recipient != selfUser.toByteString() || !matchingDevice) return
        // Multi-hop carriers are untrusted relays; sender authenticity is verified cryptographically by
        // SyncEngine's Double Ratchet session or Sealed Sender certificate inside the envelope.
        engine.processNearby(message) { true }
    }

    private suspend fun carryDtnBundle(sourceEndpoint: String, bundle: DtnBundle, now: Long) {
        val store = dtn ?: return
        val next = bundle.nextHop() ?: run {
            store.markDeliveredLocally(bundle.bundleId)
            return
        }
        if (!store.admit(next, now)) return
        store.markSentTo(next.bundleId, sourceEndpoint)
        forwardBundleToPeers(store, next, excludeEndpoint = sourceEndpoint)
    }

    private suspend fun forwardBundleToPeers(
        store: DtnStore,
        bundle: DtnBundle,
        excludeEndpoint: String?,
    ): List<MeshPeer> {
        val encoded = MeshFrame.encode(MeshFrame.Dtn(bundle))
        if (encoded.size > MeshTransport.MAX_PAYLOAD) return emptyList()
        val sent = ArrayList<MeshPeer>()
        for (peer in _peers.value.values) {
            if (peer.endpointId == excludeEndpoint || !active(peer)) continue
            if (transport.send(peer.endpointId, encoded)) {
                store.markSentTo(bundle.bundleId, peer.endpointId)
                sent += peer
            }
        }
        return sent
    }

    private suspend fun deliver(endpointId: String, frame: MeshFrame.Envelope) {
        val peer = _peers.value[endpointId] ?: return
        if (!active(peer)) return
        val message = try {
            EncryptedMessage.parseFrom(frame.encryptedMessage)
        } catch (_: InvalidProtocolBufferException) {
            return
        }
        val now = nowMillis()
        if (message.deliverAt > now || message.expiresAt in 1L..now) return
        if (message.recipient != credentials.userId().toByteString() || message.recipientDevice != credentials.deviceId()) return
        val addressed = forPeer(message, peer) ?: return
        engine.processNearby(addressed) { opened ->
            opened.senderUser == peer.user.toString() && opened.senderDevice == peer.device && active(peer)
        }
    }

    // The production sealer omits sender fields. On an identified pairwise frame
    // use the confirmed endpoint only to select the session. A sealed frame
    // remains anonymous until the normal opener validates its certificate.
    private fun forPeer(message: EncryptedMessage, peer: MeshPeer): EncryptedMessage? {
        if (!message.senderUser.isEmpty || message.senderDevice != 0) {
            return message.takeIf { it.senderUser == peer.user.toByteString() && it.senderDevice == peer.device }
        }
        return when (message.type) {
            EncryptedMessage.Type.UNIDENTIFIED_SENDER -> message
            EncryptedMessage.Type.PREKEY, EncryptedMessage.Type.CIPHERTEXT ->
                message.toBuilder().setSenderUser(peer.user.toByteString()).setSenderDevice(peer.device).build()
            else -> null
        }
    }

    private suspend fun chunk(endpointId: String, frame: MeshFrame.BlobChunk) {
        val peer = _peers.value[endpointId] ?: return
        if (!active(peer) || frame.count > MAX_CHUNKS) return
        val now = monotonicMillis()
        val complete = synchronized(transfers) {
            transfers.entries.removeAll { now - it.value.started >= TRANSFER_TTL_MS }
            val key = endpointId to frame.transferId
            if (key !in transfers && transfers.values.count { it.owner == (peer.user to peer.device) } >= PER_PEER) return
            val transfer = transfers.getOrPut(key) { Transfer(frame.mediaId, frame.count, peer.user to peer.device, now) }
            val matches = transfer.count == frame.count && transfer.mediaId.contentEquals(frame.mediaId)
            if (!matches || frame.index in transfer.chunks) return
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

    private fun monotonicMillis() = System.nanoTime() / NANOS_PER_MILLI

    private class Transfer(val mediaId: ByteArray, val count: Int, val owner: Pair<Ulid, Int>, val started: Long) {
        val chunks = HashMap<Int, ByteArray>()
        var bytes = 0
    }

    companion object {
        /** Small voice notes only: ~60 s of 16 kbps Opus plus AEAD overhead. */
        const val MAX_BLOB_BYTES = 512 * 1024
        /** Default DTN bundle lifetime during multi-day RF/IP blackouts (24 hours). */
        const val DEFAULT_DTN_TTL_MS = 24L * 60L * 60L * 1_000L
        private const val MAX_CHUNKS = MAX_BLOB_BYTES / MeshFrame.CHUNK_DATA + 1
        private const val NANOS_PER_MILLI = 1_000_000L
        private const val TRANSFER_TTL_MS = 120_000L
        private const val PER_PEER = 2
        private const val MAX_TRANSFERS = 16
        private const val TAG = "MeshMessenger"
    }
}
