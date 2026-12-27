package com.aether.core.network.http

import android.content.Context
import com.aether.core.common.log.SafeLogger
import com.google.android.gms.net.CronetProviderInstaller
import java.io.File
import java.net.URI
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeoutOrNull
import org.chromium.net.ConnectionMigrationOptions
import org.chromium.net.CronetEngine
import org.chromium.net.QuicOptions

/**
 * Builds the Cronet engine from the Google Play Services provider:
 *  - QUIC + HTTP/3 with hints for the gateway hosts (no `Alt-Svc` round trip on first contact);
 *  - TLS 1.3 0-RTT: enabled, and QUIC server configs/session tickets are persisted in [storageDir]
 *    (`HTTP_CACHE_DISK_NO_HTTP`) so even the first request after a cold start resumes with 0-RTT;
 *  - Brotli response decoding, HTTP/2 fallback;
 *  - QUIC connection migration on default-network change and path degradation (Phase 071);
 *  - public-key pins from [CertificatePinningPolicy].
 */
class CronetEngineFactory(
    private val context: Context,
    private val config: NetworkConfig,
    private val pinning: CertificatePinningPolicy,
    private val storageDir: File = File(context.noBackupFilesDir, "cronet"),
) {
    /**
     * Installs the Play Services provider (no-op when already installed) and builds the engine, or returns `null`
     * when Play Services / Cronet is unavailable (de-Googled devices, old Play Services) or too slow to load.
     */
    suspend fun createOrNull(installTimeoutMillis: Long = INSTALL_TIMEOUT_MS): CronetEngine? {
        val installed = runCatching {
            withTimeoutOrNull(installTimeoutMillis) { CronetProviderInstaller.installProvider(context).await() } != null ||
                CronetProviderInstaller.isInstalled()
        }.getOrElse { e ->
            SafeLogger.w(TAG, e) { "Cronet provider unavailable" }
            false
        }
        if (!installed) return null
        return runCatching { build() }.onFailure { SafeLogger.w(TAG, it) { "Cronet engine build failed" } }.getOrNull()
    }

    @androidx.annotation.OptIn(QuicOptions.Experimental::class, ConnectionMigrationOptions.Experimental::class)
    private fun build(): CronetEngine {
        storageDir.mkdirs()
        val hosts = (config.quicHosts + config.apiHost).distinct()
        val quic = QuicOptions.builder()
            .enableTlsZeroRtt(true)
            .setIdleConnectionTimeoutSeconds(QUIC_IDLE_TIMEOUT_S)
            .setRetransmittableOnWireTimeoutMillis(RETRANSMITTABLE_ON_WIRE_MS)
            .closeSessionsOnIpChange(false)
            .goawaySessionsOnIpChange(false)
            .retryWithoutAltSvcOnQuicErrors(true)
            .setInMemoryServerConfigsCacheSize(SERVER_CONFIG_CACHE)
            .apply { hosts.forEach { addAllowedQuicHost(it) } }
            .build()
        val migration = ConnectionMigrationOptions.builder()
            .enableDefaultNetworkMigration(true)
            .enablePathDegradationMigration(true)
            .migrateIdleConnections(true)
            .setIdleConnectionMigrationPeriodSeconds(IDLE_MIGRATION_PERIOD_S)
            .allowNonDefaultNetworkUsage(true)
            .retryPreHandshakeErrorsOnNonDefaultNetwork(true)
            .build()
        val builder = CronetEngine.Builder(context)
            .setUserAgent(config.userAgent)
            .setStoragePath(storageDir.absolutePath)
            .enableHttpCache(CronetEngine.Builder.HTTP_CACHE_DISK_NO_HTTP, PERSISTED_STATE_BYTES)
            .enableQuic(true)
            .enableHttp2(true)
            .enableBrotli(true)
            .setQuicOptions(quic)
            .setConnectionMigrationOptions(migration)
            .enableNetworkQualityEstimator(true)
        hosts.forEach { builder.addQuicHint(it, config.quicPort, config.quicPort) }
        // An explicitly ported origin is separate from the default HTTPS origin.
        val originPort = URI(config.apiBaseUrl).port
        if (originPort > 0 && originPort != config.quicPort) {
            builder.addQuicHint(config.apiHost, originPort, originPort)
        }
        pinning.applyTo(builder)
        return builder.build().also { SafeLogger.i(TAG) { "Cronet ${it.versionString} ready (QUIC hosts=${hosts.size})" } }
    }

    private companion object {
        const val TAG = "Cronet"
        const val INSTALL_TIMEOUT_MS = 3_000L
        const val QUIC_IDLE_TIMEOUT_S = 300L
        const val RETRANSMITTABLE_ON_WIRE_MS = 200L
        const val SERVER_CONFIG_CACHE = 16
        const val IDLE_MIGRATION_PERIOD_S = 30L
        const val PERSISTED_STATE_BYTES = 256L * 1024
    }
}
