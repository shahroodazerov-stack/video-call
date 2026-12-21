package com.aether.core.crypto.sealed

import com.aether.core.common.ConstantTime
import com.aether.core.common.time.Clock
import com.aether.core.crypto.CryptoException
import com.aether.core.crypto.InvalidMessageException
import com.aether.core.crypto.MalformedDataException
import com.aether.core.crypto.SealedMessageException
import com.aether.core.crypto.identity.IdentityKey
import com.aether.core.crypto.identity.IdentityKeyPair
import com.aether.core.crypto.identity.IdentityStore
import com.aether.core.crypto.identity.ProtocolAddress
import com.aether.core.crypto.primitives.AesGcm
import com.aether.core.crypto.primitives.CryptoRandom
import com.aether.core.crypto.primitives.Hkdf
import com.aether.core.crypto.primitives.X25519
import com.aether.core.crypto.primitives.wipeAll
import com.aether.core.crypto.session.CiphertextMessage
import com.aether.core.crypto.session.SessionManager
import com.aether.core.crypto.util.ByteReader
import com.aether.core.crypto.util.ByteWriter
import java.security.SecureRandom

/** The decrypted inner layer of a sealed-sender envelope. */
class UnsealedContent(val certificate: SenderCertificate, val innerMessage: ByteArray)

/**
 * Phase 052 — Sealed Sender v1 construction (Signal `UnidentifiedDelivery`):
 *
 *  1. Ephemeral layer: e ← X25519; salt₁ = PREFIX || IK_R || E; (CK, K₁) = HKDF(salt₁, DH(e, IK_R)).
 *     The sender's identity key is sealed with K₁.
 *  2. Static layer: salt₂ = CK || sealedStatic; K₂ = HKDF(salt₂, DH(IK_S, IK_R)). The content
 *     (sender certificate + inner ratchet message) is sealed with K₂ — proving the sender holds IK_S.
 *
 * The relay sees only the recipient; the sender identity and certificate are inside the ciphertext.
 */
object SealedSender {
    const val VERSION: Byte = 0x11
    private val PREFIX = "Aether_UnidentifiedDelivery".toByteArray()

    fun seal(
        sender: IdentityKeyPair,
        recipient: IdentityKey,
        certificate: SenderCertificate,
        innerMessage: ByteArray,
        random: SecureRandom = CryptoRandom.secure,
    ): ByteArray {
        val eph = X25519.generateKeyPair(random)
        val (chainKey, ephKey) = ephemeralKeys(X25519.agree(eph.privateKey, recipient.agreementKey), recipient, eph.publicKey)
        eph.destroy()
        val sealedStatic = AesGcm.seal(ephKey, sender.publicKey.serialize(), byteArrayOf(VERSION), random)
        val staticKey = staticKey(sender.agree(recipient.agreementKey), chainKey, sealedStatic)
        val content = ByteWriter().bytes(certificate.serialize()).bytes(innerMessage).toByteArray()
        val sealedContent = AesGcm.seal(staticKey, content, byteArrayOf(VERSION), random)
        wipeAll(chainKey, ephKey, staticKey)
        return ByteWriter().byte(VERSION.toInt()).raw(eph.publicKey).bytes(sealedStatic).raw(sealedContent).toByteArray()
    }

