package com.aether.core.network.stealth

import com.aether.core.common.log.SafeLogger
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.UnknownHostException
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * Zero-leak DNS-over-HTTPS (RFC 8484) resolver using pinned IP bootstrap servers.
 *
 * When Stealth Mode is active:
 *  1. Literal IPv4/IPv6 addresses return directly with zero network queries.
 *  2. Hostnames (such as CDN front domains) are resolved strictly over HTTPS to pinned bootstrap
 *     IPs (e.g. `1.1.1.1`, `9.9.9.9`) using RFC 8484 `application/dns-message` — never touching
 *     system cleartext UDP/53 DNS that Iranian ISPs log or poison.
 *  3. Responses are cached in memory for their bounded TTL (60 s .. 15 min) so scarce 320 b/s
 *     links avoid repeat DNS lookups.
 */
class PinnedDohResolver(
    private val bootstrapEndpoints: List<DohEndpoint> = DEFAULT_ENDPOINTS,
    private val httpClient: OkHttpClient = defaultBootstrapClient(),
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val fallbackSystemDns: Boolean = false,
) : Dns {
    data class DohEndpoint(val host: String, val pinnedIp: String, val path: String = "/dns-query")

    private data class CacheEntry(val addresses: List<InetAddress>, val expiresAtMillis: Long)

    private val cache = ConcurrentHashMap<String, CacheEntry>()

    override fun lookup(hostname: String): List<InetAddress> {
        val clean = hostname.trim().trimEnd('.')
        if (clean.isEmpty()) throw UnknownHostException("empty host")
        if (isIpLiteral(clean)) return listOf(InetAddress.getByName(clean))

        val now = nowMillis()
        cache[clean]?.takeIf { it.expiresAtMillis > now }?.let { return it.addresses }

        val query = buildDnsQuery(clean, TYPE_A)
        var lastError: IOException? = null
        for (endpoint in bootstrapEndpoints) {
            try {
                val (ips, ttlSec) = queryEndpoint(endpoint, query)
                if (ips.isNotEmpty()) {
                    val ttlMs = ttlSec.coerceIn(MIN_TTL_S, MAX_TTL_S) * MILLIS_PER_SECOND
                    cache[clean] = CacheEntry(ips, now + ttlMs)
                    return ips
                }
            } catch (e: IOException) {
                lastError = e
                SafeLogger.d(TAG) { "DoH lookup failed on one bootstrap endpoint: ${e.javaClass.simpleName}" }
            }
        }
        if (fallbackSystemDns) return Dns.SYSTEM.lookup(clean)
        throw UnknownHostException("DoH lookup failed for host").apply { initCause(lastError) }
    }

    /** Seeds a pinned host->IP mapping in memory so zero network DNS is needed even for hostnames. */
    fun pinAddress(hostname: String, ipLiteral: String, ttlMillis: Long = Long.MAX_VALUE / 2) {
        val clean = hostname.trim().trimEnd('.')
        cache[clean] = CacheEntry(listOf(InetAddress.getByName(ipLiteral)), nowMillis() + ttlMillis)
    }

    fun clearCache() = cache.clear()

    private fun queryEndpoint(endpoint: DohEndpoint, wireQuery: ByteArray): Pair<List<InetAddress>, Long> {
        val pinnedDns = Dns { listOf(InetAddress.getByName(endpoint.pinnedIp)) }
        val client = httpClient.newBuilder().dns(pinnedDns).build()
        val request = Request.Builder()
            .url("https://${endpoint.host}${endpoint.path}")
            .header("Accept", DNS_MESSAGE_MIME)
            .header("User-Agent", COVER_USER_AGENT)
            .post(wireQuery.toRequestBody(DNS_MESSAGE_MIME.toMediaType()))
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("DoH HTTP ${response.code}")
            val body = response.body.bytes()
            return parseDnsResponse(body)
        }
    }

    companion object {
        private const val TAG = "PinnedDoh"
        private const val DNS_MESSAGE_MIME = "application/dns-message"
        private const val COVER_USER_AGENT = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/131.0.0.0 Mobile"
        private const val TYPE_A = 1
        private const val TYPE_AAAA = 28
        private const val CLASS_IN = 1
        private const val HEADER_SIZE = 12
        private const val MIN_TTL_S = 60L
        private const val MAX_TTL_S = 900L
        private const val MILLIS_PER_SECOND = 1_000L
        private const val TIMEOUT_S = 12L
        private val IPV4_REGEX = Regex("""^(\d{1,3}\.){3}\d{1,3}$""")

        val DEFAULT_ENDPOINTS: List<DohEndpoint> = listOf(
            DohEndpoint(host = "cloudflare-dns.com", pinnedIp = "1.1.1.1"),
            DohEndpoint(host = "dns.quad9.net", pinnedIp = "9.9.9.9"),
            DohEndpoint(host = "dns.google", pinnedIp = "8.8.8.8"),
        )

        fun isIpLiteral(host: String): Boolean = IPV4_REGEX.matches(host) || host.contains(':')

        private fun defaultBootstrapClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(TIMEOUT_S, TimeUnit.SECONDS)
            .readTimeout(TIMEOUT_S, TimeUnit.SECONDS)
            .writeTimeout(TIMEOUT_S, TimeUnit.SECONDS)
            .build()

        /** Builds a minimal RFC 1035 wire query with RD=1 and ID=0 (RFC 8484 §4.1). */
        internal fun buildDnsQuery(hostname: String, qtype: Int): ByteArray {
            val out = ByteArrayOutputStream(64)
            val data = DataOutputStream(out)
            data.writeShort(0) // ID = 0 per RFC 8484
            data.writeShort(0x0100) // Standard query, Recursion Desired
            data.writeShort(1) // QDCOUNT = 1
            data.writeShort(0) // ANCOUNT
            data.writeShort(0) // NSCOUNT
            data.writeShort(0) // ARCOUNT
            for (label in hostname.split('.')) {
                val bytes = label.encodeToByteArray()
                require(bytes.size in 1..63) { "invalid DNS label length" }
                data.writeByte(bytes.size)
                data.write(bytes)
            }
            data.writeByte(0) // Root terminator
            data.writeShort(qtype)
            data.writeShort(CLASS_IN)
            return out.toByteArray()
        }

        /** Parses A and AAAA resource records from an RFC 1035 DNS wire response. */
        internal fun parseDnsResponse(wire: ByteArray): Pair<List<InetAddress>, Long> {
            if (wire.size < HEADER_SIZE) throw IOException("truncated DNS header")
            val buf = ByteBuffer.wrap(wire)
            buf.short // ID
            val flags = buf.short.toInt() and 0xFFFF
            val rcode = flags and 0x0F
            if (rcode != 0) throw IOException("DNS rcode=$rcode")
            val qdCount = buf.short.toInt() and 0xFFFF
            val anCount = buf.short.toInt() and 0xFFFF
            buf.short // NSCOUNT
            buf.short // ARCOUNT

            var pos = HEADER_SIZE
            repeat(qdCount) {
                pos = skipName(wire, pos) + 4
                if (pos > wire.size) throw IOException("truncated DNS question")
            }

            val ips = mutableListOf<InetAddress>()
            var minTtl = MAX_TTL_S
            repeat(anCount) {
                pos = skipName(wire, pos)
                if (pos + 10 > wire.size) throw IOException("truncated DNS answer")
                val rtype = ((wire[pos].toInt() and 0xFF) shl 8) or (wire[pos + 1].toInt() and 0xFF)
                val ttl = ((wire[pos + 4].toLong() and 0xFF) shl 24) or
                    ((wire[pos + 5].toLong() and 0xFF) shl 16) or
                    ((wire[pos + 6].toLong() and 0xFF) shl 8) or
                    (wire[pos + 7].toLong() and 0xFF)
                val rdLen = ((wire[pos + 8].toInt() and 0xFF) shl 8) or (wire[pos + 9].toInt() and 0xFF)
                pos += 10
                if (pos + rdLen > wire.size) throw IOException("truncated DNS rdata")
                if ((rtype == TYPE_A && rdLen == 4) || (rtype == TYPE_AAAA && rdLen == 16)) {
                    ips += InetAddress.getByAddress(wire.copyOfRange(pos, pos + rdLen))
                    if (ttl in 1 until minTtl) minTtl = ttl
                }
                pos += rdLen
            }
            return ips to minTtl
        }

        private fun skipName(wire: ByteArray, start: Int): Int {
            var pos = start
            var steps = 0
            while (pos < wire.size && steps < 128) {
                val len = wire[pos].toInt() and 0xFF
                when {
                    len == 0 -> return pos + 1
                    (len and 0xC0) == 0xC0 -> return pos + 2
                    else -> pos += 1 + len
                }
                steps++
            }
            throw IOException("malformed DNS name")
        }
    }
}
