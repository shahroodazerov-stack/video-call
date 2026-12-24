package com.aether.core.sync.prekey

import com.aether.core.common.id.Ulid
import com.aether.core.common.log.SafeLogger
import com.aether.core.common.time.Clock
import com.aether.core.crypto.CryptoException
import com.aether.core.crypto.identity.IdentityKey
import com.aether.core.crypto.identity.ProtocolAddress
import com.aether.core.crypto.session.SessionManager
import com.aether.core.database.dao.DeviceDao
import com.aether.core.database.dao.UserDao
import com.aether.core.database.entity.DeviceEntity
import com.aether.core.database.model.toImmutableBytes
import com.aether.core.network.http.ApiException
import com.aether.core.sync.outbox.DeviceAddress
import com.aether.core.sync.transparency.KeyTransparencyMonitor
import java.io.IOException
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch

/**
 * Closes the loop between the outbox and the key server: when sealing reports devices without a ratchet session
 * (`OutboxProcessor.sessionsNeeded`), their prekey bundles are fetched, converted ([toSessionBundle]) and run through
 * PQXDH; newly discovered devices of known users are recorded in the device directory. [onEstablished] then wakes
 * the outbox so the held messages go out.
 *
 * With [transparency], the identity key trusted for new sessions is checked against the gateway's key-transparency
 * log (advisory: the result is reported, the session stays).
 *
 * A device (or a whole account, for [DeviceAddress.ALL_DEVICES]) whose bundle could not be fetched or used is not asked
 * for again for [retryAfterMillis]: the outbox retries with backoff and must not turn into a fetch storm that drains
 * the recipient's one-time prekeys. A gateway that throttles the fetch (429 with `Retry-After`) extends that wait.
 */
