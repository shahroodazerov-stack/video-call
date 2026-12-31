package com.aether.core.network.di

import android.app.ActivityManager
import android.content.Context
import android.net.ConnectivityManager
import com.aether.core.common.time.Clock
import com.aether.core.network.device.AndroidSystemConstraintsSource
import com.aether.core.network.device.DeviceConstraintsMonitor
import com.aether.core.network.device.SystemConstraintsSource
import com.aether.core.network.http.NetworkConfig
import com.aether.core.network.nqe.AndroidConnectivityMonitor
import com.aether.core.network.nqe.ConnectivityMonitor
import com.aether.core.network.nqe.NetworkQualityEstimator
import com.aether.core.network.nqe.NqeConfig
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object NetworkQualityModule {
    @Provides
    @Singleton
    fun provideNetworkQualityEstimator(clock: Clock, config: NetworkConfig): NetworkQualityEstimator =
        NetworkQualityEstimator(clock, NqeConfig(slowSetupMeansScarce = config.pinnedServer?.code?.onionHost == null))

    @Provides
    @Singleton
    fun provideConnectivityMonitor(@ApplicationContext context: Context, estimator: NetworkQualityEstimator): ConnectivityMonitor =
        AndroidConnectivityMonitor(context.getSystemService(ConnectivityManager::class.java), estimator)

    @Provides
    @Singleton
    fun provideSystemConstraintsSource(@ApplicationContext context: Context): SystemConstraintsSource = AndroidSystemConstraintsSource(
        context,
        context.getSystemService(ConnectivityManager::class.java),
        context.getSystemService(ActivityManager::class.java),
    )

    @Provides
    @Singleton
    fun provideDeviceConstraintsMonitor(
        source: SystemConstraintsSource,
        estimator: NetworkQualityEstimator,
        connectivity: ConnectivityMonitor,
    ): DeviceConstraintsMonitor = DeviceConstraintsMonitor(source, estimator.profile, connectivity)
}
