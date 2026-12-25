package com.aether.core.sync.fanout

import com.aether.core.common.id.Ulid
import com.aether.core.network.codec.ZstdDictionaryCompressor
import com.aether.core.network.relay.DeviceCredentials
import com.aether.core.proto.WireIds
import com.aether.core.proto.WireIds.toByteString
import com.aether.core.proto.wire.EncryptedMessage
import com.aether.core.proto.wire.encryptedMessage
import com.aether.core.sync.outbox.DeviceAddress
import com.aether.core.sync.outbox.OutboundEnvelopeSealer
import com.aether.core.sync.outbox.OutboxPayload
import com.aether.core.sync.outbox.SealResult
import com.google.protobuf.ByteString

/**
 * Routes outbox payloads (Phase 110): a payload with a Sender-Key distribution becomes **one** `SENDER_KEY` envelope
 * whose `fanout_recipients` lists every receiving account (our own, when we have other devices); the relay copies it
 * to each of their devices without stamping our identity on group copies (`SENDER_HIDDEN`). Everything else
 * goes to the pairwise [pairwise] sealer.
 */
class SenderKeyFanOutSealer(
    private val pairwise: OutboundEnvelopeSealer,
    private val distributor: SenderKeyDistributor,
    private val credentials: DeviceCredentials,
    private val compressor: ZstdDictionaryCompressor,
    /** Devices no session can be made with: the other members do not wait for them. */
    private val unreachable: (DeviceAddress) -> Boolean = { false },
) : OutboundEnvelopeSealer {
    override suspend fun seal(payload: OutboxPayload.Envelope): SealResult {
        val distribution = payload.senderKeyDistribution ?: return pairwise.seal(payload)
        val self = credentials.userId().toString()
        val users = payload.recipients.distinct().filter { it != self }
        val targets = distributor.targets(if (payload.selfSync) users + self else users)
        val missing = if (targets.ready.isEmpty()) targets.missing else targets.missing.filterNot(unreachable)
        if (missing.isNotEmpty()) return SealResult.MissingSessions(missing)
        if (targets.ready.isEmpty()) return if (users.isEmpty()) SealResult.Sealed(emptyList()) else SealResult.NoDevices
        val plaintext = compressor.encode(payload.content)
        val ciphertext = distributor.sealOnce(distribution, targets.ready, plaintext) ?: return SealResult.Deferred(SKDM_PENDING)
        val epoch = distributor.epoch(distribution).toInt()
        val ids = targets.users.mapNotNull { Ulid.parseOrNull(it) }
        // The relay copies one envelope to at most MAX_FANOUT accounts; larger audiences (broadcast channels) get the
        // same ciphertext and message id in several envelopes.
        val envelopes = ids.chunked(MAX_FANOUT).map { chunk ->
            encryptedMessage {
                id = payload.envelopeId.toByteString()
                recipient = distribution.toByteString()
                type = EncryptedMessage.Type.SENDER_KEY
                this.ciphertext = ByteString.copyFrom(ciphertext)
                // Group copies carry no sender: members attribute it by Sender-Key chain id and signature. Stories keep
                // it (a story audience has no member list for receivers to fall back on).
                flags = if (payload.groupId != null) payload.flags or EncryptedMessage.Flag.SENDER_HIDDEN_VALUE else payload.flags
                groupId = (payload.groupId ?: distribution).toByteString()
                groupEpoch = epoch
                deliverAt = payload.deliverAtMillis
                fanoutRecipients = WireIds.packIds(chunk)
                expiresAt = payload.expiresAtMillis
            }
        }
        return SealResult.Sealed(envelopes)
    }

    companion object {
        /** Outbox error code while Sender Key distributions are still unacknowledged. */
        const val SKDM_PENDING = "SKDM_PENDING"

        /** Accounts per `fanout_recipients` list (the relay's limit). */
        const val MAX_FANOUT = 1_024
    }
}
