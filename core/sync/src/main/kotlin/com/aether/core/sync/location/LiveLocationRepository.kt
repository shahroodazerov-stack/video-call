package com.aether.core.sync.location

import com.aether.core.common.id.Ulid
import com.aether.core.common.log.SafeLogger
import com.aether.core.common.result.runCatchingCancellable
import com.aether.core.common.time.Clock
import com.aether.core.database.dao.DbMetaDao
import com.aether.core.database.dao.MessageDao
import com.aether.core.database.entity.DbMetaEntity
import com.aether.core.database.model.OutboxKind
import com.aether.core.database.model.OutboxPriority
import com.aether.core.network.nqe.NetworkProfile
import com.aether.core.proto.WireIds.toByteString
import com.aether.core.proto.WireIds.toUlidOrNull
import com.aether.core.proto.wire.content
import com.aether.core.proto.wire.location
import com.aether.core.sync.chat.ChatAddressing
import com.aether.core.sync.chat.MessageRepository
import com.aether.core.sync.chat.OutgoingContent
import com.aether.core.sync.groups.ContentInterceptor
import com.aether.core.sync.inbound.Opened
import com.aether.core.sync.outbox.OutboxProcessor
import java.time.Instant
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/** One of our own live shares that is still running. Persisted so tracking resumes after process death. */
@Serializable
data class LiveShare(
    val chatId: String,
    val messageId: String,
    val untilMillis: Long,
    val seq: Int = 0,
    val lastLatitude: Double? = null,
    val lastLongitude: Double? = null,
    val lastSentMillis: Long? = null,
) {
    val until: Instant get() = Instant.ofEpochMilli(untilMillis)

    internal fun lastSent(): LocationFix? =
        if (lastLatitude != null && lastLongitude != null && lastSentMillis != null) {
            LocationFix(lastLatitude, lastLongitude, atMillis = lastSentMillis)
        } else {
            null
        }
}

/** Starts the background keeper of live shares (a location foreground service on device, nothing in unit tests). */
fun interface LiveLocationKeeper {
    fun onSharesChanged(active: Boolean)
}

