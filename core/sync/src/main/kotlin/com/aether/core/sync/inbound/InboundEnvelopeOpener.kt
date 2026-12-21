package com.aether.core.sync.inbound

import com.aether.core.crypto.CryptoException
import com.aether.core.crypto.InvalidMessageException
import com.aether.core.crypto.InvalidPreKeyException
import com.aether.core.crypto.KeyStoreFailureException
import com.aether.core.crypto.NoSessionException
import com.aether.core.crypto.SealedMessageException
import com.aether.core.crypto.identity.ProtocolAddress
import com.aether.core.crypto.session.SessionManager
import com.aether.core.network.codec.FrameCodecException
import com.aether.core.network.codec.ZstdDictionaryCompressor
import com.aether.core.proto.WireIds.toByteString
import com.aether.core.proto.WireIds.toUlidOrNull
import com.aether.core.proto.wire.Content
import com.aether.core.proto.wire.EncryptedMessage
import com.aether.core.sync.outbox.EnvelopeBurst
import com.aether.core.sync.sealed.SealedSenderEnvelopes
import com.aether.core.sync.transparency.KtHeadGossip
import com.google.protobuf.InvalidProtocolBufferException
import java.io.IOException

/** A received envelope after decryption. */
sealed interface Opened {
    val envelope: EncryptedMessage

    class Decrypted(
        override val envelope: EncryptedMessage,
        val senderUser: String,
        val senderDevice: Int,
        val content: Content,
    ) : Opened

    /** Several messages sealed together ([com.aether.core.sync.outbox.EnvelopeBurst]); each item has its own id. */
    class Burst(override val envelope: EncryptedMessage, val items: List<Decrypted>) : Opened

    /**
     * Could not be opened; [reason] is a machine-readable code (never content). The envelope is still acknowledged.
     * With [resend] the keys it needed are missing or out of step here, so sending it again under fresh ones helps;
     * [author] is who to ask, where the envelope or its certificate names one.
     */
    class Failed(
        override val envelope: EncryptedMessage,
        val reason: String,
        val resend: Boolean = false,
        val author: ProtocolAddress? = null,
    ) : Opened
}

/** Whether this failure means the session with the author is broken, rather than the message being bad or a repeat. */
internal fun CryptoException.isBrokenSession(): Boolean =
    this is NoSessionException || this is InvalidMessageException || this is InvalidPreKeyException

/** The key store is locked or restarting: nothing is wrong with the message, so it must not be given up on. */
internal fun CryptoException.isTemporary(): Boolean =
    this is KeyStoreFailureException && reason == KeyStoreFailureException.Reason.UNAVAILABLE

fun interface InboundEnvelopeOpener {
    suspend fun open(envelope: EncryptedMessage): Opened
}

/**
 * Production opener for pairwise envelopes (`PREKEY` / `CIPHERTEXT`, as produced by `SessionEnvelopeSealer`):
 * ratchet-decrypts, then inflates the chat_v1-dictionary frame and parses `Content`. `UNIDENTIFIED_SENDER`
 * envelopes carry no sender: [sealedSender] unseals them, validating the sender certificate against the pinned trust
 * root at the relay's acceptance time, and the certified account and device become the sender. A key-transparency head
 * the sender gossiped (`Content.kt_head`) is handed to [ktGossip].
 */
class SessionEnvelopeOpener(
    private val sessions: SessionManager,
    private val compressor: ZstdDictionaryCompressor,
    private val sealedSender: SealedSenderEnvelopes? = null,
    private val ktGossip: KtHeadGossip? = null,
) : InboundEnvelopeOpener {
    override suspend fun open(envelope: EncryptedMessage): Opened = openPairwise(envelope).also { opened ->
        if (ktGossip != null && opened is Opened.Decrypted && !opened.content.ktHead.isEmpty) {
            ktGossip.received(opened.senderUser, opened.content.ktHead.toByteArray())
        }
    }

    private suspend fun openPairwise(envelope: EncryptedMessage): Opened {
        if (envelope.type == EncryptedMessage.Type.UNIDENTIFIED_SENDER && sealedSender != null) return openSealed(envelope, sealedSender)
        val sender = try {
            envelope.senderUser.toUlidOrNull()
        } catch (_: IllegalArgumentException) {
            null
        } ?: return Opened.Failed(envelope, "NO_SENDER")
        if (envelope.type != EncryptedMessage.Type.PREKEY && envelope.type != EncryptedMessage.Type.CIPHERTEXT) {
            return Opened.Failed(envelope, "UNSUPPORTED_TYPE_${envelope.type.number}")
        }
        if (envelope.senderDevice !in 1..ProtocolAddress.MAX_DEVICE_ID) return Opened.Failed(envelope, "BAD_DEVICE")
        val author = ProtocolAddress(sender.toString(), envelope.senderDevice)
        return try {
            val plaintext = sessions.decrypt(author, envelope.ciphertext.toByteArray())
            decodeOpened(envelope, sender.toString(), envelope.senderDevice, compressor.decode(plaintext))
        } catch (e: CryptoException) {
            if (e.isTemporary()) throw e
            Opened.Failed(envelope, "DECRYPT_${e.javaClass.simpleName}", resend = e.isBrokenSession(), author = author)
        } catch (_: FrameCodecException) {
            Opened.Failed(envelope, "CODEC")
        } catch (_: InvalidProtocolBufferException) {
            Opened.Failed(envelope, "CONTENT")
        } catch (_: IOException) {
            Opened.Failed(envelope, "BURST")
        }
    }

    private suspend fun openSealed(envelope: EncryptedMessage, sealed: SealedSenderEnvelopes): Opened = try {
        val opened = sealed.open(envelope.ciphertext.toByteArray(), envelope.serverTs.takeIf { it > 0 })
        if (opened == null) {
            Opened.Failed(envelope, "NO_TRUST_ROOT")
        } else {
            decodeOpened(envelope, opened.sender.name, opened.sender.deviceId, compressor.decode(opened.plaintext))
        }
    } catch (e: SealedMessageException) {
        if (e.cause.isTemporary()) throw e
        val author = ProtocolAddress(e.senderAccountId, e.senderDeviceId)
        Opened.Failed(envelope, "DECRYPT_${e.cause.javaClass.simpleName}", resend = e.cause.isBrokenSession(), author = author)
    } catch (e: CryptoException) {
        if (e.isTemporary()) throw e
        Opened.Failed(envelope, "UNSEAL_${e.javaClass.simpleName}")
    } catch (_: FrameCodecException) {
        Opened.Failed(envelope, "CODEC")
    } catch (_: InvalidProtocolBufferException) {
        Opened.Failed(envelope, "CONTENT")
    } catch (_: IOException) {
        Opened.Failed(envelope, "BURST")
    }
}

/**
 * Turns the decompressed plaintext of one envelope into [Opened]: a single `Content`, or the items of an
 * [EnvelopeBurst] (each re-stamped with its own id). Shared by the pairwise and the Sender-Key openers.
 * Throws [InvalidProtocolBufferException] / [IOException] for malformed plaintext.
 */
internal fun decodeOpened(envelope: EncryptedMessage, sender: String, senderDevice: Int, decoded: ByteArray): Opened =
    if (EnvelopeBurst.isBurst(decoded)) {
        val items = EnvelopeBurst.decode(decoded).map { item ->
            val single = envelope.toBuilder().setId(item.id.toByteString()).build()
            Opened.Decrypted(single, sender, senderDevice, Content.parseFrom(item.content))
        }
        Opened.Burst(envelope, items)
    } else {
        Opened.Decrypted(envelope, sender, senderDevice, Content.parseFrom(decoded))
    }
