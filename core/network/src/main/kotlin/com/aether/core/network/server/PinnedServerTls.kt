package com.aether.core.network.server

import java.net.InetAddress
import java.net.Socket
import java.net.UnknownHostException
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.Base64
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.X509TrustManager
import okhttp3.Dns
import okhttp3.OkHttpClient

/**
 * How the app reaches a self-hosted gateway, which has a self-signed certificate and an address that changes:
 * the certificate is accepted only if its public key is the one in the [ServerCode] (neither names nor dates
 * matter, and no certificate authority can vouch for another key), and requests go to the placeholder host
 * [HOST], which resolves to every address in the code.
 */
class PinnedServerTls(val code: ServerCode) {
    private val pin: ByteArray = Base64.getUrlDecoder().decode(code.pin)

    /** The gateway URL the rest of the network stack uses. */
    val baseUrl: String = "https://$HOST:${code.port}"

    private fun matches(certificate: java.security.cert.Certificate): Boolean =
        MessageDigest.isEqual(MessageDigest.getInstance("SHA-256").digest(certificate.publicKey.encoded), pin)

    private val trustManager = object : X509TrustManager {
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            if (chain.isNullOrEmpty() || !matches(chain[0])) throw CertificateException("not the gateway's key")
        }

        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) =
            throw CertificateException("client certificates are not used")

        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    private val hostnameVerifier = HostnameVerifier { _, session ->
        try {
            matches(session.peerCertificates[0])
        } catch (_: SSLPeerUnverifiedException) {
            false
        }
    }

    /** Resolves [HOST] to the code's addresses; every other name is left to [fallback]. */
    fun dns(fallback: Dns): Dns = Dns { name ->
        if (name != HOST) return@Dns fallback.lookup(name)
        // Through Tor the onion name is the destination; this address is never connected to, and nothing is looked up.
        if (code.onionHost != null) return@Dns listOf(InetAddress.getByAddress(HOST, byteArrayOf(LOOPBACK_FIRST, 0, 0, 1)))
        val direct = code.directHosts.ifEmpty { throw UnknownHostException("the code has only a Tor address") }
        val found = direct.flatMap { host -> runCatching { InetAddress.getAllByName(host).toList() }.getOrDefault(emptyList()) }
        found.ifEmpty { fallback.lookup(direct.first()) }
    }

    fun applyTo(builder: OkHttpClient.Builder) {
        val context = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trustManager), null) }
        builder.sslSocketFactory(Unnamed(context.socketFactory), trustManager).hostnameVerifier(hostnameVerifier)
        val key = code.key ?: return
        builder.addInterceptor { chain ->
            val request = chain.request()
            // Never to any other host: the key is what keeps the gateway private.
            val keyed = if (request.url.host == HOST) request.newBuilder().addHeader("Cookie", "sid=$key").build() else request
            chain.proceed(keyed)
        }
    }

    /**
     * The server name in a TLS hello crosses the network in the clear, and [HOST] there would name this app to
     * anyone watching. Told that the peer is an address, TLS sends no name, as a browser does for an address.
     */
    private class Unnamed(private val tls: SSLSocketFactory) : SSLSocketFactory() {
        override fun createSocket(socket: Socket, host: String?, port: Int, autoClose: Boolean): Socket =
            tls.createSocket(socket, socket.inetAddress?.hostAddress ?: host, port, autoClose)

        override fun getDefaultCipherSuites(): Array<String> = tls.defaultCipherSuites

        override fun getSupportedCipherSuites(): Array<String> = tls.supportedCipherSuites

        override fun createSocket(host: String?, port: Int): Socket = tls.createSocket(host, port)

        override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket =
            tls.createSocket(host, port, localHost, localPort)

        override fun createSocket(host: InetAddress?, port: Int): Socket = tls.createSocket(host, port)

        override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int): Socket =
            tls.createSocket(address, port, localAddress, localPort)
    }

    companion object {
        /** `.invalid` never resolves (RFC 2606), so nothing but [dns] can point it anywhere. */
        const val HOST = "gateway.aether.invalid"
        private const val LOOPBACK_FIRST: Byte = 127
    }
}
