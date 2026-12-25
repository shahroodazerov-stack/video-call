package com.aether.core.sync.runtime

import com.aether.core.common.log.SafeLogger
import com.aether.core.sync.chat.ExpirationScheduler
import com.aether.core.sync.chat.PendingMediaReleaser
import com.aether.core.sync.chat.PresenceRepository
import com.aether.core.sync.chat.ScheduledSendScheduler
import com.aether.core.sync.engine.SyncEngine
import com.aether.core.sync.location.LiveLocationRepository
import com.aether.core.sync.outbox.DeviceAddress
import com.aether.core.sync.outbox.OutboxProcessor
import com.aether.core.sync.prekey.SessionBootstrapper
import com.aether.core.sync.profile.ProfileSharing
import com.aether.core.sync.receipts.ReceiptProcessor
import com.aether.core.sync.recovery.MessageResender
import com.aether.core.sync.work.SyncWorkScheduler
import dagger.Lazy
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * The messaging machinery that must run for as long as the device is registered, besides the relay, sync engine and
 * outbox loop the app starts itself. Without it:
 *
 * - a first message to a contact never leaves: the outbox asks for sessions ([OutboxProcessor.sessionsNeeded]) and
 *   only [SessionBootstrapper] fetches the prekey bundles that create them;
 * - photos, videos and voice notes stay queued: [PendingMediaReleaser] hands them to the outbox once uploaded;
 * - typing and online indicators from others are never applied ([PresenceRepository.start]);
 * - our messages never get their second tick or turn blue ([ReceiptProcessor.start]);
 * - a contact who could not decrypt a message never gets it again ([MessageResender.start]);
 * - contacts never receive our name, about and photo ([ProfileSharing.start]);
 * - the background outbox flush is not armed while rows wait ([SyncWorkScheduler.watchOutbox]);
 * - a contact's newly linked device is never written to ([SessionBootstrapper.learn]);
 * - scheduled sends, disappearing-message deletions and live-location shares lose their timers after a process
 *   restart ([rearmTimers]).
 *
 * [start] launches everything into the registered session's scope and returns at once; it is cancelled on sign-out.
 */
@Singleton
class MessagingRuntime @Inject constructor(
    private val outbox: Lazy<OutboxProcessor>,
    private val bootstrapper: Lazy<SessionBootstrapper>,
    private val pendingMedia: Lazy<PendingMediaReleaser>,
    private val presence: Lazy<PresenceRepository>,
    private val work: Lazy<SyncWorkScheduler>,
    private val scheduledSends: Lazy<ScheduledSendScheduler>,
    private val expirations: Lazy<ExpirationScheduler>,
    private val liveLocations: Lazy<LiveLocationRepository>,
    private val profiles: Lazy<ProfileSharing>,
    private val receipts: Lazy<ReceiptProcessor>,
    private val resender: Lazy<MessageResender>,
    private val sync: Lazy<SyncEngine>,
) {
    fun start(scope: CoroutineScope) {
        // Subscribed before the outbox loop first drains: the request stream does not replay.
        val processor = outbox.get()
        bootstrapper.get().start(scope, processor.sessionsNeeded) { scope.launch { processor.expedite() } }
        pendingMedia.get().start(scope)
        presence.get().start(scope)
        profiles.get().start(scope)
        resender.get().start(scope)
        receipts.get().start(scope)
        work.get().watchOutbox(scope)
        scope.launch {
            sync.get().applied.collect { items ->
                step("the devices of senders") { bootstrapper.get().learn(items.map { DeviceAddress(it.senderUser, it.senderDevice) }) }
            }
        }
        scope.launch { rearmTimers() }
    }

    /**
     * Also for rows that did not come from this device's own actions (a restored backup). Each timer is re-armed on its
     * own: one that fails (a storage error) must not leave the others unarmed.
     */
    suspend fun rearmTimers() {
        step("scheduled sends") { scheduledSends.get().rearm() }
        step("message expirations") { expirations.get().rearm() }
        step("live location") { liveLocations.get().resume() }
    }

    private suspend fun step(what: String, block: suspend () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            SafeLogger.w(TAG, e) { "messaging runtime: $what failed" }
        }
    }

    private companion object {
        const val TAG = "MessagingRuntime"
    }
}
