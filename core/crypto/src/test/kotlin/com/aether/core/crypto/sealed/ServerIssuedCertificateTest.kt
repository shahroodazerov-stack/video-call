package com.aether.core.crypto.sealed

import com.aether.core.common.hexToBytes
import com.aether.core.crypto.InvalidSignatureException
import com.aether.core.crypto.identity.IdentityKey
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * A certificate issued by the Rust gateway (`backend-rs/crates/auth/src/sealed.rs`, `print_fixture`: root seed
 * `[7; 32]`, server seed `[8; 32]`, key id 1, identity from seed `[4; 32]`, agreement key `[5; 32]`) must parse and
 * validate here byte for byte: both sides sign the same canonical encoding.
 */
class ServerIssuedCertificateTest {
    private val root = "ea4a6c63e29c520abef5507b132ec5f9954776aebebe7b92421eea691446d22c".hexToBytes()
    private val identity = "ca93ac1705187071d67b83c7ff0efe8108e8ec4530575d7726879333dbdabe7c".hexToBytes()
    private val issued = (
        "000000f60000001b4165746865725f53656e64657243657274696669636174655f76310000001a303141525a334e44454b545356" +
            "345252464651363947354641560000000201ca93ac1705187071d67b83c7ff0efe8108e8ec4530575d7726879333dbdabe7c05050505" +
            "05050505050505050505050505050505050505050505050505050505000001ba60d3380000000068000000011398f62c6d1a457c51ba" +
            "6a4b5f3dbd2f69fca93216218dc8997e416bd17d93ca00000040469867063a25d57652915b7d2ec8b53507680ce629362c79bc5aa288" +
            "52eff194d16e35cb928f621e4a19a1452e295654712acf9c17d9e2576d1973d4b6a40b08000000405d513fa2bb5c3dcda1364950f971" +
            "9704b35681cc87668655ead878abca76d5be96ea8b6fbed4affa560cec179a53b526732ca77a8a2d2469762c1d43281bad0d"
        ).hexToBytes()

    @Test
    fun `a gateway-issued certificate parses and chains to the trust root`() {
        val cert = SenderCertificate.deserialize(issued)
        assertEquals("01ARZ3NDEKTSV4RRFFQ69G5FAV", cert.senderAccountId)
        assertEquals(2, cert.senderDeviceId)
        assertEquals(IdentityKey(identity, ByteArray(32) { 5 }), cert.senderIdentity)
        assertEquals(1_900_000_000_000, cert.expiresAtMillis)
        assertEquals(1, cert.server.keyId)
        cert.validate(root, 1_899_999_999_999)
        assertArrayEquals(issued, cert.serialize(), "re-encoding is canonical")
    }

    @Test
    fun `expiry, another root and tampering are rejected`() {
        val cert = SenderCertificate.deserialize(issued)
        assertThrows<InvalidSignatureException> { cert.validate(root, 1_900_000_000_001) }
        assertThrows<InvalidSignatureException> { cert.validate(ByteArray(32) { 1 }.also { it[0] = 0x3b }, 0) }
        val tampered = issued.copyOf().also { it[60] = (it[60].toInt() xor 1).toByte() }
        assertThrows<InvalidSignatureException> { SenderCertificate.deserialize(tampered).validate(root, 0) }
    }
}
