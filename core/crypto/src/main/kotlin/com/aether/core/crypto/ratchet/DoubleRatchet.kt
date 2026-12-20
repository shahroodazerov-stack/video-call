package com.aether.core.crypto.ratchet

import com.aether.core.common.ConstantTime
import com.aether.core.crypto.DuplicateMessageException
import com.aether.core.crypto.InvalidMessageException
import com.aether.core.crypto.NoSessionException
import com.aether.core.crypto.primitives.AesCtr
import com.aether.core.crypto.primitives.AesGcm
import com.aether.core.crypto.primitives.CryptoRandom
import com.aether.core.crypto.primitives.Hkdf
import com.aether.core.crypto.primitives.HmacSha256
import com.aether.core.crypto.primitives.X25519
import com.aether.core.crypto.primitives.X25519KeyPair
import com.aether.core.crypto.primitives.wipeAll
import com.aether.core.crypto.util.ByteReader
import com.aether.core.crypto.util.ByteWriter
import java.security.SecureRandom

/** Plain ratchet header: DH ratchet public key, previous chain length, message number. */
internal class RatchetHeader(val dh: ByteArray, val pn: Int, val n: Int) {
    fun serialize(): ByteArray = ByteWriter(HEADER_BYTES).raw(dh).int(pn).int(n).toByteArray()

    companion object {
        const val HEADER_BYTES = X25519.KEY_BYTES + 8

        fun parse(bytes: ByteArray): RatchetHeader = ByteReader(bytes).run {
            RatchetHeader(raw(X25519.KEY_BYTES), int(), int()).also {
                expectEnd()
                if (it.pn < 0 || it.n < 0) throw InvalidMessageException("negative counter")
            }
        }
    }
}

/**
 * Compact header encoding for the v2 wire format: `dh(32) || uvarint(pn) || uvarint(n)` (34 bytes while both
 * counters are below 128). Varints are canonical (shortest form) and capped at five bytes / [Int.MAX_VALUE].
 */
internal object CompactHeader {
    private const val MAX_VARINT_BYTES = 5
    const val MIN_BYTES = X25519.KEY_BYTES + 2
    const val MAX_BYTES = X25519.KEY_BYTES + 2 * MAX_VARINT_BYTES
    private const val LOW_BITS = 0x7f
    private const val MORE = 0x80
    private const val SHIFT = 7

    fun serialize(header: RatchetHeader): ByteArray {
        val out = java.io.ByteArrayOutputStream(MAX_BYTES)
        out.write(header.dh)
        varint(out, header.pn)
        varint(out, header.n)
        return out.toByteArray()
    }

    /** Parses a header at the start of [bytes]; returns it with its encoded length, or null if malformed. */
    fun parsePrefix(bytes: ByteArray): Pair<RatchetHeader, Int>? {
        if (bytes.size < MIN_BYTES) return null
        val pn = readVarint(bytes, X25519.KEY_BYTES) ?: return null
        val n = readVarint(bytes, pn.second) ?: return null
        return RatchetHeader(bytes.copyOfRange(0, X25519.KEY_BYTES), pn.first, n.first) to n.second
    }

    private fun varint(out: java.io.ByteArrayOutputStream, value: Int) {
        var v = value
        while (v >= MORE) {
            out.write((v and LOW_BITS) or MORE)
            v = v ushr SHIFT
        }
        out.write(v)
    }

    /** Value and the offset after it; null when truncated, too long, non-canonical or above [Int.MAX_VALUE]. */
    private fun readVarint(bytes: ByteArray, start: Int): Pair<Int, Int>? {
        var value = 0L
        var i = start
        while (i < bytes.size && i - start < MAX_VARINT_BYTES) {
            val b = bytes[i].toInt() and 0xff
            value = value or ((b and LOW_BITS).toLong() shl (SHIFT * (i - start)))
            i++
            if (b and MORE == 0) {
                val canonical = b != 0 || i - start == 1
                return if (canonical && value <= Int.MAX_VALUE) value.toInt() to i else null
            }
        }
        return null
    }
}

/** Result of a ratchet operation: the successor state (persist it atomically) and the output. */
class RatchetResult(val state: RatchetState, val output: ByteArray) {
    override fun toString(): String = "RatchetResult($state, output=${output.size}B)"
}

