package com.aether.core.common.navigation

import java.security.SecureRandom
import java.util.Base64

/**
 * A call link: whoever holds it can join the call. [token] names the room at the gateway. [key] protects the media and
 * is known to the holders of the link only: it travels in the fragment of the URL, which is never sent to a server.
 */
data class CallLink(val token: String, val key: String) {
    init {
        require(TOKEN.matches(token) && KEY.matches(key)) { "malformed call link" }
    }

    fun keyBytes(): ByteArray = Base64.getUrlDecoder().decode(key)

    /** `<token>#<key>`, the part after `/call/`. */
    fun encoded(): String = "$token#$key"

    override fun toString(): String = "CallLink([REDACTED])"

    companion object {
        private const val KEY_BYTES = 32
        private val TOKEN = Regex("[A-Za-z0-9_-]{16,64}")
        private val KEY = Regex("[A-Za-z0-9_-]{43}")

        fun newKey(): String = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(KEY_BYTES).also(SecureRandom()::nextBytes))

        fun parse(encoded: String): CallLink? = of(encoded.substringBefore('#'), encoded.substringAfter('#', ""))

        fun of(token: String, key: String): CallLink? = if (TOKEN.matches(token) && KEY.matches(key)) CallLink(token, key) else null
    }
}
