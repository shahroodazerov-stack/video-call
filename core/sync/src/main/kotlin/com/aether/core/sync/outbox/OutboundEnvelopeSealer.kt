package com.aether.core.sync.outbox

import com.aether.core.common.id.Ulid
import com.aether.core.crypto.identity.ProtocolAddress
import com.aether.core.crypto.session.CiphertextMessage
import com.aether.core.crypto.session.SessionManager
import com.aether.core.database.dao.DeviceDao
import com.aether.core.network.codec.ZstdDictionaryCompressor
import com.aether.core.network.relay.DeviceCredentials
import com.aether.core.proto.WireIds.toByteString
import com.aether.core.proto.wire.Content
import com.aether.core.proto.wire.EncryptedMessage
import com.aether.core.proto.wire.encryptedMessage
import com.aether.core.sync.sealed.SealedSenderEnvelopes
import com.aether.core.sync.transparency.KtHeadGossip
import com.google.protobuf.ByteString

/** One recipient device; [ALL_DEVICES] stands for "every device of [userId]" (device directory not known yet). */
data class DeviceAddress(val userId: String, val deviceId: Int) {
    companion object {
        const val ALL_DEVICES = 0
    }
}

sealed interface SealResult {
    /** Per-device envelopes, all carrying the same relay message id. */
    class Sealed(val envelopes: List<EncryptedMessage>) : SealResult

    /**
     * No ratchet session with these devices yet: their prekey bundles must be fetched first. A recipient whose devices
     * are not known locally yet is reported once with [DeviceAddress.ALL_DEVICES].
     */
    class MissingSessions(val devices: List<DeviceAddress>) : SealResult

    /** No recipient has an active device (unregistered account): permanent. */
    data object NoDevices : SealResult

    /**
     * A prerequisite is still in flight (e.g. a Sender Key distribution was not acknowledged by the relay): retry with
     * backoff. [code] is machine-readable and recorded as the row's last error.
     */
    class Deferred(val code: String) : SealResult
}

/** Adds `Content.sync_destination` to a single message's or every burst member's `Content`. */
object SyncDestination {
    fun add(content: ByteArray, peer: Ulid): ByteArray {
        // Protobuf merges concatenated encodings, so appending the field is the same as setting it on the message.
        val field = Content.newBuilder().setSyncDestination(peer.toByteString()).build().toByteArray()
        if (!EnvelopeBurst.isBurst(content)) return content + field
        return EnvelopeBurst.encode(EnvelopeBurst.decode(content).map { EnvelopeBurst.Item(it.id, it.content + field) })
    }
}

/** Turns a stored [OutboxPayload.Envelope] into wire envelopes at send time. */
fun interface OutboundEnvelopeSealer {
    suspend fun seal(payload: OutboxPayload.Envelope): SealResult
}

/**
 * Production sealer: compresses `Content` with the chat_v1 Zstd dictionary (before encryption, where it still
 * compresses), then encrypts it pairwise for every active device of every recipient plus the sender's other devices
 * ([OutboxPayload.Envelope.selfSync]). Group sends fan out pairwise too, stamped with the group id.
 *
 * With [sealedSender], envelopes to other accounts go out as `UNIDENTIFIED_SENDER` whenever this device holds a
 * valid sender certificate, so the relay never stores who wrote them; copies to the sender's own devices, and every
 * envelope while no certificate is available, stay identified.
 *
 * With [ktGossip], a single message (not a burst) to other accounts carries this device's trusted key-transparency
 * head in `Content.kt_head` whenever one of the recipients is due it.
 */