/**
 * Phase 045 — Signal Double Ratchet, both the plain and the header-encryption variant.
 *
 * KDF_RK = HKDF-SHA256(salt = RK, ikm = DH output) → RK' || CK [|| NHK]
 * KDF_CK = (HMAC(CK, 0x02), HMAC(CK, 0x01)) → (CK', MK)
 * ENCRYPT(MK) = AES-256-GCM with key/nonce from HKDF(MK); AD = session AD || wire prefix || header bytes.
 *
 * Wire formats:
 * - v1 plain (`0x31 0x00`): `version || mode || header(40) || ciphertext||tag`; AD = session AD || prefix || header.
 * - v2 header-encrypted (`0x32`, every header-encryption session sends this): `version || hct || htag(8) ||
 *   ciphertext||tag`, 59 bytes of overhead instead of 86. The body is sealed first with AD = session AD || version ||
 *   compact header ([CompactHeader]); its 16-byte GCM tag (unique per message key) is the synthetic IV of
 *   `hct = AES-256-CTR(HKDF(HK).enc, tag) ⊕ header`, and `htag = HMAC-SHA256(HKDF(HK).mac, version || tag || hct)`
 *   truncated to 8 bytes picks the header key and authenticates the header before any ratchet step. Forging a header
 *   needs the header key; flipping body or header bits breaks the MAC or the body tag.
 * - v1 header-encrypted (`0x31 0x01`, accepted on receive only): header sealed with AES-256-GCM under HK with a random
 *   nonce (68 bytes).
 *
 * Out-of-order delivery is supported through a skipped-message-key cache bounded to [MAX_SKIP] keys per
 * gap and [MAX_SKIPPED_TOTAL] keys overall (oldest evicted first).
 */
class DoubleRatchet(private val random: SecureRandom = CryptoRandom.secure) {

    fun initAlice(sharedSecret: ByteArray, bobRatchetKey: ByteArray): RatchetState {
        val dhs = X25519.generateKeyPair(random)
        val (rk, cks) = kdfRk(sharedSecret, X25519.agree(dhs.privateKey, bobRatchetKey), withHeaderKey = false)
        return RatchetState(false, dhs, bobRatchetKey.copyOf(), rk, cks, null, 0, 0, 0, null, null, null, null)
    }

    fun initBob(sharedSecret: ByteArray, bobRatchetKeyPair: X25519KeyPair): RatchetState = RatchetState(
        false, X25519KeyPair(bobRatchetKeyPair.privateKey.copyOf(), bobRatchetKeyPair.publicKey.copyOf()),
        null, sharedSecret.copyOf(), null, null, 0, 0, 0, null, null, null, null,
    )

    fun initAliceHE(sharedSecret: ByteArray, bobRatchetKey: ByteArray, sharedHka: ByteArray, sharedNhkb: ByteArray): RatchetState {
        val dhs = X25519.generateKeyPair(random)
        val parts = kdfRk(sharedSecret, X25519.agree(dhs.privateKey, bobRatchetKey), withHeaderKey = true)
        return RatchetState(
            true, dhs, bobRatchetKey.copyOf(), parts[0], parts[1], null, 0, 0, 0,
            hks = sharedHka.copyOf(), hkr = null, nhks = parts[2], nhkr = sharedNhkb.copyOf(),
        )
    }

    fun initBobHE(sharedSecret: ByteArray, bobRatchetKeyPair: X25519KeyPair, sharedHka: ByteArray, sharedNhkb: ByteArray): RatchetState =
        RatchetState(
            true, X25519KeyPair(bobRatchetKeyPair.privateKey.copyOf(), bobRatchetKeyPair.publicKey.copyOf()),
            null, sharedSecret.copyOf(), null, null, 0, 0, 0,
            hks = null, hkr = null, nhks = sharedNhkb.copyOf(), nhkr = sharedHka.copyOf(),
        )

    /** Encrypts [plaintext]; the input state is left untouched. */
    fun encrypt(state: RatchetState, plaintext: ByteArray, associatedData: ByteArray): RatchetResult {
        val s = state.copy()
        val cks = s.cks ?: throw NoSessionException("sending chain not initialised (await first reply)")
        val (nextCk, mk) = kdfCk(cks)
        wipeAll(cks)
        s.cks = nextCk
        val header = RatchetHeader(s.dhs.publicKey, s.pn, s.ns)
        s.ns += 1
        val output = if (s.headerEncryption) {
            encryptCompact(checkNotNull(s.hks) { "header key missing" }, header, mk, plaintext, associatedData)
        } else {
            val prefix = byteArrayOf(VERSION, MODE_PLAIN)
            val headerBytes = header.serialize()
            prefix + headerBytes + messageEncrypt(mk, plaintext, associatedData + prefix + headerBytes)
        }
        wipeAll(mk)
        return RatchetResult(s, output)
    }

