package com.aether.core.webrtc.group

import com.aether.core.webrtc.net.CallNetworkProfile

/** A remote video publication in the room. */
data class VideoPublicationRef(val participantId: String, val trackSid: String, val screenShare: Boolean)

/** A tile currently on screen, in UI priority order (spotlight/pinned first). Size in physical pixels. */
data class TileViewport(val participantId: String, val widthPx: Int, val heightPx: Int, val screenShare: Boolean = false)

enum class TileQuality { LOW, MEDIUM, HIGH }

data class TileSubscription(val subscribed: Boolean, val quality: TileQuality, val widthPx: Int, val heightPx: Int) {
    /**
     * The size to ask the server for. It goes by this alone, so a tile that is to have no more than the small layer must
     * not be asked for in its size on the screen.
     */
    fun layerSize(): Pair<Int, Int> {
        val fit = if (quality == TileQuality.LOW && widthPx > 0 && heightPx > 0) {
            minOf(1.0, LOW_LONG / maxOf(widthPx, heightPx), LOW_SHORT / minOf(widthPx, heightPx))
        } else {
            1.0
        }
        return (widthPx * fit).toInt() to (heightPx * fit).toInt()
    }

    private companion object {
        const val LOW_LONG = 320.0
        const val LOW_SHORT = 180.0
    }
}

/**
 * Selective subscription for large rooms (Phase 153): only tiles that are on screen are subscribed, at the simulcast
 * layer that matches their size, within a per-network budget; everything else is unsubscribed so the SFU stops
 * forwarding it (and, with dynacast, publishers stop encoding layers nobody watches). Audio is always subscribed.
 */
object TileSubscriptionPlanner {
    private const val LOW_MAX_HEIGHT = 240
    private const val MEDIUM_MAX_HEIGHT = 540

    fun videoBudget(profile: CallNetworkProfile, audioOnlySaver: Boolean): Int = when {
        audioOnlySaver -> 0
        else -> when (profile) {
            CallNetworkProfile.OFFLINE, CallNetworkProfile.SURVIVAL_2G -> 0
            CallNetworkProfile.CONSTRAINED_3G -> 4
            CallNetworkProfile.STANDARD_4G -> 9
            CallNetworkProfile.UNLIMITED_WIFI -> 16
        }
    }

    fun qualityFor(heightPx: Int, screenShare: Boolean, profile: CallNetworkProfile): TileQuality {
        val bySize = when {
            screenShare -> TileQuality.HIGH
            heightPx <= LOW_MAX_HEIGHT -> TileQuality.LOW
            heightPx <= MEDIUM_MAX_HEIGHT -> TileQuality.MEDIUM
            else -> TileQuality.HIGH
        }
        val cap = when {
            profile != CallNetworkProfile.CONSTRAINED_3G -> TileQuality.HIGH
            // Text needs the size; the server goes down to the small layer by itself when the link carries no more.
            screenShare -> TileQuality.MEDIUM
            else -> TileQuality.LOW
        }
        return minOf(bySize, cap)
    }

    /** Plan keyed by track sid; publications without an entry in the result do not exist any more. */
    fun plan(
        publications: List<VideoPublicationRef>,
        visible: List<TileViewport>,
        profile: CallNetworkProfile,
        audioOnlySaver: Boolean = false,
        most: VideoBudget.Step = VideoBudget.Step.HIGH,
        /** Members who can send no more than the small layer. */
        sendingSmall: Set<String> = emptySet(),
    ): Map<String, TileSubscription> {
        var budget = minOf(videoBudget(profile, audioOnlySaver), most.tiles)
        val result = LinkedHashMap<String, TileSubscription>()
        // Screen shares outrank camera tiles: they are what everybody is looking at.
        val ordered = visible.sortedByDescending { it.screenShare }
        for (tile in ordered) {
            val pub = publications.firstOrNull {
                it.participantId == tile.participantId && it.screenShare == tile.screenShare && it.trackSid !in result
            } ?: continue
            if (budget <= 0) break
            budget--
            val most = if (tile.participantId in sendingSmall) TileQuality.LOW else most.quality
            val quality = minOf(qualityFor(tile.heightPx, tile.screenShare, profile), most)
            result[pub.trackSid] = TileSubscription(true, quality, tile.widthPx, tile.heightPx)
        }
        publications.forEach { pub ->
            if (pub.trackSid !in result) result[pub.trackSid] = TileSubscription(false, TileQuality.LOW, 0, 0)
        }
        return result
    }
}
