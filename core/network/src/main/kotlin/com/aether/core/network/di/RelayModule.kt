package com.aether.core.network.di

import android.content.Context
import android.os.Build
import com.aether.core.common.time.Clock
import com.aether.core.network.BuildConfig
import com.aether.core.network.codec.WireFrameCodec
import com.aether.core.network.heartbeat.AndroidDozeMonitor
import com.aether.core.network.heartbeat.DozeState
import com.aether.core.network.http.AetherHttpStack
import com.aether.core.network.http.AuthenticatedHttp
import com.aether.core.network.http.CertificatePinningPolicy
import com.aether.core.network.http.NetworkConfig
import com.aether.core.network.nqe.ConnectivityMonitor
import com.aether.core.network.nqe.NetworkQualityEstimator
import com.aether.core.network.preview.LinkPreviewClient
import com.aether.core.network.relay.AppVisibility
import com.aether.core.network.relay.AuthTokenCache
import com.aether.core.network.relay.AuthTokenProvider
import com.aether.core.network.relay.DeviceCredentials
import com.aether.core.network.relay.DeviceTokenAuthenticator
import com.aether.core.network.relay.ProcessAppVisibility
import com.aether.core.network.relay.RelayClient
import com.aether.core.network.report.ReportClient
import com.aether.core.network.scheduler.CallActivity
import com.aether.core.network.scheduler.PriorityFrameScheduler
import com.aether.core.network.stealth.BridgePool
import com.aether.core.network.transport.AetherTransportSocket
import com.aether.core.network.transport.CronetStreamConnector
import com.aether.core.network.transport.FrameConnector
import com.aether.core.network.transport.FrameConnectorDecorator
import com.aether.core.network.transport.GatewayStartup
import com.aether.core.network.transport.OkHttpWebSocketConnector
import com.aether.core.network.transport.PlatformStreamConnector
import com.aether.core.network.transport.QuinnConnector
import com.aether.core.network.transport.SlowWebSocket
import com.aether.core.network.transport.StealthConnector
import dagger.BindsOptionalOf
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import java.util.Optional
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import javax.inject.Singleton

/**
 * Relay connection wiring. Requires a [DeviceCredentials] binding (the auth feature owns the device key) and a
 * [NetworkConfig]. Call `ConnectivityMonitor.start()`, `AndroidDozeMonitor.start()` and `RelayClient.start(scope)`
 * and `PriorityFrameScheduler.start(scope)`
 * from the app's process-lifetime scope.
 */
/** Debug builds bind a [FrameConnectorDecorator] (the chaos simulator); release builds leave it absent. */
@Module
@InstallIn(SingletonComponent::class)
abstract class ConnectorDecoratorModule {
    @BindsOptionalOf
    abstract fun optionalDecorator(): FrameConnectorDecorator

    /** The account layer persists device tokens across process restarts; without it tokens live in memory only. */
    @BindsOptionalOf
    abstract fun optionalTokenCache(): AuthTokenCache
}

@Module
@InstallIn(SingletonComponent::class)
object RelayModule {
    @Provides
    @Singleton
    fun provideDozeMonitor(@ApplicationContext context: Context): AndroidDozeMonitor = AndroidDozeMonitor(context)

    @Provides
    fun provideDozeState(monitor: AndroidDozeMonitor): DozeState = monitor

