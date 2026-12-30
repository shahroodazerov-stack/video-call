package com.aether.core.network.di

import android.content.Context
import com.aether.core.network.codec.AssetZstdDictionarySource
import com.aether.core.network.codec.CompactRelayCodec
import com.aether.core.network.codec.WireFrameCodec
import com.aether.core.network.codec.WireStatsListener
import com.aether.core.network.codec.ZstdDictionaryCompressor
import com.aether.core.network.codec.ZstdDictionarySource
import com.aether.core.network.nqe.NetworkQualityEstimator
import com.aether.core.network.stealth.BridgePool
import dagger.BindsOptionalOf
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import java.util.Optional
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
abstract class WireStatsModule {
    /** Optional: the bandwidth meter (Phase 075) binds a listener; without one frames are simply not counted. */
    @BindsOptionalOf
    abstract fun optionalStatsListener(): WireStatsListener
}

@Module
@InstallIn(SingletonComponent::class)
object CodecModule {
    @Provides
    @Singleton
    fun provideDictionarySource(@ApplicationContext context: Context): ZstdDictionarySource =
        AssetZstdDictionarySource(context.assets)

    /** Construction is free; dictionaries are read from assets on first encode/decode (off the main thread). */
    @Provides
    @Singleton
    fun provideZstdDictionaryCompressor(source: ZstdDictionarySource): ZstdDictionaryCompressor =
        ZstdDictionaryCompressor(source)

    @Provides
    @Singleton
    fun provideWireFrameCodec(
        compressor: ZstdDictionaryCompressor,
        stats: Optional<WireStatsListener>,
        bridgePool: BridgePool,
        estimator: NetworkQualityEstimator,
    ): WireFrameCodec = WireFrameCodec(
        compressor = compressor,
        stats = stats.orElse(null),
        compact = CompactRelayCodec(),
        compactEnabled = { bridgePool.compactLowBandwidthEnabled || estimator.scarce() },
    )
}
