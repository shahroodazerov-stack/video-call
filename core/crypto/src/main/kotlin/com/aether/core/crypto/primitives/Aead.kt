package com.aether.core.crypto.primitives

import com.aether.core.crypto.InvalidKeyException
import com.aether.core.crypto.InvalidMessageException
import java.security.GeneralSecurityException
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.bouncycastle.crypto.InvalidCipherTextException
import org.bouncycastle.crypto.modes.ChaCha20Poly1305
import org.bouncycastle.crypto.params.AEADParameters
import org.bouncycastle.crypto.params.KeyParameter

/** Common AEAD surface (key 32 bytes, nonce 12 bytes, tag 16 bytes appended to the ciphertext). */
interface Aead {
    val nonceBytes: Int get() = NONCE_BYTES

    fun encrypt(key: ByteArray, nonce: ByteArray, plaintext: ByteArray, aad: ByteArray = EMPTY): ByteArray

    /** @throws InvalidMessageException if authentication fails. */
    fun decrypt(key: ByteArray, nonce: ByteArray, ciphertext: ByteArray, aad: ByteArray = EMPTY): ByteArray

    /** Encrypts with a fresh random nonce; output is `nonce || ciphertext || tag`. */
    fun seal(key: ByteArray, plaintext: ByteArray, aad: ByteArray = EMPTY, random: SecureRandom = CryptoRandom.secure): ByteArray {
        val nonce = CryptoRandom.bytes(nonceBytes, random)
        return nonce + encrypt(key, nonce, plaintext, aad)
    }

    /** Inverse of [seal]. */
    fun open(key: ByteArray, sealed: ByteArray, aad: ByteArray = EMPTY): ByteArray {
        if (sealed.size < nonceBytes + TAG_BYTES) throw InvalidMessageException("sealed box too short")
        return decrypt(key, sealed.copyOfRange(0, nonceBytes), sealed.copyOfRange(nonceBytes, sealed.size), aad)
    }

    companion object {
        const val KEY_BYTES = 32
        const val NONCE_BYTES = 12
        const val TAG_BYTES = 16
        val EMPTY = ByteArray(0)
    }
}

/** AES-256-GCM via the platform JCA provider (hardware-accelerated on ARMv8). */
object AesGcm : Aead {
    private const val TRANSFORMATION = "AES/GCM/NoPadding"

    override fun encrypt(key: ByteArray, nonce: ByteArray, plaintext: ByteArray, aad: ByteArray): ByteArray {
        checkParams(key, nonce)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(Aead.TAG_BYTES * 8, nonce))
        cipher.updateAAD(aad)
        return cipher.doFinal(plaintext)
    }

    override fun decrypt(key: ByteArray, nonce: ByteArray, ciphertext: ByteArray, aad: ByteArray): ByteArray {
        checkParams(key, nonce)
        if (ciphertext.size < Aead.TAG_BYTES) throw InvalidMessageException("ciphertext too short")
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(Aead.TAG_BYTES * 8, nonce))
            cipher.updateAAD(aad)
            cipher.doFinal(ciphertext)
        } catch (e: GeneralSecurityException) {
            throw InvalidMessageException("AES-GCM authentication failed", e)
        }
    }

    private fun checkParams(key: ByteArray, nonce: ByteArray) {
        if (key.size != Aead.KEY_BYTES) throw InvalidKeyException("AES-256 key must be 32 bytes")
        if (nonce.size != Aead.NONCE_BYTES) throw InvalidKeyException("GCM nonce must be 12 bytes")
    }
}

/** ChaCha20-Poly1305 (RFC 8439) — used where AES hardware acceleration is absent (low-end devices). */
object ChaChaPoly : Aead {
    override fun encrypt(key: ByteArray, nonce: ByteArray, plaintext: ByteArray, aad: ByteArray): ByteArray =
        process(true, key, nonce, plaintext, aad)

    override fun decrypt(key: ByteArray, nonce: ByteArray, ciphertext: ByteArray, aad: ByteArray): ByteArray {
        if (ciphertext.size < Aead.TAG_BYTES) throw InvalidMessageException("ciphertext too short")
        return try {
            process(false, key, nonce, ciphertext, aad)
        } catch (e: InvalidCipherTextException) {
            throw InvalidMessageException("ChaCha20-Poly1305 authentication failed", e)
        }
    }

    private fun process(encrypt: Boolean, key: ByteArray, nonce: ByteArray, input: ByteArray, aad: ByteArray): ByteArray {
        if (key.size != Aead.KEY_BYTES) throw InvalidKeyException("ChaCha20 key must be 32 bytes")
        if (nonce.size != Aead.NONCE_BYTES) throw InvalidKeyException("ChaCha20-Poly1305 nonce must be 12 bytes")
        val cipher = ChaCha20Poly1305()
        cipher.init(encrypt, AEADParameters(KeyParameter(key), Aead.TAG_BYTES * 8, nonce, aad))
        val out = ByteArray(cipher.getOutputSize(input.size))
        val n = cipher.processBytes(input, 0, input.size, out, 0)
        val total = n + cipher.doFinal(out, n)
        return if (total == out.size) out else out.copyOf(total)
    }
}

/**
 * AES-256-CTR keystream XOR (no authentication: callers MAC the output). Used for the compact ratchet header, where
 * the 16-byte initial counter block is the body's AES-GCM tag (a synthetic IV), so no nonce travels on the wire.
 */
object AesCtr {
    const val IV_BYTES = 16

    fun xor(key: ByteArray, iv: ByteArray, input: ByteArray): ByteArray {
        if (key.size != Aead.KEY_BYTES) throw InvalidKeyException("AES-256 key must be 32 bytes")
        if (iv.size != IV_BYTES) throw InvalidKeyException("CTR initial counter block must be 16 bytes")
        val cipher = Cipher.getInstance("AES/CTR/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        return cipher.doFinal(input)
    }
}
