package com.aether.core.sync.account

import java.io.IOException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class WebAuthnJsonTest {
    @Test
    fun `creation options describe a discoverable user-verified passkey`() {
        val options = PasskeyCreationOptions(byteArrayOf(-1, -2, -3), "aether.test", "01USER", byteArrayOf(1, 2, 3, 4))
        val parsed = Json.parseToJsonElement(WebAuthnJson.creationOptions(options, displayName = "Ada")).jsonObject
        assertEquals("__79", parsed.getValue("challenge").jsonPrimitive.content)
        val rp = parsed.getValue("rp").jsonObject
        assertEquals("aether.test", rp.getValue("id").jsonPrimitive.content)
        assertEquals("پیام‌رسان", rp.getValue("name").jsonPrimitive.content)
        val user = parsed.getValue("user").jsonObject
        assertEquals("AQIDBA", user.getValue("id").jsonPrimitive.content)
        assertEquals("01USER", user.getValue("name").jsonPrimitive.content)
        assertEquals("Ada", user.getValue("displayName").jsonPrimitive.content)
        val algs = parsed.getValue("pubKeyCredParams").jsonArray.map {
            it.jsonObject.getValue("type").jsonPrimitive.content to it.jsonObject.getValue("alg").jsonPrimitive.int
        }
        assertEquals(listOf("public-key" to -7, "public-key" to -8), algs)
        assertEquals(120_000L, parsed.getValue("timeout").jsonPrimitive.long)
        assertEquals("none", parsed.getValue("attestation").jsonPrimitive.content)
        val selection = parsed.getValue("authenticatorSelection").jsonObject
        assertEquals("required", selection.getValue("residentKey").jsonPrimitive.content)
        assertEquals("required", selection.getValue("userVerification").jsonPrimitive.content)
    }

    @Test
    fun `registration responses decode into an attestation`() {
        val json = """{"id":"x","rawId":"AQI","type":"public-key","response":{"clientDataJSON":"AwQ","attestationObject":"BQY="}}"""
        val attestation = WebAuthnJson.attestation(json)
        assertArrayEquals(byteArrayOf(1, 2), attestation.credentialId)
        assertArrayEquals(byteArrayOf(3, 4), attestation.clientDataJson)
        assertArrayEquals(byteArrayOf(5, 6), attestation.attestationObject)
    }

    @Test
    fun `authentication responses decode into an assertion`() {
        val json = """{"rawId":"AQ","response":{"clientDataJSON":"Ag","authenticatorData":"Aw","signature":"BA","userHandle":"BQ"}}"""
        val assertion = WebAuthnJson.assertion(json)
        assertArrayEquals(byteArrayOf(1), assertion.credentialId)
        assertArrayEquals(byteArrayOf(2), assertion.clientDataJson)
        assertArrayEquals(byteArrayOf(3), assertion.authenticatorData)
        assertArrayEquals(byteArrayOf(4), assertion.signature)
    }

    @Test
    fun `malformed responses and base64 surface as IOException`() {
        assertEquals("malformed passkey response", assertThrows<IOException> { WebAuthnJson.attestation("{}") }.message)
        assertEquals("malformed passkey response", assertThrows<IOException> { WebAuthnJson.assertion("not json") }.message)
        assertEquals("malformed base64url field", assertThrows<IOException> { WebAuthnJson.decode("!!") }.message)
        val badId = """{"rawId":"*","response":{"clientDataJSON":"A","attestationObject":"A"}}"""
        assertThrows<IOException> { WebAuthnJson.attestation(badId) }
    }
}
