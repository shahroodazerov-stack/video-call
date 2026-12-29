package com.aether.core.sync.mesh

import com.aether.core.common.id.Ulid

/**
 * Carrier-oblivious Delay-Tolerant Networking (DTN) bundle carried over offline Bluetooth / Wi-Fi Direct hops
 * during total RF/IP blackouts.
 *
 * The payload [encryptedEnvelope] is an already-sealed `EncryptedMessage` (Double Ratchet or Sealed Sender);
 * intermediate carriers hold no keys and can neither read the message nor identify the original sender.
 */
class DtnBundle(
    val bundleId: Ulid,
    val recipientUser: Ulid,
    val recipientDevice: Int,
    val expiresAtMillis: Long,
    val hopCount: Int,
    val maxHops: Int,
    val encryptedEnvelope: ByteArray,
) {
    /** Returns a copy incremented by one hop if further forwarding is permitted, else null. */
    fun nextHop(): DtnBundle? = if (hopCount + 1 < maxHops) {
        DtnBundle(
            bundleId = bundleId,
            recipientUser = recipientUser,
            recipientDevice = recipientDevice,
            expiresAtMillis = expiresAtMillis,
            hopCount = hopCount + 1,
            maxHops = maxHops,
            encryptedEnvelope = encryptedEnvelope,
        )
    } else {
        null
    }
}

/**
 * Bounded, loop-free store-and-forward queue for multi-hop DTN bundles.
 *
 * Enforces strict count, per-bundle, and aggregate byte caps with FIFO eviction so hostile or busy carriers
 * cannot exhaust storage, and tracks recently seen `bundleId`s to prevent routing loops.
 */
class DtnStore(
    private val maxBundles: Int = MAX_BUNDLES,
    private val maxTotalBytes: Int = MAX_TOTAL_BYTES,
    private val maxBundleBytes: Int = MAX_BUNDLE_BYTES,
    private val maxSeenIds: Int = MAX_SEEN_IDS,
) {
    private val lock = Any()
    private val entries = LinkedHashMap<Ulid, StoredBundle>()
    private val seen = LinkedHashSet<Ulid>()
    private var totalBytes = 0

    /** Admits [bundle] for store-and-forward if valid, unexpired, under hop limit, and not already seen. */
    fun admit(bundle: DtnBundle, nowMillis: Long): Boolean = synchronized(lock) {
        evictExpiredLocked(nowMillis)
        val payloadSize = bundle.encryptedEnvelope.size
        val invalidShape = payloadSize == 0 || payloadSize > maxBundleBytes || payloadSize > maxTotalBytes
        val expired = bundle.expiresAtMillis in 1L..nowMillis
        val exhaustedHops = bundle.maxHops <= 0 || bundle.hopCount < 0 || bundle.hopCount >= bundle.maxHops
        if (invalidShape || expired || exhaustedHops || bundle.bundleId in seen) {
            return@synchronized false
        }
        while (entries.size >= maxBundles || totalBytes + payloadSize > maxTotalBytes) {
            val oldest = entries.entries.firstOrNull() ?: return@synchronized false
            entries.remove(oldest.key)
            totalBytes -= oldest.value.bundle.encryptedEnvelope.size
        }
        entries[bundle.bundleId] = StoredBundle(bundle)
        totalBytes += payloadSize
        recordSeenLocked(bundle.bundleId)
        true
    }

    /** Records that [bundleId] was delivered to this device so duplicates are never re-processed or re-stored. */
    fun markDeliveredLocally(bundleId: Ulid) = synchronized(lock) {
        entries.remove(bundleId)?.let { removed ->
            totalBytes -= removed.bundle.encryptedEnvelope.size
        }
        recordSeenLocked(bundleId)
    }

    fun isSeen(bundleId: Ulid): Boolean = synchronized(lock) { bundleId in seen }

    /** Non-expired bundles that have not yet been forwarded to [endpointId]. */
    fun bundlesForPeer(endpointId: String, nowMillis: Long): List<DtnBundle> = synchronized(lock) {
        evictExpiredLocked(nowMillis)
        entries.values
            .filter { endpointId !in it.sentTo }
            .map { it.bundle }
    }

    fun markSentTo(bundleId: Ulid, endpointId: String) = synchronized(lock) {
        entries[bundleId]?.sentTo?.add(endpointId)
    }

    fun size(): Int = synchronized(lock) { entries.size }

    fun totalBytes(): Int = synchronized(lock) { totalBytes }

    fun clear() = synchronized(lock) {
        entries.clear()
        seen.clear()
        totalBytes = 0
    }

    /**
     * Drains carried bundles to the WAN gateway once a carrier regains stealth/internet connectivity.
     * Removes each bundle for which [submitter] returns true; returns the number of drained bundles.
     */
    suspend fun drainToWan(nowMillis: Long, submitter: suspend (DtnBundle) -> Boolean): Int {
        val snapshot = synchronized(lock) {
            evictExpiredLocked(nowMillis)
            entries.values.map { it.bundle }
        }
        var drained = 0
        for (bundle in snapshot) {
            if (submitter(bundle)) {
                synchronized(lock) {
                    entries.remove(bundle.bundleId)?.let { removed ->
                        totalBytes -= removed.bundle.encryptedEnvelope.size
                    }
                }
                drained++
            }
        }
        return drained
    }

    private fun evictExpiredLocked(nowMillis: Long) {
        val it = entries.entries.iterator()
        while (it.hasNext()) {
            val item = it.next().value
            if (item.bundle.expiresAtMillis in 1L..nowMillis) {
                totalBytes -= item.bundle.encryptedEnvelope.size
                it.remove()
            }
        }
    }

    private fun recordSeenLocked(bundleId: Ulid) {
        if (seen.add(bundleId) && seen.size > maxSeenIds) {
            val first = seen.iterator().next()
            seen.remove(first)
        }
    }

    private class StoredBundle(val bundle: DtnBundle) {
        val sentTo = HashSet<String>()
    }

    companion object {
        const val MAX_BUNDLES = 128
        const val MAX_TOTAL_BYTES = 512 * 1024
        const val MAX_BUNDLE_BYTES = 24 * 1024
        const val DEFAULT_MAX_HOPS = 4
        const val MAX_SEEN_IDS = 512
    }
}
