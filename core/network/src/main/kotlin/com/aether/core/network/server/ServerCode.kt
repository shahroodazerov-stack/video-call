package com.aether.core.network.server

import java.util.Base64

/**
 * The connection code of a self-hosted gateway, `aether-server:v1/<pin>[.<key>]/<host:port>[,<host:port>…]`, as its
 * operator dashboard shows it (`backend-rs/crates/server/src/connect.rs`).
 *
 * @property pin base64url SHA-256 of the gateway certificate's public key: the only key the app will accept.
 * @property hosts addresses of the one gateway, tried in turn.
 * @property key what a private gateway wants on every request; without it, it answers like any web server.
 */
data class ServerCode(val pin: String, val hosts: List<String>, val port: Int, val key: String? = null) {
    /** The gateway's Tor address, when its operator turned Tor on: reachable only through a Tor client. */
    val onionHost: String? get() = hosts.firstOrNull(::isOnion)

    /** The addresses a plain connection can use. An onion name must never reach a resolver: it would name the server. */
    val directHosts: List<String> get() = hosts.filterNot(::isOnion)

    private fun isOnion(host: String) = host.trimEnd('.').endsWith(".onion", ignoreCase = true)

    val encoded: String
        get() = PREFIX + pin + key?.let { ".$it" }.orEmpty() + "/" + hosts.joinToString(",") { authority(it) }

    override fun toString(): String = "ServerCode(hosts=$hosts, port=$port, key=${if (key == null) "none" else "[REDACTED]"})"

    private fun authority(host: String) = if (':' in host) "[$host]:$port" else "$host:$port"

    companion object {
        private const val PREFIX = "aether-server:v1/"
        private const val PIN_BYTES = 32
        private const val MAX_HOSTS = 8
        private const val MAX_LENGTH = 1_024
        private const val MAX_PORT = 65_535
        private val KEY = Regex("""[A-Za-z0-9_\-]{16,64}""")
        private val HOST = Regex("""[A-Za-z0-9.\-]{1,253}|\[[0-9A-Fa-f:.]{2,45}]""")

        /** `null` for anything that is not a well-formed code. Surrounding and pasted-in white space is ignored. */
        fun parse(text: String): ServerCode? {
            val compact = text.filterNot { it.isWhitespace() || it.category == CharCategory.FORMAT }
            if (compact.length > MAX_LENGTH || !compact.startsWith(PREFIX)) return null
            val secrets = compact.removePrefix(PREFIX).substringBefore('/')
            val pin = secrets.substringBefore('.')
            val key = if ('.' in secrets) secrets.substringAfter('.') else null
            val digest = runCatching { Base64.getUrlDecoder().decode(pin) }.getOrNull()
            if (digest?.size != PIN_BYTES || key?.let(KEY::matches) == false) return null
            val authorities = compact.removePrefix("$PREFIX$secrets/").split(',')
            if (authorities.size > MAX_HOSTS) return null
            val parsed = authorities.map { authority ->
                val host = authority.substringBeforeLast(':', "")
                val port = authority.substringAfterLast(':').toIntOrNull()
                if (!HOST.matches(host) || port == null || port !in 1..MAX_PORT) return null
                host.removeSurrounding("[", "]") to port
            }
            // One certificate, one listener: every address shares the port.
            val port = parsed.map { it.second }.distinct().singleOrNull() ?: return null
            return ServerCode(pin, parsed.map { it.first }.distinct(), port, key)
        }
    }
}
