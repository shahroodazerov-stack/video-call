package com.aether.core.sync.fanout

import com.aether.core.network.codec.FrameCodecException
import com.aether.core.network.codec.ZstdDictionaryCompressor
import com.aether.core.proto.wire.EncryptedMessage
import com.aether.core.sync.inbound.InboundEnvelopeOpener
import com.aether.core.sync.inbound.Opened
import com.aether.core.sync.inbound.decodeOpened
import com.google.protobuf.InvalidProtocolBufferException
import java.io.IOException

/**
 * Inbound half of Phase 110. `SENDER_KEY_DISTRIBUTION` envelopes carry no `Content`: their SKDM is installed and the
 * envelope is reported consumed (acknowledged, never stored). `SENDER_KEY` envelopes are opened with the sender's
 * chain and decoded exactly like pairwise ones (bursts included). Every other type goes to [delegate].
 */
class SenderKeyEnvelopeOpener(
    private val delegate: InboundEnvelopeOpener,
    private val distributor: SenderKeyDistributor,
    private val compressor: ZstdDictionaryCompressor,
) : InboundEnvelopeOpener {
    override suspend fun open(envelope: EncryptedMessage): Opened = when (envelope.type) {
        EncryptedMessage.Type.SENDER_KEY_DISTRIBUTION ->
            when (distributor.install(envelope)) {
                SenderKeyDistributor.Installed.APPLIED -> Opened.Failed(envelope, REASON_APPLIED)
                SenderKeyDistributor.Installed.REFUSED -> Opened.Failed(envelope, REASON_REJECTED)
                SenderKeyDistributor.Installed.UNREADABLE ->
                    Opened.Failed(envelope, REASON_REJECTED, resend = true, author = distributor.senderOf(envelope))
            }
        EncryptedMessage.Type.SENDER_KEY -> when (val result = distributor.open(envelope)) {
            is SenderKeyDistributor.OpenResult.Rejected ->
                Opened.Failed(envelope, result.reason, resend = result.resend, author = distributor.senderOf(envelope))
            is SenderKeyDistributor.OpenResult.Opened -> try {
                decodeOpened(envelope, result.sender.name, result.sender.deviceId, compressor.decode(result.plaintext))
            } catch (_: FrameCodecException) {
                Opened.Failed(envelope, "CODEC")
            } catch (_: InvalidProtocolBufferException) {
                Opened.Failed(envelope, "CONTENT")
            } catch (_: IOException) {
                Opened.Failed(envelope, "BURST")
            }
        }
        else -> delegate.open(envelope)
    }

    companion object {
        const val REASON_APPLIED = "SKDM_APPLIED"
        const val REASON_REJECTED = "SKDM_REJECTED"
    }
}
