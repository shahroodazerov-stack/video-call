package com.aether.app.startup

import android.content.Context
import androidx.work.WorkManager
import com.aether.app.net.StealthKeepaliveService
import com.aether.app.platform.PlatformSurfaces
import com.aether.core.common.dispatchers.AetherDispatchers
import com.aether.core.common.log.SafeLogger
import com.aether.core.common.memory.MemoryTrimRegistry
import com.aether.core.common.time.Clock
import com.aether.core.crypto.identity.IdentityStore
import com.aether.core.crypto.prekey.PreKeyReplenishWorker
import com.aether.core.database.AetherDatabaseMemory
import com.aether.core.database.dao.ChatDao
import com.aether.core.database.prefs.NotificationPreferencesRepository
import com.aether.core.database.prefs.StealthPreferences
import com.aether.core.database.prefs.StealthPreferencesRepository
import com.aether.core.media.autodownload.IncomingMediaWatcher
import com.aether.core.media.cache.MediaCacheManager
import com.aether.core.network.heartbeat.AndroidDozeMonitor
import com.aether.core.network.http.HttpRttProbe
import com.aether.core.network.nqe.ActiveRttProber
import com.aether.core.network.nqe.ConnectivityMonitor
import com.aether.core.network.nqe.NetworkQualityEstimator
import com.aether.core.network.relay.AppVisibility
import com.aether.core.network.relay.RelayClient
import com.aether.core.network.scheduler.CallActivity
import com.aether.core.network.scheduler.PriorityFrameScheduler
import com.aether.core.network.stealth.BridgePool
import com.aether.core.sync.account.AccountManager
import com.aether.core.sync.account.AccountState
import com.aether.core.sync.chat.IdentityChangePolicy
import com.aether.core.sync.engine.ReattachCoordinator
import com.aether.core.sync.engine.SyncEngine
import com.aether.core.sync.metering.BandwidthRecorder
import com.aether.core.sync.outbox.OutboxProcessor
import com.aether.core.sync.push.NotificationDispatcher
import com.aether.core.sync.push.PushManager
import com.aether.core.sync.runtime.MessagingRuntime
import com.aether.core.sync.stories.StoryRuntime
import com.aether.core.sync.transparency.KeyTransparencyMonitor
import com.aether.core.sync.work.SyncWorkScheduler
import com.aether.core.webrtc.session.CallManager
import com.aether.feature.settings.notifications.NotificationChannelManager
import com.aether.feature.settings.security.SecurityAuditLogProvider
import dagger.Lazy
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Process-lifetime orchestration of the offline-first engine. Network sensing runs always; everything that talks to
 * the gateway (relay connection, sync, outbox, push registration, call signaling, periodic work) runs only while the
 * device is registered and is torn down on sign-out (the per-session scope is cancelled by `collectLatest`).
 */