    /**
     * Opens an envelope addressed to [local] and validates the embedded certificate chain.
     * @throws InvalidMessageException on any failure, including a certificate whose identity does not
     * match the key that actually performed the static DH (sender spoofing).
     */
    fun unseal(local: IdentityKeyPair, envelope: ByteArray, trustRoot: ByteArray, nowMillis: Long): UnsealedContent {
        try {
            val r = ByteReader(envelope)
            if (r.byte() != VERSION.toInt()) throw InvalidMessageException("sealed sender version")
            val ephPub = r.raw(X25519.KEY_BYTES)
            val sealedStatic = r.bytes(MAX_STATIC)
            val sealedContent = r.rest()
            val (chainKey, ephKey) = ephemeralKeys(local.agree(ephPub), local.publicKey, ephPub)
            val senderIdentity = IdentityKey.deserialize(AesGcm.open(ephKey, sealedStatic, byteArrayOf(VERSION)))
            val staticKey = staticKey(local.agree(senderIdentity.agreementKey), chainKey, sealedStatic)
            val content = try {
                AesGcm.open(staticKey, sealedContent, byteArrayOf(VERSION))
            } finally {
                wipeAll(chainKey, ephKey, staticKey)
            }
            val cr = ByteReader(content)
            val certificate = SenderCertificate.deserialize(cr.bytes())
            val inner = cr.bytes()
            cr.expectEnd()
            certificate.validate(trustRoot, nowMillis)
            if (!ConstantTime.equals(certificate.senderIdentity.serialize(), senderIdentity.serialize())) {
                throw InvalidMessageException("sender certificate does not match sealing identity")
            }
            return UnsealedContent(certificate, inner)
        } catch (e: MalformedDataException) {
            throw InvalidMessageException("malformed sealed sender envelope", e)
        } catch (e: com.aether.core.crypto.InvalidSignatureException) {
            throw InvalidMessageException("invalid sender certificate", e)
        } catch (e: com.aether.core.crypto.InvalidKeyException) {
            throw InvalidMessageException("invalid key in sealed sender envelope", e)
        }
    }

    private fun ephemeralKeys(dh: ByteArray, recipient: IdentityKey, ephPub: ByteArray): Pair<ByteArray, ByteArray> {
        val parts = Hkdf.deriveSplit(dh, PREFIX + recipient.agreementKey + ephPub, "Aether_SealedSender_Ephemeral", 32, 32)
        wipeAll(dh)
        return parts[0] to parts[1]
    }

    private fun staticKey(dh: ByteArray, chainKey: ByteArray, sealedStatic: ByteArray): ByteArray =
        Hkdf.derive(dh, chainKey + sealedStatic, "Aether_SealedSender_Static", 32).also { wipeAll(dh) }

    private const val MAX_STATIC = 256
}

/** Result of decrypting a sealed message: who sent it (only now known) and the plaintext. */
class SealedDecryption(val sender: ProtocolAddress, val senderIdentity: IdentityKey, val plaintext: ByteArray)

/** Sealed sender on top of [SessionManager]: seal(session-encrypt(plaintext)). */
class SealedSessionCipher(
    private val identityStore: IdentityStore,
    private val sessions: SessionManager,
    private val trustRoot: ByteArray,
    private val clock: Clock,
) {
    suspend fun encrypt(destination: ProtocolAddress, senderCertificate: SenderCertificate, plaintext: ByteArray): ByteArray {
        val recipientIdentity = sessions.remoteIdentity(destination) ?: throw com.aether.core.crypto.NoSessionException("no session")
        val inner = sessions.encrypt(destination, plaintext).serialize()
        return SealedSender.seal(identityStore.getIdentityKeyPair(), recipientIdentity, senderCertificate, inner)
    }

    /**
     * Opens [envelope]. The sender certificate must be valid at [atMillis]: pass the relay's acceptance time of a
     * queued envelope so a device that was offline longer than a certificate lives still reads its mailbox.
     */
    suspend fun decrypt(envelope: ByteArray, atMillis: Long = clock.nowMillis()): SealedDecryption {
        val unsealed = SealedSender.unseal(identityStore.getIdentityKeyPair(), envelope, trustRoot, atMillis)
        val cert = unsealed.certificate
        val sender = ProtocolAddress(cert.senderAccountId, cert.senderDeviceId)
        val message = CiphertextMessage.deserialize(unsealed.innerMessage)
        // The inner session must belong to the certified identity: PreKey messages carry it explicitly,
        // established sessions were bound to it at creation.
        val claimed = (message as? CiphertextMessage.PreKey)?.header?.identityKey ?: sessions.remoteIdentity(sender)
        if (claimed != null && claimed != cert.senderIdentity) throw InvalidMessageException("inner session identity mismatch")
        val plaintext = try {
            sessions.decrypt(sender, message)
        } catch (e: CryptoException) {
            throw SealedMessageException(sender.name, sender.deviceId, e)
        }
        return SealedDecryption(sender, cert.senderIdentity, plaintext)
    }
}