    @Provides
    @Singleton
    fun provideTransportSocket(
        @ApplicationContext context: Context,
        pinning: CertificatePinningPolicy,
        stack: AetherHttpStack,
        config: NetworkConfig,
        @CronetCallbacks executor: Executor,
        clock: Clock,
        decorator: Optional<FrameConnectorDecorator>,
        estimator: NetworkQualityEstimator,
        bridgePool: BridgePool,
        stealthConnector: StealthConnector,
    ): AetherTransportSocket {
        val wrap = { c: FrameConnector -> decorator.map { it.decorate(c) }.orElse(c) }
        val stealth = wrap(stealthConnector)
        val useStealth = { bridgePool.stealthEnabled }
        // Clone the verified client, preserving its certificate policy and route settings.
        val slow = stack.okHttp.newBuilder()
            .connectTimeout(SLOW_CONNECT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(SLOW_READ_SECONDS, TimeUnit.SECONDS)
            .writeTimeout(SLOW_CONNECT_SECONDS, TimeUnit.SECONDS)
            .callTimeout(SLOW_SETUP_SECONDS, TimeUnit.SECONDS)
            .build()
        // Preserve the initial TCP timeout. Only a socket still connecting after several
        // seconds that subsequently connects can use the longer TLS and upgrade budget.
        val ordinary = stack.okHttp
        val initial = slow.newBuilder()
            .connectTimeout(ordinary.connectTimeoutMillis.toLong(), TimeUnit.MILLISECONDS)
            .writeTimeout(ordinary.writeTimeoutMillis.toLong(), TimeUnit.MILLISECONDS)
            .build()
        val budget = ordinary.connectTimeoutMillis.toLong() + ordinary.readTimeoutMillis
        // To an onion address there is one way: a WebSocket on the client whose every socket goes into Tor.
        if (config.pinnedServer?.code?.onionHost != null) {
            return AetherTransportSocket(
                primary = null,
                fallback = wrap(OkHttpWebSocketConnector(ordinary, config.apiBaseUrl)),
                clock = clock,
            )
        }
        val platform = if (config.platformRelay && Build.VERSION.SDK_INT >= 34) {
            PlatformStreamConnector(context, config, pinning, executor)
        } else {
            null
        }
        val preferred = if (BuildConfig.QUINN_RELAY && QuinnConnector.available) {
            QuinnConnector(config, pinning)
        } else {
            CronetStreamConnector({ stack.cronetEngine() }, config.apiBaseUrl, executor, platform)
        }
        val nativeWs = BuildConfig.NATIVE_WS && preferred is QuinnConnector
        val constrained = wrap(
            SlowWebSocket(
                slow,
                config,
                pinning,
                enabled = nativeWs,
                scarce = { estimator.scarce() },
            ),
        )
        // Debug transport comparison. Use one transport throughout, including
        // provisioning, so a previous QUIC session cannot overlap TCP on restart.
        if (nativeWs && !BuildConfig.ADAPTIVE_TLS) {
            return AetherTransportSocket(
                primary = null,
                fallback = constrained,
                clock = clock,
                stealthConnector = stealth,
                useStealth = useStealth,
            )
        }
        val adaptive = nativeWs && BuildConfig.ADAPTIVE_TLS
        val startup = if (preferred is QuinnConnector) {
            GatewayStartup.forOrigin(ordinary, config.apiBaseUrl, passiveOnly = adaptive)
        } else {
            null
        }
        val probe = if (adaptive) {
            wrap(SlowWebSocket(slow, config, pinning, enabled = true, scarce = { estimator.scarce() }, reuseProbe = true))
        } else {
            null
        }
        return AetherTransportSocket(
            deferLargeHandshake = preferred is QuinnConnector,
            startupStalled = { startup?.stalled(it) == true },
            startupProbe = probe,
            primary = wrap(preferred),
            fallbackDelayMillis = if (preferred is QuinnConnector) NATIVE_HEAD_START_MS else DEFAULT_HEAD_START_MS,
            fallback = wrap(OkHttpWebSocketConnector(initial, config.apiBaseUrl, budget) { estimator.scarce() }),
            slowFallback = constrained,
            clock = clock,
            stealthConnector = stealth,
            useStealth = useStealth,
        )
    }

    @Provides
    @Singleton
    fun provideAuthTokenProvider(
        stack: AetherHttpStack,
        config: NetworkConfig,
        credentials: DeviceCredentials,
        clock: Clock,
        cache: Optional<AuthTokenCache>,
    ): AuthTokenProvider = DeviceTokenAuthenticator(stack, config, credentials, clock, cache.orElse(null))

    @Provides
    @Singleton
    fun provideRelayClient(
        socket: AetherTransportSocket,
        codec: WireFrameCodec,
        tokens: AuthTokenProvider,
        connectivity: ConnectivityMonitor,
        estimator: NetworkQualityEstimator,
        doze: DozeState,
        clock: Clock,
        visibility: AppVisibility,
    ): RelayClient = RelayClient(socket, codec, tokens, connectivity, estimator, doze, clock, foreground = visibility.foreground)

    @Provides
    @Singleton
    fun provideAppVisibility(): AppVisibility = ProcessAppVisibility()

    @Provides
    @Singleton
    fun providePriorityFrameScheduler(
        relay: RelayClient,
        estimator: NetworkQualityEstimator,
        calls: CallActivity,
        clock: Clock,
    ): PriorityFrameScheduler = PriorityFrameScheduler(relay, estimator.profile, calls.active, clock, scarce = { estimator.scarce() })

    @Provides
    @Singleton
    fun provideAuthenticatedHttp(stack: AetherHttpStack, config: NetworkConfig, tokens: AuthTokenProvider): AuthenticatedHttp =
        AuthenticatedHttp({ stack.client() }, config, tokens)

    @Provides
    @Singleton
    fun provideLinkPreviewClient(http: AuthenticatedHttp, estimator: NetworkQualityEstimator): LinkPreviewClient =
        LinkPreviewClient(http, estimator.profile)

    @Provides
    @Singleton
    fun provideReportClient(http: AuthenticatedHttp): ReportClient = ReportClient(http)
}

private const val SLOW_CONNECT_SECONDS = 90L
private const val SLOW_READ_SECONDS = 240L
// A successful TLS handshake may consume most of the read budget. Leave a bounded
// response window for the HTTP upgrade. Connect, write and idle reads keep their own limits.
private const val SLOW_SETUP_SECONDS = SLOW_CONNECT_SECONDS + SLOW_READ_SECONDS + 150L

// Leave room for loading platform trust anchors and an initial full TLS flight.
// The optional connector still falls back immediately on explicit transport failure.
private const val NATIVE_HEAD_START_MS = 12_000L
private const val DEFAULT_HEAD_START_MS = 1_500L