class SessionEnvelopeSealer(
    private val sessions: SessionManager,
    private val devices: DeviceDao,
    private val credentials: DeviceCredentials,
    private val compressor: ZstdDictionaryCompressor,
    private val sealedSender: SealedSenderEnvelopes? = null,
    private val ktGossip: KtHeadGossip? = null,
    /** Devices no session can be made with: they are left out as long as someone else gets the envelope. */
    private val unreachable: (DeviceAddress) -> Boolean = { false },
) : OutboundEnvelopeSealer {
    override suspend fun seal(payload: OutboxPayload.Envelope): SealResult {
        val self = credentials.userId().toString()
        val selfDevice = credentials.deviceId()
        val undiscovered = mutableListOf<DeviceAddress>()
        val wanted = buildList {
            payload.recipients.distinct().filter { it != self }.forEach { user ->
                val active = devices.activeDevices(user)
                if (active.isEmpty()) undiscovered += DeviceAddress(user, DeviceAddress.ALL_DEVICES)
                active.filter { payload.onlyDevice == 0 || it.deviceId == payload.onlyDevice }
                    .forEach { add(DeviceAddress(user, it.deviceId)) }
            }
            if (payload.selfSync) {
                devices.activeDevices(self).filter { it.deviceId != selfDevice }.forEach { add(DeviceAddress(self, it.deviceId)) }
            }
        }
        val (ready, unready) = wanted.partition { sessions.hasSession(ProtocolAddress(it.userId, it.deviceId)) }
        val absent = undiscovered + unready
        val othersReady = ready.any { it.userId != self } || payload.recipients.all { it == self }
        val missing = if (othersReady) absent.filterNot(unreachable) else absent.filterNot { it.userId == self && unreachable(it) }
        if (missing.isNotEmpty()) return SealResult.MissingSessions(missing)
        val targets = trusted(ready, self)
        if (targets.isEmpty()) return if (payload.recipients.isEmpty()) SealResult.Sealed(emptyList()) else SealResult.NoDevices

        val plaintext = compressor.encode(withGossip(payload.content, targets.map { it.userId }.filter { it != self }.distinct()))
        // The sender's own devices learn which 1:1 conversation this belongs to (see Content.sync_destination).
        val peer = payload.recipients.distinct().singleOrNull { it != self }?.takeIf { payload.groupId == null }
        val ownPlaintext = if (peer != null && targets.any { it.userId == self }) {
            compressor.encode(SyncDestination.add(payload.content, Ulid.parse(peer)))
        } else {
            plaintext
        }
        val certificate = if (targets.any { it.userId != self }) sealedSender?.certificate() else null
        val envelopes = targets.map { target ->
            val address = ProtocolAddress(target.userId, target.deviceId)
            val ciphertext = sessions.encrypt(address, if (target.userId == self) ownPlaintext else plaintext)
            val sealed = certificate?.takeIf { target.userId != self }?.let { sealedSender?.seal(address, it, ciphertext) }
            encryptedMessage {
                id = payload.envelopeId.toByteString()
                recipient = Ulid.parse(target.userId).toByteString()
                recipientDevice = target.deviceId
                type = when {
                    sealed != null -> EncryptedMessage.Type.UNIDENTIFIED_SENDER
                    ciphertext is CiphertextMessage.PreKey -> EncryptedMessage.Type.PREKEY
                    else -> EncryptedMessage.Type.CIPHERTEXT
                }
                this.ciphertext = ByteString.copyFrom(sealed ?: ciphertext.serialize())
                flags = payload.flags
                payload.groupId?.let { groupId = it.toByteString() }
                deliverAt = payload.deliverAtMillis
                expiresAt = payload.expiresAtMillis
            }
        }
        return SealResult.Sealed(envelopes)
    }

    /** Of several recipients, one whose new identity key awaits approval must not hold up the rest. */
    private suspend fun trusted(ready: List<DeviceAddress>, self: String): List<DeviceAddress> {
        if (ready.map { it.userId }.filter { it != self }.distinct().size < 2) return ready
        val trusted = ready.filter { sessions.isTrusted(ProtocolAddress(it.userId, it.deviceId)) }
        return if (trusted.any { it.userId != self }) trusted else ready
    }

    private suspend fun withGossip(content: ByteArray, peers: List<String>): ByteArray {
        if (ktGossip == null || peers.isEmpty() || EnvelopeBurst.isBurst(content)) return content
        val head = ktGossip.headFor(peers) ?: return content
        // Protobuf merges concatenated encodings, so appending the field is the same as setting it on the message.
        val field = Content.newBuilder().setKtHead(ByteString.copyFrom(head)).build().toByteArray()
        return content + field
    }
}
