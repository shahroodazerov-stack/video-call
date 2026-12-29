package com.aether.core.network.heartbeat

import com.aether.core.network.nqe.LinkTransport
import com.aether.core.network.nqe.NetworkProfile

/**
 * Base keep-alive intervals (Phase 065): 25 s on Wi-Fi, 55 s on 3G/4G cellular, 110 s on 2G or while the device
 * dozes. Shorter intervals keep aggressive carrier NAT bindings alive; longer ones avoid radio wake-ups (each
 * cellular wake-up costs several seconds of high-power radio tail).
 */
object HeartbeatPolicy {
    const val WIFI_MILLIS = 25_000L
    const val CELLULAR_MILLIS = 55_000L
    const val SURVIVAL_OR_DOZE_MILLIS = 110_000L

    /** Never ping more often than this, whatever the NAT does. */
    const val MIN_MILLIS = 15_000L

    fun baseInterval(profile: NetworkProfile, transport: LinkTransport, dozing: Boolean): Long = when {
        dozing || profile == NetworkProfile.SURVIVAL_2G -> SURVIVAL_OR_DOZE_MILLIS
        transport == LinkTransport.WIFI || transport == LinkTransport.ETHERNET -> WIFI_MILLIS
        profile == NetworkProfile.UNLIMITED_WIFI -> WIFI_MILLIS
        else -> CELLULAR_MILLIS
    }

    /** A measured constrained path should not be probed while a large response can still be in flight. */
    fun relayInterval(base: Long, scarce: Boolean, rttMillis: Long): Long {
        if (!scarce) return base
        val budget = rttMillis.coerceIn(0L, SURVIVAL_OR_DOZE_MILLIS) * SETTLE_ROUND_TRIPS
        return maxOf(base, budget.coerceIn(CELLULAR_MILLIS, SURVIVAL_OR_DOZE_MILLIS))
    }

    /** Leave time for queued DATA and a return flight on the same ordered stream. */
    internal fun streamBudget(normal: Long, protocol: String, constrained: Boolean, visible: Boolean): Long =
        // The first ping can be queued before a fast path deteriorates. An
        // ordered repair can begin during that ping, before a new RTT exists.
        // Use one fixed foreground budget. Additional windows still require
        // inbound progress and the existing absolute deadline.
        if (visible && (protocol == "aether-relay-rs/2" || (constrained && protocol in orderedStreams))) {
            maxOf(normal, 2 * SURVIVAL_OR_DOZE_MILLIS)
        } else {
            normal
        }

    internal fun extendOnProgress(protocol: String, constrained: Boolean, visible: Boolean): Boolean =
        constrained && visible && protocol in dedicatedStreams

    private val dedicatedStreams = setOf("h3", "aether-relay/1", "aether-relay-rs/2")
    private val orderedStreams = dedicatedStreams + "WEBSOCKET"

    private const val SETTLE_ROUND_TRIPS = 4L

    /** How long to wait for a pong before declaring the connection dead. */
    fun pongTimeout(interval: Long): Long = (interval / 3).coerceIn(PONG_TIMEOUT_MIN, PONG_TIMEOUT_MAX)

    /**
     * An idle receiver can see a sudden path change before it has a slow request to measure.
     * Budget one survival interval up front for that probe. A prompt pong still returns immediately.
     */
    fun idleProbeBudget(interval: Long, foreground: Boolean): Long =
        if (foreground) SURVIVAL_OR_DOZE_MILLIS else pongTimeout(interval)

    private const val PONG_TIMEOUT_MIN = 8_000L
    private const val PONG_TIMEOUT_MAX = 20_000L
}

/**
 * NAT-timeout probing. Carrier NATs silently drop idle UDP/TCP mappings after anything from 30 s to 30 min. Per
 * network this learns the longest idle gap that survives:
 *  - when a connection dies after being idle for `d` (and the death was not explained by a lost network), the NAT
 *    limit is assumed to be ≤ `d`, and the interval drops to 80 % of it (never below [HeartbeatPolicy.MIN_MILLIS]);
 *  - after [growAfter] consecutive healthy idle periods the interval probes 10 % upwards again, capped by the base
 *    interval and by 90 % of the smallest idle gap known to kill the mapping.
 */
class NatTimeoutProber(private val growAfter: Int = 3) {
    private class Learned(var interval: Long, var killingIdle: Long?, var healthyStreak: Int = 0)

    private val lock = Any()
    private val perNetwork = HashMap<Long, Learned>()

    fun interval(networkId: Long, base: Long): Long = synchronized(lock) {
        val learned = perNetwork[networkId] ?: return base
        learned.interval.coerceAtMost(cap(learned, base))
    }

    /** A ping/pong after [idleMillis] of silence succeeded. */
    fun onHealthyIdle(networkId: Long, base: Long, idleMillis: Long) = synchronized(lock) {
        val learned = perNetwork[networkId] ?: return@synchronized
        if (idleMillis < learned.interval) return@synchronized
        learned.healthyStreak++
        if (learned.healthyStreak >= growAfter) {
            learned.healthyStreak = 0
            learned.interval = (learned.interval * GROWTH).toLong().coerceAtMost(cap(learned, base))
        }
    }

    /** The connection died after [idleMillis] without traffic on a network that is still up. */
    fun onIdleDeath(networkId: Long, base: Long, idleMillis: Long) = synchronized(lock) {
        if (idleMillis < HeartbeatPolicy.MIN_MILLIS) return@synchronized
        val learned = perNetwork.getOrPut(networkId) { Learned(base, null) }
        learned.killingIdle = minOf(learned.killingIdle ?: idleMillis, idleMillis)
        learned.interval = (idleMillis * SHRINK).toLong().coerceAtLeast(HeartbeatPolicy.MIN_MILLIS)
        learned.healthyStreak = 0
    }

    fun forget(networkId: Long) {
        synchronized(lock) { perNetwork.remove(networkId) }
    }

    private fun cap(learned: Learned, base: Long): Long {
        val nat = learned.killingIdle?.let { (it * SAFETY).toLong() } ?: base
        return minOf(base, nat).coerceAtLeast(HeartbeatPolicy.MIN_MILLIS)
    }

    private companion object {
        const val SHRINK = 0.8
        const val GROWTH = 1.1
        const val SAFETY = 0.9
    }
}
