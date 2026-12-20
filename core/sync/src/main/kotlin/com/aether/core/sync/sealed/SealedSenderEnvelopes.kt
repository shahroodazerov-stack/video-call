package com.aether.core.sync.sealed

import com.aether.core.common.time.Clock
import com.aether.core.crypto.identity.IdentityStore
import com.aether.core.crypto.identity.ProtocolAddress
import com.aether.core.crypto.sealed.SealedDecryption
import com.aether.core.crypto.sealed.SealedSender
import com.aether.core.crypto.sealed.SealedSessionCipher
import com.aether.core.crypto.sealed.SenderCertificate
import com.aether.core.crypto.session.CiphertextMessage
import com.aether.core.crypto.session.SessionManager

/**
 * Sealed sender for pairwise envelopes (`EncryptedMessage.UNIDENTIFIED_SENDER`): the ratchet message and this
 * device's [SenderCertificate] are sealed to the recipient's identity, so the relay stores and forwards the envelope
 * without a sender and only the recipient learns, after decrypting, who wrote it.
 */
class SealedSenderEnvelopes(
    private val certificates: SenderCertificates,
    private val identity: IdentityStore,
    private val sessions: SessionManager,
    private val clock: Clock,
) {
    /** The certificate to seal with, or null to send identified (sealed sender unavailable right now). */
    suspend fun certificate(): SenderCertificate? = certificates.current()

    /** Seals the ratchet message [inner] for [destination]; null when the recipient's identity is not known. */
    suspend fun seal(destination: ProtocolAddress, certificate: SenderCertificate, inner: CiphertextMessage): ByteArray? {
        val recipient = sessions.remoteIdentity(destination) ?: return null
        return SealedSender.seal(identity.getIdentityKeyPair(), recipient, certificate, inner.serialize())
    }

    /**
     * Opens a sealed envelope the relay accepted at [acceptedAtMillis] (the certificate must have been valid then, so a
     * long-offline device still reads its mailbox; null means now). Null when no trust root is pinned and none can be
     * fetched.
     * @throws com.aether.core.crypto.CryptoException when the envelope, certificate chain or inner message is invalid.
     */
    suspend fun open(envelope: ByteArray, acceptedAtMillis: Long?): SealedDecryption? {
        val root = certificates.trustRoot() ?: return null
        return SealedSessionCipher(identity, sessions, root, clock).decrypt(envelope, acceptedAtMillis ?: clock.nowMillis())
    }
}