    /**
     * Writes the v1 header-encrypted format that rc1 clients sent, so compatibility tests can prove such messages
     * (still queued in mailboxes or outboxes after an upgrade) keep decrypting. Not used for sending.
     */
    internal fun encryptV1HeaderEncrypted(state: RatchetState, plaintext: ByteArray, associatedData: ByteArray): RatchetResult {
        check(state.headerEncryption) { "v1 header encryption needs a header-encryption session" }
        val s = state.copy()
        val cks = s.cks ?: throw NoSessionException("sending chain not initialised (await first reply)")
        val (nextCk, mk) = kdfCk(cks)
        wipeAll(cks)
        s.cks = nextCk
        val header = RatchetHeader(s.dhs.publicKey, s.pn, s.ns)
        s.ns += 1
        val prefix = byteArrayOf(VERSION, MODE_HE)
        val headerBytes = AesGcm.seal(checkNotNull(s.hks) { "header key missing" }, header.serialize(), HEADER_AD, random)
        val body = messageEncrypt(mk, plaintext, associatedData + prefix + headerBytes)
        wipeAll(mk)
        return RatchetResult(s, prefix + headerBytes + body)
    }

    private fun encryptCompact(hk: ByteArray, header: RatchetHeader, mk: ByteArray, plaintext: ByteArray, ad: ByteArray): ByteArray {
        val headerPlain = CompactHeader.serialize(header)
        val body = messageEncrypt(mk, plaintext, ad + COMPACT_PREFIX + headerPlain)
        val tag = body.copyOfRange(body.size - AES_TAG, body.size)
        val (encKey, macKey) = headerKeys(hk)
        return try {
            val hct = AesCtr.xor(encKey, tag, headerPlain)
            val htag = HmacSha256.mac(macKey, COMPACT_PREFIX, tag, hct).copyOf(HEADER_MAC_BYTES)
            COMPACT_PREFIX + hct + htag + body
        } finally {
            wipeAll(encKey, macKey)
        }
    }

    /**
     * Decrypts [message]. On any failure an exception is thrown and the caller keeps its old state.
     * @throws InvalidMessageException on authentication failure / malformed input / too many skipped keys.
     * @throws DuplicateMessageException if the message key was already used.
     */
    fun decrypt(state: RatchetState, message: ByteArray, associatedData: ByteArray): RatchetResult {
        if (message.isEmpty()) throw InvalidMessageException("empty ratchet message")
        val s = state.copy()
        val plaintext = when (message[0]) {
            VERSION_COMPACT -> {
                if (!state.headerEncryption) throw InvalidMessageException("ratchet mode mismatch")
                if (message.size < COMPACT_MIN_BYTES) throw InvalidMessageException("ratchet message too short")
                decryptHe(s) { hk -> openCompact(hk, message, associatedData) }
            }
            VERSION -> decryptV1(s, message, associatedData)
            else -> throw InvalidMessageException("unknown ratchet message version")
        }
        return RatchetResult(s, plaintext)
    }

    private fun decryptV1(s: RatchetState, message: ByteArray, associatedData: ByteArray): ByteArray {
        val he = when (message.getOrNull(1)) {
            MODE_PLAIN -> false
            MODE_HE -> true
            else -> throw InvalidMessageException("unknown ratchet mode")
        }
        if (he != s.headerEncryption) throw InvalidMessageException("ratchet mode mismatch")
        val headerLen = if (he) ENCRYPTED_HEADER_BYTES else RatchetHeader.HEADER_BYTES
        if (message.size < 2 + headerLen + AES_TAG) throw InvalidMessageException("ratchet message too short")
        val headerBytes = message.copyOfRange(2, 2 + headerLen)
        val body = message.copyOfRange(2 + headerLen, message.size)
        val ad = associatedData + message.copyOfRange(0, 2) + headerBytes
        return if (he) {
            decryptHe(s) { hk -> hdecrypt(hk, headerBytes)?.let { Opened(it, body, ad) } }
        } else {
            decryptPlain(s, headerBytes, body, ad)
        }
    }