/**
 * Phase 115 — static pins and E2EE live location.
 *
 * - A **pin** is an ordinary location message with an on-device rendered map thumbnail.
 * - A **live share** is a location message with `live_until`; the sender then sends small in-place updates
 *   (`Content.location.live_message_id` + increasing `live_seq`) through the normal sealed pipeline, throttled by
 *   [LiveLocationPolicy] for the current network profile and battery state. Recipients apply an update only if it
 *   comes from the original sender and is newer than what they have; a final update with `live = false` ends it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@Suppress("LongParameterList")
class LiveLocationRepository(
    private val messages: MessageRepository,
    private val messageDao: MessageDao,
    private val meta: DbMetaDao,
    private val outbox: OutboxProcessor,
    private val addressing: ChatAddressing,
    private val thumbnails: MapThumbnails,
    private val source: LocationSource,
    private val profile: StateFlow<NetworkProfile>,
    private val batteryLow: Flow<Boolean>,
    private val keeper: LiveLocationKeeper,
    private val clock: Clock,
    private val scope: CoroutineScope,
) {
    private val lock = Mutex()
    private val json = Json { ignoreUnknownKeys = true }
    private var tracking: Job? = null

    fun hasPermission(): Boolean = source.hasPermission()

    suspend fun currentFix(): LocationFix? = source.current()

    /** All of our running live shares (expired ones are filtered out). */
    fun observeShares(): Flow<List<LiveShare>> =
        meta.observeValue(KEY).map { raw -> decode(raw).filter { it.untilMillis > clock.nowMillis() } }

    fun observeShare(chatId: Ulid): Flow<LiveShare?> = observeShares().map { list -> list.firstOrNull { it.chatId == chatId.toString() } }

    suspend fun thumbnail(latitude: Double, longitude: Double, accuracyMeters: Float?): String? =
        thumbnails.render(latitude, longitude, accuracyMeters)

    /** Thumbnail for a received (or older) location message; rendered once and remembered on the row. */
    suspend fun thumbnailFor(messageId: Ulid): String? {
        val location = messageDao.location(messageId) ?: return null
        location.mapThumbnailPath?.takeIf { java.io.File(it).isFile }?.let { return it }
        val path = thumbnails.render(location.latitude, location.longitude, location.accuracyMeters) ?: return null
        messageDao.setMapThumbnail(messageId, path)
        return path
    }

    /** Sends a static pin at [fix] (the current position or a point the user picked). */
    suspend fun sendPin(chatId: Ulid, fix: LocationFix, label: String? = null, address: String? = null): Ulid {
        val path = thumbnails.render(fix.latitude, fix.longitude, fix.accuracyMeters)
        val content = OutgoingContent.Location(
            latitude = fix.latitude,
            longitude = fix.longitude,
            accuracyMeters = fix.accuracyMeters,
            label = label?.trim()?.ifEmpty { null },
            address = address,
            mapThumbnailPath = path,
        )
        return messages.send(chatId, content).messageId
    }

    /** Starts (or restarts) live sharing in [chatId] for [duration]. Returns null without a position fix. */
    suspend fun startLive(chatId: Ulid, duration: LiveDuration, fix: LocationFix? = null): Ulid? {
        val start = fix ?: source.current() ?: return null
        stopLive(chatId)
        val now = clock.nowMillis()
        val until = Instant.ofEpochMilli(now).plus(duration.duration)
        val path = thumbnails.render(start.latitude, start.longitude, start.accuracyMeters)
        val content = OutgoingContent.Location(start.latitude, start.longitude, start.accuracyMeters, null, null, until, path)
        val id = messages.send(chatId, content).messageId
        update { shares ->
            shares + LiveShare(chatId.toString(), id.toString(), until.toEpochMilli(), 0, start.latitude, start.longitude, now)
        }
        ensureTracking()
        return id
    }

    /** Ends our live share in [chatId] for everyone: the row stops locally and a final update goes out. */
    suspend fun stopLive(chatId: Ulid) {
        val share = shares().firstOrNull { it.chatId == chatId.toString() } ?: return
        finish(share)
    }

    /** Ends every running live share (the ongoing notification's "Stop sharing"). */
    suspend fun stopAll() {
        shares().forEach { finish(it) }
    }

    /** [stopAll] from a caller without a coroutine (a notification action); runs in the repository's scope. */
    fun requestStopAll() {
        scope.launch { stopAll() }
    }

    /** Re-arms tracking after process start if shares are still running. */
    suspend fun resume() {
        if (shares().isNotEmpty()) ensureTracking()
    }

    /** Applies one received fix to every running share that is due an update; expires finished ones. */
    suspend fun onFix(fix: LocationFix, cadence: LocationCadence) {
        val now = clock.nowMillis()
        shares().forEach { share ->
            when {
                share.untilMillis <= now -> finish(share)
                LiveLocationPolicy.shouldSend(share.lastSent(), fix.copy(atMillis = now), cadence) -> sendUpdate(share, fix, now)
            }
        }
    }

    /** An in-place update of a live share from another member. Consumed (true) whether applied or ignored. */
    internal suspend fun onUpdate(item: Opened.Decrypted, receivedAt: Instant): Boolean {
        apply(item, receivedAt)
        return true
    }

    private suspend fun apply(item: Opened.Decrypted, receivedAt: Instant) {
        val wire = item.content.location
        val messageId = runCatching { wire.liveMessageId.toUlidOrNull() }.getOrNull() ?: return
        val message = messageDao.get(messageId) ?: return
        if (message.senderUserId != item.senderUser) {
            SafeLogger.w(TAG) { "live location update from someone other than the sharer dropped" }
            return
        }
        val current = messageDao.location(messageId) ?: return
        val at = item.content.sentAt.takeIf { it > 0 }?.let(Instant::ofEpochMilli) ?: receivedAt
        if (!at.isAfter(current.updatedAt)) return
        if (!wire.live) {
            messageDao.stopLiveLocation(messageId, at)
            return
        }
        messageDao.updateLiveLocation(
            messageId = messageId,
            latitude = wire.latE7 / E7,
            longitude = wire.lonE7 / E7,
            accuracyMeters = wire.accuracyM.takeIf { it > 0 }?.toFloat(),
            headingDegrees = null,
            at = at,
        )
    }

    private suspend fun sendUpdate(share: LiveShare, fix: LocationFix, now: Long) {
        val chatId = Ulid.parseOrNull(share.chatId) ?: return
        val messageId = Ulid.parseOrNull(share.messageId) ?: return
        val at = Instant.ofEpochMilli(now)
        messageDao.updateLiveLocation(messageId, fix.latitude, fix.longitude, fix.accuracyMeters, fix.headingDegrees, at)
        val seq = share.seq + 1
        enqueue(chatId, messageId, fix, seq, share.untilMillis, live = true, now)
        update { list ->
            list.map {
                if (it.messageId != share.messageId) {
                    it
                } else {
                    it.copy(seq = seq, lastLatitude = fix.latitude, lastLongitude = fix.longitude, lastSentMillis = now)
                }
            }
        }
    }

    private suspend fun finish(share: LiveShare) {
        val chatId = Ulid.parseOrNull(share.chatId)
        val messageId = Ulid.parseOrNull(share.messageId)
        val now = clock.nowMillis()
        if (chatId != null && messageId != null) {
            messageDao.stopLiveLocation(messageId, Instant.ofEpochMilli(now))
            val last = share.lastSent() ?: LocationFix(0.0, 0.0, atMillis = now)
            enqueue(chatId, messageId, last, share.seq + 1, now, live = false, now)
        }
        update { list -> list.filterNot { it.messageId == share.messageId } }
    }

    private suspend fun enqueue(chatId: Ulid, messageId: Ulid, fix: LocationFix, seq: Int, until: Long, live: Boolean, now: Long) {
        val route = addressing.route(chatId)
        if (route.recipients.isEmpty()) return
        val body = content {
            location = location {
                latE7 = (fix.latitude * E7).roundToInt()
                lonE7 = (fix.longitude * E7).roundToInt()
                fix.accuracyMeters?.let { accuracyM = it.roundToInt().coerceAtLeast(0) }
                this.live = live
                liveSeq = seq
                liveUntil = until
                liveMessageId = messageId.toByteString()
            }
            sentAt = now
        }.toByteArray()
        outbox.enqueue(
            outbox.newOperation(
                kind = OutboxKind.EDIT,
                chatId = chatId,
                targetMessageId = messageId,
                recipients = route.recipients,
                content = body,
                groupId = route.groupId,
                priority = OutboxPriority.P2_RECEIPTS_AND_PRESENCE,
            ),
        )
    }

    private fun ensureTracking() {
        if (tracking?.isActive == true) return
        keeper.onSharesChanged(active = true)
        tracking = scope.launch {
            val cadences = combine(profile, batteryLow) { p, low -> LiveLocationPolicy.cadence(p, low) }.distinctUntilChanged()
            val active = observeShares().map { it.isNotEmpty() }.distinctUntilChanged()
            combine(active, cadences) { running, cadence -> if (running) cadence else null }
                .distinctUntilChanged()
                .flatMapLatest { cadence -> cadence?.let { c -> source.updates(c).map { it to c } } ?: emptyFlow() }
                .collect { (fix, cadence) ->
                    runCatchingCancellable { onFix(fix, cadence) }.onFailure { SafeLogger.w(TAG, it) { "live location update failed" } }
                }
        }
        // One watcher per tracking run: it ends with the run instead of piling up across start/stop cycles.
        scope.launch {
            observeShares().first { it.isEmpty() }
            keeper.onSharesChanged(active = false)
            tracking?.cancel()
            tracking = null
        }
    }

    private suspend fun shares(): List<LiveShare> = decode(meta.get(KEY)?.value)

    private suspend fun update(change: (List<LiveShare>) -> List<LiveShare>) = lock.withLock {
        val next = change(shares())
        meta.put(DbMetaEntity(KEY, json.encodeToString(SERIALIZER, next), Instant.ofEpochMilli(clock.nowMillis())))
    }

    private fun decode(raw: String?): List<LiveShare> =
        raw?.let { runCatching { json.decodeFromString(SERIALIZER, it) }.getOrNull() }.orEmpty()

    companion object {
        private const val TAG = "LiveLocation"
        private const val KEY = "location.live"
        private const val E7 = 10_000_000.0
        private val SERIALIZER = ListSerializer(LiveShare.serializer())
    }
}

/** Routes in-place live-location updates to [LiveLocationRepository] instead of creating new bubbles. */
class LiveLocationInterceptor(private val repository: LiveLocationRepository) : ContentInterceptor {
    override suspend fun intercept(item: Opened.Decrypted, receivedAt: Instant): Boolean? =
        if (item.content.hasLocation() && !item.content.location.liveMessageId.isEmpty) repository.onUpdate(item, receivedAt) else null
}
