package com.aether.core.network.transport

import android.content.Context
import android.net.http.BidirectionalStream
import android.net.http.HeaderBlock
import android.net.http.HttpEngine
import android.net.http.HttpException
import android.net.http.QuicOptions
import android.net.http.UrlResponseInfo
import androidx.annotation.RequiresApi
import com.aether.core.network.http.CertificatePinningPolicy
import com.aether.core.network.http.NetworkConfig
import java.net.URI
import java.nio.ByteBuffer
import java.time.Duration
import java.time.Instant
import java.util.concurrent.Executor
import kotlinx.coroutines.suspendCancellableCoroutine

/** Android's built-in provider when the Play Services engine is absent. Share one engine per relay connector. */
@RequiresApi(34)
internal class PlatformStreamConnector(
    private val context: Context,
    private val config: NetworkConfig,
    private val pinning: CertificatePinningPolicy,
    private val executor: Executor,
) : FrameConnector {
    override val kind = TransportKind.HTTP3_STREAM
    private val url = config.apiBaseUrl.trimEnd('/') + "/" + RelayProtocol.STREAM_PATH
    private val engine by lazy { createEngine() }

    private fun createEngine(): HttpEngine {
        val origin = URI(url)
        val port = origin.port.takeIf { it > 0 } ?: NetworkConfig.DEFAULT_TLS_PORT
        val options = QuicOptions.Builder()
            .addAllowedQuicHost(origin.host)
            .setIdleConnectionTimeout(Duration.ofMinutes(5))
            .build()
        val builder = HttpEngine.Builder(context)
            .setUserAgent(config.userAgent)
            .setEnableQuic(true)
            .setEnableHttp2(true)
            .setQuicOptions(options)
            .addQuicHint(origin.host, port, port)
            .setEnablePublicKeyPinningBypassForLocalTrustAnchors(false)
        pinning.active().forEach { set ->
            builder.addPublicKeyPins(set.host, set.digests(), set.includeSubdomains, Instant.ofEpochMilli(set.expiresAtMillis))
        }
        return builder.build()
    }

    override suspend fun connect(bearerToken: String): FrameConnection = suspendCancellableCoroutine { cont ->
        val connection = CronetStreamConnection(cont)
        try {
            val stream = engine.newBidirectionalStreamBuilder(url, executor, PlatformEvents(connection))
                .setHttpMethod("POST")
                .addHeader("Authorization", "Bearer $bearerToken")
                .addHeader("Content-Type", RelayProtocol.STREAM_CONTENT_TYPE)
                .setPriority(BidirectionalStream.STREAM_PRIORITY_HIGHEST)
                .setDelayRequestHeadersUntilFirstFlushEnabled(false)
                .build()
            connection.stream = DuplexIo(stream::read, stream::write, stream::flush, stream::cancel)
            stream.start()
            cont.invokeOnCancellation { stream.cancel() }
        } catch (error: RuntimeException) {
            connection.fail(TransportUnavailableException("platform relay unavailable", error))
        } catch (error: LinkageError) {
            connection.fail(TransportUnavailableException("platform provider missing", error))
        }
    }
}

@RequiresApi(34)
private class PlatformEvents(private val session: CronetStreamConnection) : BidirectionalStream.Callback {
    override fun onStreamReady(stream: BidirectionalStream) = Unit

    override fun onResponseHeadersReceived(stream: BidirectionalStream, info: UrlResponseInfo) =
        session.headers(info.httpStatusCode, info.negotiatedProtocol)

    override fun onReadCompleted(stream: BidirectionalStream, info: UrlResponseInfo, buffer: ByteBuffer, endOfStream: Boolean) =
        session.received(buffer, endOfStream)

    override fun onWriteCompleted(stream: BidirectionalStream, info: UrlResponseInfo, buffer: ByteBuffer, endOfStream: Boolean) =
        session.written()

    override fun onResponseTrailersReceived(stream: BidirectionalStream, info: UrlResponseInfo, trailers: HeaderBlock) = Unit

    override fun onSucceeded(stream: BidirectionalStream, info: UrlResponseInfo) = session.succeeded()

    override fun onFailed(stream: BidirectionalStream, info: UrlResponseInfo?, error: HttpException) =
        session.fail(TransportException("platform stream failed: ${error.javaClass.simpleName}", error))

    override fun onCanceled(stream: BidirectionalStream, info: UrlResponseInfo?) =
        session.fail(TransportException("platform stream cancelled"))
}