    private fun decryptPlain(s: RatchetState, headerBytes: ByteArray, body: ByteArray, ad: ByteArray): ByteArray {
        val header = RatchetHeader.parse(headerBytes)
        s.skipped.remove(SkippedKey.key(header.dh, header.n))?.let { return consume(it.messageKey, body, ad) }
        val dhr = s.dhr
        if (dhr == null || !ConstantTime.equals(header.dh, dhr)) {
            skipMessageKeys(s, header.pn)
            dhRatchet(s, header)
        } else if (header.n < s.nr) {
            throw DuplicateMessageException(header.n)
        }
        skipMessageKeys(s, header.n)
        return consume(nextReceivingKey(s), body, ad)
    }

    /** A header opened under one header key, with the body and the AD the body was sealed with. */
    private class Opened(val header: RatchetHeader, val body: ByteArray, val ad: ByteArray)

    private fun decryptHe(s: RatchetState, open: (ByteArray) -> Opened?): ByteArray {
        val chainIds = s.skipped.values.map { it.chainId }.distinctBy { it.contentHashCode() }
        for (hk in chainIds) {
            val opened = open(hk) ?: continue
            s.skipped.remove(SkippedKey.key(hk, opened.header.n))?.let { return consume(it.messageKey, opened.body, opened.ad) }
        }
        val current = s.hkr?.let(open)
        val opened: Opened
        if (current != null) {
            opened = current
            if (opened.header.n < s.nr) throw DuplicateMessageException(opened.header.n)
        } else {
            opened = s.nhkr?.let(open) ?: throw InvalidMessageException("header authentication failed")
            skipMessageKeys(s, opened.header.pn)
            dhRatchet(s, opened.header)
        }
        skipMessageKeys(s, opened.header.n)
        return consume(nextReceivingKey(s), opened.body, opened.ad)
    }

    /** Opens a v2 header under [hk]: decrypts the longest possible header window, parses it, then checks the MAC. */
    private fun openCompact(hk: ByteArray, message: ByteArray, associatedData: ByteArray): Opened? {
        val tag = message.copyOfRange(message.size - AES_TAG, message.size)
        val window = minOf(CompactHeader.MAX_BYTES, message.size - 1 - HEADER_MAC_BYTES - AES_TAG)
        val (encKey, macKey) = headerKeys(hk)
        try {
            val plain = AesCtr.xor(encKey, tag, message.copyOfRange(1, 1 + window))
            val (header, length) = CompactHeader.parsePrefix(plain) ?: return null
            val hct = message.copyOfRange(1, 1 + length)
            val htag = message.copyOfRange(1 + length, 1 + length + HEADER_MAC_BYTES)
            if (!HmacSha256.verify(macKey, htag, COMPACT_PREFIX, tag, hct)) return null
            val body = message.copyOfRange(1 + length + HEADER_MAC_BYTES, message.size)
            return Opened(header, body, associatedData + COMPACT_PREFIX + plain.copyOfRange(0, length))
        } finally {
            wipeAll(encKey, macKey)
        }
    }

    private fun headerKeys(hk: ByteArray): Pair<ByteArray, ByteArray> =
        HmacSha256.mac(hk, HEADER_ENC_LABEL) to HmacSha256.mac(hk, HEADER_MAC_LABEL)

    private fun nextReceivingKey(s: RatchetState): ByteArray {
        val ckr = s.ckr ?: throw InvalidMessageException("receiving chain not initialised")
        val (next, mk) = kdfCk(ckr)
        wipeAll(ckr)
        s.ckr = next
        s.nr += 1
        return mk
    }

    private fun consume(mk: ByteArray, body: ByteArray, ad: ByteArray): ByteArray = try {
        messageDecrypt(mk, body, ad)
    } finally {
        wipeAll(mk)
    }

    private fun skipMessageKeys(s: RatchetState, until: Int) {
        if (until - s.nr > MAX_SKIP) throw InvalidMessageException("too many skipped messages")
        val ckr = s.ckr ?: return
        val chainId = (if (s.headerEncryption) s.hkr else s.dhr) ?: return
        var ck = ckr
        while (s.nr < until) {
            val (next, mk) = kdfCk(ck)
            wipeAll(ck)
            ck = next
            val entry = SkippedKey(chainId.copyOf(), s.nr, mk)
            s.skipped[entry.mapKey] = entry
            s.nr += 1
        }
        s.ckr = ck
        while (s.skipped.size > MAX_SKIPPED_TOTAL) {
            val oldest = s.skipped.keys.first()
            s.skipped.remove(oldest)?.let { wipeAll(it.messageKey) }
        }
    }