class SessionBootstrapper(
    private val bundles: PreKeyBundleSource,
    private val sessions: SessionManager,
    private val users: UserDao,
    private val devices: DeviceDao,
    private val clock: Clock,
    private val retryAfterMillis: Long = DEFAULT_RETRY_AFTER_MS,
    private val transparency: KeyTransparencyMonitor? = null,
) {
    private val blockedUntil = ConcurrentHashMap<DeviceAddress, Long>()
    private val refreshedAt = ConcurrentHashMap<DeviceAddress, Long>()
    private val countedAt = ConcurrentHashMap<String, Long>()

    /** Look-ups in a row that did not find the device the relay counts. */
    private val misses = ConcurrentHashMap<String, Int>()

    /** Devices the gateway answered for without giving usable prekeys, and until when that is believed. */
    private val unusableUntil = ConcurrentHashMap<DeviceAddress, Long>()

    /**
     * No session can be made with [device] at present: its account is gone, or its prekeys are missing or refused. What
     * is meant for others as well must not wait for it. A failed or throttled fetch does not count: that passes.
     */
    fun isUnreachable(device: DeviceAddress): Boolean = (unusableUntil[device] ?: 0L) > clock.nowMillis()

    /** Serves [needs] (normally `OutboxProcessor.sessionsNeeded`) until [scope] ends. */
    fun start(scope: CoroutineScope, needs: Flow<List<DeviceAddress>>, onEstablished: () -> Unit): Job = scope.launch {
        needs.collect { wanted ->
            if (establish(wanted) > 0) onEstablished()
        }
    }

    /** Looks the account of each of [senders] up again when it wrote from a device we did not know it had. */
    suspend fun learn(senders: Collection<DeviceAddress>) {
        val unknown = senders.distinct().filter { sender ->
            val known = devices.activeDevices(sender.userId)
            known.isNotEmpty() && known.none { it.deviceId == sender.deviceId }
        }
        if (unknown.isNotEmpty()) establish(unknown.map { DeviceAddress(it.userId, DeviceAddress.ALL_DEVICES) })
    }

    /**
     * The relay counts [count] devices for [userId]. When we know fewer, the account is looked up again; returns the
     * devices found that way, ready to be sent to. A device that is just being linked publishes its prekeys a moment
     * after it is counted, so the first [EARLY_LOOKUPS] misses do not count; after them the account is asked for at most
     * once per [retryAfterMillis], because a device whose prekeys are unusable is counted but never found.
     */
    suspend fun discover(userId: String, count: Int): List<DeviceAddress> {
        val known = devices.activeDevices(userId).map { it.deviceId }.toSet()
        val now = clock.nowMillis()
        if (count <= known.size) {
            misses.remove(userId)
            return emptyList()
        }
        val missed = misses[userId] ?: 0
        if (missed >= EARLY_LOOKUPS && now - (countedAt[userId] ?: Long.MIN_VALUE / 2) < retryAfterMillis) return emptyList()
        countedAt[userId] = now
        establish(listOf(DeviceAddress(userId, DeviceAddress.ALL_DEVICES)))
        val found = devices.activeDevices(userId).filter { it.deviceId !in known }.map { DeviceAddress(userId, it.deviceId) }
        misses[userId] = if (found.isEmpty()) missed + 1 else 0
        return found
    }

    /** Establishes sessions with [wanted]; returns how many new sessions were created. */
    suspend fun establish(wanted: List<DeviceAddress>): Int {
        var created = 0
        val now = clock.nowMillis()
        wanted.distinct().filter { (blockedUntil[it] ?: 0L) <= now }.groupBy { it.userId }.forEach { (user, addresses) ->
            created += try {
                establishFor(user, addresses)
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                // A throttled fetch (429) names its own wait: asking sooner only gets refused again.
                val wait = maxOf(retryAfterMillis, (e as? ApiException)?.retryAfterMillis ?: 0L)
                addresses.forEach { block(it, wait) }
                SafeLogger.w(TAG, e) { "prekey bundle fetch failed for ${addresses.size} device(s)" }
                0
            }
        }
        return created
    }

    /**
     * Replaces the session with [device], which reported that it cannot read our messages, with a fresh one from its
     * published prekeys. A device is served once per [REFRESH_INTERVAL_MS]: each time spends one of its one-time
     * prekeys, and a session that new is not what is broken. Returns true when the session is fresh.
     * @throws IOException when the prekeys could not be fetched; the caller retries.
     */
    suspend fun refresh(device: DeviceAddress): Boolean {
        val now = clock.nowMillis()
        refreshedAt[device]?.let { if (now - it < REFRESH_INTERVAL_MS) return true }
        val user = Ulid.parseOrNull(device.userId) ?: return false
        val wire = bundles.fetchBundles(user, device.deviceId).firstOrNull { it.deviceId == device.deviceId } ?: return false
        return try {
            val bundle = wire.toSessionBundle()
            sessions.processPreKeyBundle(ProtocolAddress(device.userId, device.deviceId), bundle)
            refreshedAt[device] = now
            blockedUntil.remove(device)
            unusableUntil.remove(device)
            transparency?.check(device.userId, bundle.identityKey)
            true
        } catch (e: UnusablePreKeyBundleException) {
            SafeLogger.w(TAG, e) { "session not refreshed" }
            false
        } catch (e: CryptoException) {
            // Also an identity that changed and awaits the user's approval: until then nothing goes to that device.
            SafeLogger.w(TAG, e) { "session not refreshed" }
            false
        }
    }

    private suspend fun establishFor(user: String, addresses: List<DeviceAddress>): Int {
        val ulid = Ulid.parseOrNull(user) ?: return 0
        val all = addresses.any { it.deviceId == DeviceAddress.ALL_DEVICES }
        val fetched = if (all) {
            bundles.fetchBundles(ulid, null)
        } else {
            addresses.flatMap { bundles.fetchBundles(ulid, it.deviceId) }
        }
        if (fetched.isEmpty()) {
            addresses.forEach { unusable(it) }
            SafeLogger.i(TAG) { "no published prekeys for ${addresses.size} requested device(s)" }
            return 0
        }
        val known = users.get(user) != null
        var created = 0
        var trusted: IdentityKey? = null
        for (wire in fetched) {
            val device = wire.deviceId
            if (device !in 1..ProtocolAddress.MAX_DEVICE_ID) continue
            val target = DeviceAddress(user, device)
            try {
                val bundle = wire.toSessionBundle()
                if (known && devices.get(user, device)?.takeIf { it.revokedAt == null } == null) {
                    devices.upsert(
                        DeviceEntity(
                            userId = user,
                            deviceId = device,
                            registrationId = bundle.registrationId,
                            identityKey = bundle.identityKey.serialize().toImmutableBytes(),
                            linkedAt = Instant.ofEpochMilli(clock.nowMillis()),
                        ),
                    )
                }
                val address = ProtocolAddress(user, device)
                if (!sessions.hasSession(address)) {
                    sessions.processPreKeyBundle(address, bundle)
                    created++
                    trusted = bundle.identityKey
                }
                blockedUntil.remove(target)
                unusableUntil.remove(target)
            } catch (e: UnusablePreKeyBundleException) {
                unusable(target)
                SafeLogger.w(TAG, e) { "unusable prekey bundle for device $device" }
            } catch (e: CryptoException) {
                unusable(target)
                SafeLogger.w(TAG, e) { "PQXDH with device $device failed: ${e.javaClass.simpleName}" }
            }
        }
        if (all) {
            val everyone = DeviceAddress(user, DeviceAddress.ALL_DEVICES)
            blockedUntil.remove(everyone)
            unusableUntil.remove(everyone)
        }
        // The identity just trusted for new sessions must be the one the key-transparency log publishes.
        trusted?.let { transparency?.check(user, it) }
        return created
    }

    private fun block(address: DeviceAddress, wait: Long = retryAfterMillis) {
        blockedUntil[address] = clock.nowMillis() + wait
    }

    private fun unusable(address: DeviceAddress) {
        block(address)
        // Outlives the block, so that it is still believed while the next fetch is under way.
        unusableUntil[address] = clock.nowMillis() + 2 * retryAfterMillis
    }

    companion object {
        const val DEFAULT_RETRY_AFTER_MS = 60_000L
        const val EARLY_LOOKUPS = 3
        const val REFRESH_INTERVAL_MS = 10 * 60_000L
        private const val TAG = "SessionBootstrap"
    }
}
