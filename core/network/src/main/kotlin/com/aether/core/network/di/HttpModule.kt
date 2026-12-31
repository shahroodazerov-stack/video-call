package com.aether.core.network.di

import android.content.Context
import com.aether.core.common.time.Clock
import com.aether.core.network.http.AetherHttpStack
import com.aether.core.network.http.CertificatePinningPolicy
import com.aether.core.network.http.CronetEngineFactory
import com.aether.core.network.http.CronetEngineSource
import com.aether.core.network.http.HttpRttProbe
import com.aether.core.network.http.NetworkConfig
import com.aether.core.network.http.OkHttpClientFactory
import com.aether.core.network.metering.BandwidthMeter
import com.aether.core.network.stealth.BridgeDescriptor
import com.aether.core.network.stealth.BridgePool
import com.aether.core.network.stealth.PinnedDohResolver
import com.aether.core.network.transport.StealthConnector
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.Multibinds
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import javax.inject.Qualifier
import javax.inject.Singleton
import okhttp3.Dns
import okhttp3.Interceptor
import okhttp3.OkHttpClient

/** OkHttp application interceptors contributed by other modules (`@IntoSet`). */
@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class AppInterceptors

/** OkHttp network interceptors contributed by other modules (`@IntoSet`), e.g. the debug chaos harness. */
@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class NetworkInterceptors

@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class CronetCallbacks

@Module
@InstallIn(SingletonComponent::class)
abstract class InterceptorSetsModule {
    @Multibinds
    @AppInterceptors
    abstract fun appInterceptors(): Set<Interceptor>

    @Multibinds
    @NetworkInterceptors
    abstract fun networkInterceptors(): Set<Interceptor>
}

/**
 * HTTP stack wiring. Requires a [NetworkConfig] binding from `:app` (gateway URL, QUIC hosts, certificate pins).
 */
@Module
@InstallIn(SingletonComponent::class)
object HttpModule {
    @Provides
    @Singleton
    fun providePinningPolicy(config: NetworkConfig, clock: Clock): CertificatePinningPolicy =
        CertificatePinningPolicy(config.pins, clock::nowMillis)

    @Provides
    @Singleton
    fun providePinnedDohResolver(clock: Clock): PinnedDohResolver =
        PinnedDohResolver(nowMillis = clock::nowMillis)

    @Provides
    @Singleton
    fun provideBridgePool(config: NetworkConfig, clock: Clock): BridgePool {
        val nowSeconds = clock.nowMillis() / MILLIS_PER_SECOND
        val initial = config.stealthBridges.mapNotNull { uri ->
            runCatching { BridgeDescriptor.parseUri(uri, nowSeconds) }.getOrNull()
        }
        return BridgePool(
            clock = clock,
            initialBridges = initial,
            initialEnabled = config.stealthEnabledByDefault || initial.isNotEmpty(),
        )
    }

    @Provides
    @Singleton
    fun provideStealthConnector(
        pool: BridgePool,
        doh: PinnedDohResolver,
        clock: Clock,
    ): StealthConnector = StealthConnector(
        pool = pool,
        doh = doh,
        nowSeconds = { clock.nowMillis() / MILLIS_PER_SECOND },
    )

    @Provides
    @Singleton
    fun provideOkHttpClient(
        config: NetworkConfig,
        pinning: CertificatePinningPolicy,
        pool: BridgePool,
        doh: PinnedDohResolver,
        @AppInterceptors interceptors: Set<@JvmSuppressWildcards Interceptor>,
        @NetworkInterceptors networkInterceptors: Set<@JvmSuppressWildcards Interceptor>,
    ): OkHttpClient = OkHttpClientFactory.create(
        pinning = pinning,
        interceptors = interceptors.toList(),
        networkInterceptors = networkInterceptors.toList(),
    ) {
        val names = Dns { hostname ->
            if (pool.stealthEnabled) doh.lookup(hostname) else Dns.SYSTEM.lookup(hostname)
        }
        config.pinnedServer?.applyTo(this)
        dns(config.pinnedServer?.dns(names) ?: names)
    }

    @Provides
    @Singleton
    @CronetCallbacks
    fun provideCronetExecutor(): Executor = Executors.newSingleThreadExecutor { r -> Thread(r, "aether-cronet").apply { isDaemon = true } }

    @Provides
    @Singleton
    fun provideCronetEngineFactory(
        @ApplicationContext context: Context,
        config: NetworkConfig,
        pinning: CertificatePinningPolicy,
    ): CronetEngineFactory = CronetEngineFactory(context, config, pinning)

    @Provides
    @Singleton
    fun provideHttpStack(
        config: NetworkConfig,
        factory: CronetEngineFactory,
        okHttp: OkHttpClient,
        @CronetCallbacks executor: Executor,
        meter: BandwidthMeter,
        pool: BridgePool,
        stealthConnector: StealthConnector,
    ): AetherHttpStack = AetherHttpStack(
        // Cronet only trusts certificate authorities, so a self-signed gateway is reached through OkHttp.
        cronetSource = CronetEngineSource { if (config.pinnedServer == null) factory.createOrNull() else null },
        okHttp = okHttp,
        cronetExecutor = executor,
        meter = meter,
        stealthPool = pool,
        stealthConnector = stealthConnector,
    )

    @Provides
    fun provideHttpRttProbe(stack: AetherHttpStack, config: NetworkConfig): HttpRttProbe = HttpRttProbe(stack, config)

    private const val MILLIS_PER_SECOND = 1_000L
}
