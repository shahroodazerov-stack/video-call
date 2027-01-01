package com.aether.app.di

import android.content.Context
import android.net.ConnectivityManager
import com.aether.app.BuildConfig
import com.aether.app.calls.AccountCallIdentity
import com.aether.app.calls.AetherCallActivityContract
import com.aether.app.calls.GatewayGroupCallTokens
import com.aether.app.calls.PreferenceCallPrivacyPolicy
import com.aether.app.calls.RelayCallSignalingTransport
import com.aether.app.calls.RoomCallPeerResolver
import com.aether.app.calls.RoomGroupCallDirectory
import com.aether.app.calls.SignalCallKeyDistributor
import com.aether.app.net.AppMediaTransferApi
import com.aether.app.net.ConnectivityRoamingProbe
import com.aether.app.net.EstimatorCallNetworkSignals
import com.aether.app.net.EstimatorMediaNetworkProfileSource
import com.aether.app.net.RoamingProbe
import com.aether.app.net.ScheduledAttachmentUploads
import com.aether.app.notifications.AndroidMessageNotifier
import com.aether.app.platform.share.PickedFilesSender
import com.aether.app.security.AccountPasskeyGateway
import com.aether.app.security.AccountTwoStepGateway
import com.aether.app.security.BuildConfigRelyingParty
import com.aether.core.common.dispatchers.AetherDispatchers
import com.aether.core.designsystem.theme.prefs.ThemePreferencesRepository
import com.aether.core.media.network.MediaNetworkProfileSource
import com.aether.core.media.sticker.GifProxyConfig
import com.aether.core.media.transfer.MediaTransferApi
import com.aether.core.network.http.AuthenticatedHttp
import com.aether.core.network.http.NetworkConfig
import com.aether.core.network.server.PinnedServerTls
import com.aether.core.network.server.ServerCodeStore
import com.aether.core.sync.calls.CallLinks
import com.aether.core.sync.calls.GroupCallRooms
import com.aether.core.sync.chat.AttachmentUploads
import com.aether.core.sync.push.MessageNotifier
import com.aether.core.webrtc.e2ee.CallKeyDistributor
import com.aether.core.webrtc.group.GroupCallDirectory
import com.aether.core.webrtc.group.GroupCallTokenProvider
import com.aether.core.webrtc.ice.CallPrivacyPolicy
import com.aether.core.webrtc.net.CallNetworkSignals
import com.aether.core.webrtc.notification.CallActivityContract
import com.aether.core.webrtc.session.CallPeerResolver
import com.aether.core.webrtc.session.LocalCallIdentity
import com.aether.core.webrtc.signaling.CallSignalingTransport
import com.aether.feature.chat.data.OutgoingFiles
import com.aether.feature.settings.backup.BackupRelyingParty
import com.aether.feature.settings.security.PasskeyGateway
import com.aether.feature.settings.security.TwoStepVerificationGateway
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob

/** Binds the interfaces the core and feature modules leave to the application (docs/HANDOFF.md §4). */
@Module
@InstallIn(SingletonComponent::class)
abstract class IntegrationModule {
    // --- network & media ---
    @Binds
    abstract fun bindMediaTransferApi(impl: AppMediaTransferApi): MediaTransferApi

    @Binds
    abstract fun bindMediaNetworkProfileSource(impl: EstimatorMediaNetworkProfileSource): MediaNetworkProfileSource

    @Binds
    abstract fun bindRoamingProbe(impl: ConnectivityRoamingProbe): RoamingProbe

    @Binds
    abstract fun bindMessageNotifier(impl: AndroidMessageNotifier): MessageNotifier

    @Binds
    abstract fun bindAttachmentUploads(impl: ScheduledAttachmentUploads): AttachmentUploads

    @Binds
    abstract fun bindOutgoingFiles(impl: PickedFilesSender): OutgoingFiles

    // --- calls ---
    @Binds
    abstract fun bindCallSignalingTransport(impl: RelayCallSignalingTransport): CallSignalingTransport

    @Binds
    abstract fun bindCallNetworkSignals(impl: EstimatorCallNetworkSignals): CallNetworkSignals

    @Binds
    abstract fun bindCallKeyDistributor(impl: SignalCallKeyDistributor): CallKeyDistributor

    @Binds
    abstract fun bindLocalCallIdentity(impl: AccountCallIdentity): LocalCallIdentity

    @Binds
    abstract fun bindCallPeerResolver(impl: RoomCallPeerResolver): CallPeerResolver

    @Binds
    abstract fun bindCallActivityContract(impl: AetherCallActivityContract): CallActivityContract

    @Binds
    abstract fun bindCallPrivacyPolicy(impl: PreferenceCallPrivacyPolicy): CallPrivacyPolicy

    @Binds
    abstract fun bindGroupCallTokenProvider(impl: GatewayGroupCallTokens): GroupCallTokenProvider

    @Binds
    abstract fun bindGroupCallDirectory(impl: RoomGroupCallDirectory): GroupCallDirectory

    // --- settings / security ---
    @Binds
    abstract fun bindTwoStepGateway(impl: AccountTwoStepGateway): TwoStepVerificationGateway

    @Binds
    abstract fun bindPasskeyGateway(impl: AccountPasskeyGateway): PasskeyGateway

    @Binds
    abstract fun bindBackupRelyingParty(impl: BuildConfigRelyingParty): BackupRelyingParty

    companion object {
        @Provides
        fun provideCallLinks(http: AuthenticatedHttp, rooms: GroupCallRooms): CallLinks = CallLinks(http, rooms, BuildConfig.AETHER_RP_ID)

        @Provides
        @Singleton
        fun provideNetworkConfig(servers: ServerCodeStore): NetworkConfig {
            val own = servers.load()?.let(::PinnedServerTls)
            return NetworkConfig(
                apiBaseUrl = own?.baseUrl ?: BuildConfig.AETHER_API_URL,
                userAgent = "Aether-Android/${BuildConfig.VERSION_NAME}",
                stealthBridges = BuildConfig.AETHER_STEALTH_BRIDGES
                    .split(',', ' ', '\n', '\r', '\t')
                    .map(String::trim)
                    .filter(String::isNotEmpty),
                pinnedServer = own,
                maxPrivacy = servers.maxPrivacy,
            )
        }

        /** GIF search goes through the configured privacy proxy only; unset disables GIF search. */
        @Provides
        fun provideGifProxyConfig(): GifProxyConfig = GifProxyConfig { BuildConfig.AETHER_GIF_PROXY_URL.takeIf { it.isNotBlank() } }

        @Provides
        fun provideConnectivityManager(@ApplicationContext context: Context): ConnectivityManager =
            context.getSystemService(ConnectivityManager::class.java)

        @Provides
        @Singleton
        fun provideThemePreferences(@ApplicationContext context: Context, dispatchers: AetherDispatchers): ThemePreferencesRepository =
            ThemePreferencesRepository.create(context, CoroutineScope(SupervisorJob() + dispatchers.io))
    }
}
