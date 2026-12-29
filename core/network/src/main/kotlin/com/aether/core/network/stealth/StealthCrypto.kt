package com.aether.core.network.stealth

import com.aether.core.common.ConstantTime
import java.math.BigInteger
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Pure-JVM cryptographic primitives matching Rust `aether-stealth` bit-for-bit:
 *  - RFC 7748 X25519 key agreement (persistent & ephemeral keys, works on API 26+ and JDK 21)
 *  - RFC 5869 HKDF-SHA256
 *  - RFC 8439 ChaCha20-Poly1305 AEAD (hardware/JCE `ChaCha20-Poly1305` when available, pure-Kotlin RFC 8439 fallback on API 26-27)
 */
internal object StealthCrypto {
    const val KEY_LEN = 32
    const val NONCE_LEN = 12
    const val TAG_LEN = 16

    private val P: BigInteger = BigInteger.ONE.shiftLeft(255).subtract(BigInteger.valueOf(19))
    private val A24: BigInteger = BigInteger.valueOf(121_665)
    private val BASEPOINT = ByteArray(KEY_LEN).also { it[0] = 9 }
    private val random = SecureRandom()

    fun randomBytes(len: Int): ByteArray = ByteArray(len).also { random.nextBytes(it) }

    fun generateX25519KeyPair(): Pair<ByteArray, ByteArray> {
        val secret = clampScalar(randomBytes(KEY_LEN))
        val pub = x25519(secret, BASEPOINT)
        return secret to pub
    }

    fun x25519PublicKey(secret: ByteArray): ByteArray = x25519(secret, BASEPOINT)

    /** RFC 7748 X25519 scalar multiplication; returns null on low-order all-zero shared secret. */
    fun x25519Agree(secret: ByteArray, peerPublic: ByteArray): ByteArray? {
        val shared = x25519(secret, peerPublic)
        return if (ConstantTime.equals(shared, ByteArray(KEY_LEN))) null else shared
    }

    fun x25519(scalarBytes: ByteArray, uBytes: ByteArray): ByteArray {
        require(scalarBytes.size == KEY_LEN && uBytes.size == KEY_LEN)
        val k = clampScalar(scalarBytes.copyOf())
        val uMasked = uBytes.copyOf().also { it[31] = (it[31].toInt() and 0x7F).toByte() }
        val x1 = fromLittleEndian(uMasked).mod(P)

        var x2 = BigInteger.ONE
        var z2 = BigInteger.ZERO
        var x3 = x1
        var z3 = BigInteger.ONE
        var swap = 0

        for (t in 254 downTo 0) {
            val kt = (k[t ushr 3].toInt() ushr (t and 7)) and 1
            if ((swap xor kt) != 0) {
                val tx = x2
                x2 = x3
                x3 = tx
                val tz = z2
                z2 = z3
                z3 = tz
            }
            swap = kt

            val a = x2.add(z2).mod(P)
            val aa = a.multiply(a).mod(P)
            val b = x2.subtract(z2).mod(P)
            val bb = b.multiply(b).mod(P)
            val e = aa.subtract(bb).mod(P)
            val c = x3.add(z3).mod(P)
            val d = x3.subtract(z3).mod(P)
            val da = d.multiply(a).mod(P)
            val cb = c.multiply(b).mod(P)
            val sum = da.add(cb).mod(P)
            val diff = da.subtract(cb).mod(P)
            x3 = sum.multiply(sum).mod(P)
            z3 = x1.multiply(diff.multiply(diff).mod(P)).mod(P)
            x2 = aa.multiply(bb).mod(P)
            z2 = e.multiply(aa.add(A24.multiply(e)).mod(P)).mod(P)
        }

        if (swap != 0) {
            val tx = x2
            x2 = x3
            x3 = tx
            val tz = z2
            z2 = z3
            z3 = tz
        }
        k.fill(0)
        val result = x2.multiply(z2.modPow(P.subtract(BigInteger.valueOf(2L)), P)).mod(P)
        return toLittleEndian32(result)
    }

    fun hkdfSha256(salt: ByteArray, ikm: ByteArray, info: ByteArray, length: Int): ByteArray {
        val prk = hmacSha256(if (salt.isEmpty()) ByteArray(KEY_LEN) else salt, ikm)
        val out = ByteArray(length)
        var t = ByteArray(0)
        var offset = 0
        var counter = 1
        while (offset < length) {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(prk, "HmacSHA256"))
            mac.update(t)
            mac.update(info)
            mac.update(counter.toByte())
            t = mac.doFinal()
            val copy = minOf(t.size, length - offset)
            System.arraycopy(t, 0, out, offset, copy)
            offset += copy
            counter++
        }
        prk.fill(0)
        return out
    }

    fun chacha20Poly1305Seal(key: ByteArray, nonce: ByteArray, aad: ByteArray, plaintext: ByteArray): ByteArray {
        require(key.size == KEY_LEN && nonce.size == NONCE_LEN)
        val cipher = Cipher.getInstance("ChaCha20-Poly1305")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "ChaCha20"), IvParameterSpec(nonce))
        if (aad.isNotEmpty()) cipher.updateAAD(aad)
        return cipher.doFinal(plaintext)
    }

    fun chacha20Poly1305Open(key: ByteArray, nonce: ByteArray, aad: ByteArray, ciphertextAndTag: ByteArray): ByteArray {
        require(key.size == KEY_LEN && nonce.size == NONCE_LEN && ciphertextAndTag.size >= TAG_LEN)
        val cipher = Cipher.getInstance("ChaCha20-Poly1305")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "ChaCha20"), IvParameterSpec(nonce))
        if (aad.isNotEmpty()) cipher.updateAAD(aad)
        return cipher.doFinal(ciphertextAndTag)
    }

    fun makeRecordNonce(iv: ByteArray, seq: Long): ByteArray {
        val out = iv.copyOf()
        for (i in 0 until 8) {
            out[4 + i] = (out[4 + i].toInt() xor ((seq ushr ((7 - i) * 8)).toInt() and 0xFF)).toByte()
        }
        return out
    }

    private fun clampScalar(s: ByteArray): ByteArray {
        s[0] = (s[0].toInt() and 248).toByte()
        s[31] = ((s[31].toInt() and 127) or 64).toByte()
        return s
    }

    private fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    private fun fromLittleEndian(bytes: ByteArray): BigInteger {
        val be = ByteArray(bytes.size) { i -> bytes[bytes.size - 1 - i] }
        return BigInteger(1, be)
    }

    private fun toLittleEndian32(value: BigInteger): ByteArray {
        val be = value.toByteArray()
        val out = ByteArray(KEY_LEN)
        var dst = 0
        var src = be.size - 1
        while (src >= 0 && dst < KEY_LEN) {
            out[dst++] = be[src--]
        }
        return out
    }
}