    private fun dhRatchet(s: RatchetState, header: RatchetHeader) {
        s.pn = s.ns
        s.ns = 0
        s.nr = 0
        s.dhr = header.dh.copyOf()
        if (s.headerEncryption) {
            s.hks = s.nhks
            s.hkr = s.nhkr
        }
        val recv = kdfRk(s.rk, X25519.agree(s.dhs.privateKey, header.dh), s.headerEncryption)
        wipeAll(s.rk, s.ckr)
        s.rk = recv[0]
        s.ckr = recv[1]
        if (s.headerEncryption) s.nhkr = recv[2]
        s.dhs.destroy()
        s.dhs = X25519.generateKeyPair(random)
        val send = kdfRk(s.rk, X25519.agree(s.dhs.privateKey, header.dh), s.headerEncryption)
        wipeAll(s.rk, s.cks)
        s.rk = send[0]
        s.cks = send[1]
        if (s.headerEncryption) s.nhks = send[2]
    }

    private fun kdfRk(rk: ByteArray, dhOut: ByteArray, withHeaderKey: Boolean): List<ByteArray> {
        val parts = if (withHeaderKey) {
            Hkdf.deriveSplit(dhOut, rk, INFO_ROOT, 32, 32, 32)
        } else {
            Hkdf.deriveSplit(dhOut, rk, INFO_ROOT, 32, 32)
        }
        wipeAll(dhOut)
        return parts
    }

    private fun kdfCk(ck: ByteArray): Pair<ByteArray, ByteArray> = HmacSha256.mac(ck, CK_CONST) to HmacSha256.mac(ck, MK_CONST)

    private fun messageEncrypt(mk: ByteArray, plaintext: ByteArray, ad: ByteArray): ByteArray {
        val (key, nonce) = Hkdf.deriveSplit(mk, null, INFO_MESSAGE, 32, 12)
        return AesGcm.encrypt(key, nonce, plaintext, ad).also { wipeAll(key) }
    }

    private fun messageDecrypt(mk: ByteArray, ciphertext: ByteArray, ad: ByteArray): ByteArray {
        val (key, nonce) = Hkdf.deriveSplit(mk, null, INFO_MESSAGE, 32, 12)
        return try {
            AesGcm.decrypt(key, nonce, ciphertext, ad)
        } finally {
            wipeAll(key)
        }
    }

    private fun hdecrypt(hk: ByteArray, encHeader: ByteArray): RatchetHeader? = try {
        RatchetHeader.parse(AesGcm.open(hk, encHeader, HEADER_AD))
    } catch (expected: InvalidMessageException) {
        null
    }

    companion object {
        const val MAX_SKIP = 2000
        const val MAX_SKIPPED_TOTAL = 2000
        const val VERSION: Byte = 0x31
        const val VERSION_COMPACT: Byte = 0x32
        const val MODE_PLAIN: Byte = 0
        const val MODE_HE: Byte = 1
        const val ENCRYPTED_HEADER_BYTES = 12 + RatchetHeader.HEADER_BYTES + 16
        private const val AES_TAG = 16
        const val HEADER_MAC_BYTES = 8

        /** Fixed v2 overhead with both counters below 128: version, 34-byte header, header MAC, body tag. */
        const val COMPACT_OVERHEAD_BYTES = 1 + CompactHeader.MIN_BYTES + HEADER_MAC_BYTES + AES_TAG
        private const val COMPACT_MIN_BYTES = COMPACT_OVERHEAD_BYTES
        private val COMPACT_PREFIX = byteArrayOf(VERSION_COMPACT)
        private val HEADER_ENC_LABEL = "Aether_Ratchet_HeaderV2_Enc".toByteArray()
        private val HEADER_MAC_LABEL = "Aether_Ratchet_HeaderV2_Mac".toByteArray()
        private const val INFO_ROOT = "Aether_Ratchet_RootChain"
        private const val INFO_MESSAGE = "Aether_Ratchet_MessageKeys"
        private val HEADER_AD = "Aether_Ratchet_Header".toByteArray()
        private val MK_CONST = byteArrayOf(0x01)
        private val CK_CONST = byteArrayOf(0x02)
    }
}