@Singleton
@Suppress("LongParameterList")
class AppRuntime @Inject constructor(
    @ApplicationContext private val context: Context,
    private val dispatchers: AetherDispatchers,
    private val clock: Clock,
    private val accounts: AccountManager,
    private val connectivity: ConnectivityMonitor,
    private val estimator: NetworkQualityEstimator,
    private val rttProbe: HttpRttProbe,
    private val visibility: AppVisibility,
    private val bandwidth: BandwidthRecorder,
    private val relay: Lazy<RelayClient>,
    private val scheduler: Lazy<PriorityFrameScheduler>,
    private val sync: Lazy<SyncEngine>,
    private val reattach: Lazy<ReattachCoordinator>,
    private val outbox: Lazy<OutboxProcessor>,
    private val push: Lazy<PushManager>,
    private val notifications: Lazy<NotificationDispatcher>,
    private val calls: Lazy<CallManager>,
    private val callActivity: CallActivity,
    private val stories: Lazy<StoryRuntime>,
    private val workScheduler: Lazy<SyncWorkScheduler>,
    private val channels: NotificationChannelManager,
    private val notificationPreferences: NotificationPreferencesRepository,
    private val stealthPreferences: StealthPreferencesRepository,
    private val bridgePool: BridgePool,
    private val chats: ChatDao,
    private val platformSurfaces: Lazy<PlatformSurfaces>,
    private val transparency: Lazy<KeyTransparencyMonitor>,
    private val auditLog: Lazy<SecurityAuditLogProvider>,
    private val identities: Lazy<IdentityStore>,
    private val identityChanges: Lazy<IdentityChangePolicy>,
    private val messaging: Lazy<MessagingRuntime>,
    private val doze: AndroidDozeMonitor,
    private val autoDownloads: Lazy<IncomingMediaWatcher>,
    private val mediaCache: Lazy<MediaCacheManager>,
) {
    fun start(scope: CoroutineScope) {
        connectivity.start()
        doze.start()
        estimator.start(scope)
        // A process started without a screen (restart, update, push) has nobody else to read the account record,
        // and until it is read nothing connects and no call can ring.
        scope.launch(dispatchers.io) { accounts.load() }
        scope.launch(dispatchers.io) { keepStealthPreferencesInSync() }
        scope.launch(dispatchers.io) { keepStealthKeepaliveInSync() }
        // A registered session already measures relay replies and idle pongs. A separate
        // health check would open another TLS connection during cold start and recovery.
        // Calls also need path observations while the relay migrates to a new network.
        val probeAllowed = combine(visibility.foreground, accounts.state, callActivity.active) { visible, account, calling ->
            visible && !bridgePool.stealthEnabled && (calling || account is AccountState.Unregistered)
        }
        ActiveRttProber(estimator, rttProbe, clock).start(scope, probeAllowed)
        bandwidth.start(scope)
        scope.launch(dispatchers.io) { keepNotificationChannelsInSync() }
        scope.launch(dispatchers.io) {
            visibility.foreground.first { it }
            sweepMediaLeftovers()
        }
        scope.launch(dispatchers.io) { accounts.eraseIfRemoved() }
        scope.launch {
            accounts.state
                .map { it is AccountState.Registered }
                .distinctUntilChanged()
                .collectLatest { registered -> if (registered) runRegisteredSession() }
        }
    }

    private suspend fun keepStealthPreferencesInSync() {
        stealthPreferences.preferences.collect { prefs ->
            val eco = MemoryTrimCoordinator.resolveEcoActive(context, prefs)
            AetherDatabaseMemory.ecoBudgetEnabled = eco
            MemoryTrimRegistry.setEcoMode(eco)
            applyStealthPreferences(bridgePool, prefs)
        }
    }

    private suspend fun keepStealthKeepaliveInSync() {
        val registeredFlow = accounts.state.map { it is AccountState.Registered }.distinctUntilChanged()
        combine(stealthPreferences.preferences, registeredFlow) { prefs, registered ->
            registered && prefs.foregroundKeepalive
        }.distinctUntilChanged().collect { shouldKeepAlive ->
            if (shouldKeepAlive) {
                StealthKeepaliveService.start(context)
            } else {
                StealthKeepaliveService.stop(context)
            }
        }
    }

    private suspend fun sweepMediaLeftovers() {
        try {
            mediaCache.get().sweep()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            SafeLogger.w(TAG, e) { "could not clear leftover media files" }
        }
    }

    private suspend fun runRegisteredSession() = coroutineScope {
        SafeLogger.i(TAG) { "account registered: starting relay, sync, call signaling and stories" }
        // Subscribed before sync starts: the change stream does not replay, and sync is what reveals new keys.
        launch(dispatchers.io, start = CoroutineStart.UNDISPATCHED) { recordIdentityChanges() }
        // Listening before anything can deliver: a push may have started this process just to announce one message.
        notifications.get().start(this)
        relay.get().start(this)
        scheduler.get().start(this)
        sync.get().start(this)
        reattach.get().start(this) { estimator.scarce() }
        // Session bootstrap, media release, presence, the background flush and timers; before the outbox loop drains.
        messaging.get().start(this)
        autoDownloads.get().start(this)
        outbox.get().start(this)
        push.get().start(this)
        calls.get().start()
        platformSurfaces.get().start(this)
        launch(dispatchers.io) { schedulePeriodicWork() }
        launch(dispatchers.default) { publishPendingPreKeys() }
        launch(dispatchers.io) { recordKeyTransparencyChecks() }
        // Defer non-urgent foreground-only engines (stories & KT gossip) until the user opens the UI so
        // push wakeups and background stealth keepalive do not hydrate extra tables or run extra gossip.
        launch(dispatchers.io) {
            visibility.foreground.first { it }
            stories.get().start(this@coroutineScope)
            transparency.get().runGossip()
        }
    }

    /** Every key-transparency verdict goes to the tamper-evident security audit log (Settings → Security). */
    private suspend fun recordKeyTransparencyChecks() {
        transparency.get().checks.collect { check ->
            try {
                auditLog.get().get().recordKtResult(check.user, check.result)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                SafeLogger.w(TAG, e) { "could not record a key-transparency result" }
            }
        }
    }

    /**
     * A peer's replaced identity key is handled per the Security settings (chat notice, send hold) and always becomes an
     * entry in the security audit log (Settings → Security counts them).
     */
    private suspend fun recordIdentityChanges() {
        identities.get().identityChanges.collect { change ->
            try {
                identityChanges.get().handle(change)
                auditLog.get().get().recordIdentityChange(change)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                SafeLogger.w(TAG, e) { "could not record an identity change" }
            }
        }
    }

    private fun schedulePeriodicWork() {
        val work = WorkManager.getInstance(context)
        PreKeyReplenishWorker.schedulePeriodic(work)
        workScheduler.get().schedulePeriodic()
        workScheduler.get().scheduleMessageFetch(pushAvailable = push.get().active() != null)
    }

    private suspend fun publishPendingPreKeys() {
        try {
            accounts.publishPreKeysIfNeeded()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            SafeLogger.w(TAG, e) { "initial prekey upload still pending; the periodic worker retries" }
        }
    }

    /**
     * Android channels follow the stored notification preferences. Skips observing the entire chat list
     * when no per-chat custom channels are configured, and deduplicates title maps via `distinctUntilChanged`
     * so ordinary message arrivals and unread-counter updates never trigger redundant `NotificationManager` IPC.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun keepNotificationChannelsInSync() {
        notificationPreferences.preferences
            .distinctUntilChanged()
            .flatMapLatest { prefs ->
                val customIds = prefs.chats.keys
                if (customIds.isEmpty()) {
                    flowOf(prefs to emptyMap<String, String>())
                } else {
                    chats.observeChatList(archived = false, includeLocked = false)
                        .map { list ->
                            list.mapNotNull { item ->
                                if (item.chat.id.value !in customIds) return@mapNotNull null
                                val title = item.chat.title ?: item.group?.name ?: item.channel?.name ?: item.peer?.displayName
                                title?.takeIf { it.isNotBlank() }?.let { item.chat.id.value to it }
                            }.toMap()
                        }
                        .distinctUntilChanged()
                        .map { titles -> prefs to titles }
                }
            }
            .distinctUntilChanged()
            .collect { (prefs, chatTitles) ->
                channels.sync(prefs, chatTitles)
            }
    }

    companion object {
        private const val TAG = "AppRuntime"

        /**
         * Synchronizes persisted [StealthPreferences] into [BridgePool]:
         * - Imports configured bridge URIs first so availability is known immediately.
         * - Always enables 320 b/s compact low-bandwidth framing and sealed sender when requested,
         *   even when no edge bridges are configured (allowing direct local/LAN servers and E2E tests).
         * - Engages fail-closed stealth bridge tunneling and Iran blackout mode only when at least one
         *   bridge is present in the pool.
         */
        internal fun applyStealthPreferences(bridgePool: BridgePool, prefs: StealthPreferences) {
            prefs.bridgeUris.forEach { uri ->
                runCatching { bridgePool.importBridgeUri(uri) }
            }
            bridgePool.setCompactLowBandwidthEnabled(prefs.iranBlackoutMode || prefs.stealthEnabled)
            bridgePool.setUnauthenticatedSealedSender(prefs.unauthenticatedSealedSender)
            val hasBridges = bridgePool.state.value.bridges.isNotEmpty()
            if (hasBridges) {
                bridgePool.setIranBlackoutMode(prefs.iranBlackoutMode)
                bridgePool.setStealthEnabled(prefs.stealthEnabled || prefs.iranBlackoutMode)
            } else {
                bridgePool.setIranBlackoutMode(false)
                bridgePool.setStealthEnabled(false)
            }
            bridgePool.setForegroundKeepalive(prefs.foregroundKeepalive)
        }
    }
}
