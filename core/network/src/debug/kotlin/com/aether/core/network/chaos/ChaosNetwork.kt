package com.aether.core.network.chaos

import java.util.Random
import kotlin.math.max
import kotlin.math.min
import kotlinx.coroutines.delay

/** Periodic "airplane mode" flaps: the link is up for [upMillis], then down for [downMillis], repeating. */
data class FlapSchedule(val upMillis: Long, val downMillis: Long) {
    init {
        require(upMillis > 0 && downMillis > 0)
    }

    fun isDown(virtualMillis: Double): Boolean = virtualMillis % (upMillis + downMillis) >= upMillis
}

/**
 * Phase 078 — one simulated radio link. All delays are virtual milliseconds; [timeScale] maps them onto real time
 * (0.05 = twenty times faster, for tests). Randomness comes only from [seed], so a run is reproducible.
 */
data class ChaosConfig(
    val upKbps: Int,
    val downKbps: Int,
    /** One-way propagation latency added to every delivery. */
    val latencyMillis: Long,
    val jitterMillis: Long = 0,
    /** Probability that a transmission is lost; like TCP it is retransmitted after an RTO (head-of-line blocking). */
    val lossRate: Double = 0.0,
    /** Probability, per frame or HTTP call, that the connection is reset (`ECONNRESET`). */
    val resetRate: Double = 0.0,
    val flaps: FlapSchedule? = null,
    val seed: Long = DEFAULT_SEED,
    val timeScale: Double = 1.0,
) {
    init {
        require(upKbps >= 0 && downKbps >= 0 && latencyMillis >= 0 && jitterMillis >= 0)
        require(lossRate in 0.0..MAX_LOSS && resetRate in 0.0..1.0 && timeScale > 0)
    }

    fun withLoss(rate: Double) = copy(lossRate = rate)

    fun withResets(rate: Double) = copy(resetRate = rate)

    fun withFlaps(schedule: FlapSchedule) = copy(flaps = schedule)

    fun withLatency(millis: Long) = copy(latencyMillis = millis)

    fun scaled(timeScale: Double) = copy(timeScale = timeScale)

    fun seeded(seed: Long) = copy(seed = seed)

    companion object {
        const val DEFAULT_SEED = 0x2A3E_7E57L
        private const val MAX_LOSS = 0.9

        /** GPRS/EDGE: 32 kbps, 400 ms one-way. */
        val EDGE_2G = ChaosConfig(upKbps = 32, downKbps = 32, latencyMillis = 400, jitterMillis = 150)

        /** UMTS: 150 kbps, 150 ms one-way. */
        val UMTS_3G = ChaosConfig(upKbps = 150, downKbps = 150, latencyMillis = 150, jitterMillis = 50)

        /** Geostationary-satellite class latency on an otherwise decent link. */
        val HIGH_LATENCY = ChaosConfig(upKbps = 1_000, downKbps = 2_000, latencyMillis = 800)

        /** The phase-079 torture profile: 2G bandwidth, 800 ms latency, 25 % loss. */
        val SURVIVAL = EDGE_2G.withLatency(800).withLoss(0.25)
    }
}

/** Virtual clock: real elapsed time divided by the time scale. */
class ChaosTime(private val timeScale: Double) {
    private val start = System.nanoTime()

    fun nowMillis(): Double = (System.nanoTime() - start) / NANOS_PER_MILLI / timeScale

    suspend fun sleepUntil(virtualMillis: Double) {
        val real = ((virtualMillis - nowMillis()) * timeScale).toLong()
        if (real > 0) delay(real)
    }

    /** Blocking variant for OkHttp interceptor threads (never the main thread). */
    fun blockUntil(virtualMillis: Double) {
        val real = ((virtualMillis - nowMillis()) * timeScale).toLong()
        if (real > 0) Thread.sleep(real)
    }

    private companion object {
        const val NANOS_PER_MILLI = 1_000_000.0
    }
}

/** When one transmission finishes leaving the sender, and when it reaches the other side. */
data class Slot(val sentAt: Double, val deliverAt: Double)

/** One direction of the link: serialization at [kbps], latency, jitter, TCP-style loss recovery, in-order delivery. */
class ChaosLink internal constructor(
    private val kbps: Int,
    private val config: ChaosConfig,
    private val time: ChaosTime,
    private val random: Random,
) {
    private var txFree = 0.0
    private var lastDelivery = 0.0

    /** Retransmissions caused by simulated loss so far (diagnostics and reproducibility checks). */
    @Volatile
    var retransmits = 0L
        private set

    /** Schedules [bytes]; [firstByte] adds propagation latency (false for continuation chunks of one body). */
    @Synchronized
    fun schedule(bytes: Long, firstByte: Boolean = true): Slot {
        val tx = if (kbps == 0) 0.0 else (bytes + PACKET_OVERHEAD) * BITS_PER_BYTE / kbps
        val sent = max(time.nowMillis(), txFree) + tx
        var penalty = 0.0
        var rto = max(MIN_RTO_MS, 2.0 * config.latencyMillis)
        var attempts = 0
        while (config.lossRate > 0 && random.nextDouble() < config.lossRate && attempts < MAX_RETRANSMITS) {
            penalty += rto + tx
            rto = min(rto * 2, MAX_RTO_MS)
            attempts++
        }
        retransmits += attempts
        txFree = sent + attempts * tx
        val latency = if (firstByte) config.latencyMillis + random.nextDouble() * config.jitterMillis else 0.0
        val at = max(lastDelivery, sent + latency + penalty)
        lastDelivery = at
        return Slot(sent, at)
    }

    /**
     * A connection died: the bytes it still had queued are never transmitted, so the radio is free from now on instead
     * of staying booked for them. Frames other connections already scheduled keep their slots.
     */
    @Synchronized
    fun releaseQueued() {
        val now = time.nowMillis()
        txFree = min(txFree, now)
        lastDelivery = min(lastDelivery, now)
    }

    private companion object {
        /** TCP/IP + TLS record overhead per transmission. */
        const val PACKET_OVERHEAD = 66L
        const val BITS_PER_BYTE = 8.0
        const val MIN_RTO_MS = 200.0
        const val MAX_RTO_MS = 8_000.0
        const val MAX_RETRANSMITS = 6
    }
}

/** A configured simulated network: both link directions share one radio across all connections and HTTP calls. */
class ChaosNetwork(val config: ChaosConfig) {
    val time = ChaosTime(config.timeScale)
    val uplink = ChaosLink(config.upKbps, config, time, Random(config.seed * PRIME + 1))
    val downlink = ChaosLink(config.downKbps, config, time, Random(config.seed * PRIME + 2))
    private val resets = Random(config.seed * PRIME + 3)

    /** True while a scheduled airplane-mode flap has the radio off. */
    fun isDown(): Boolean = config.flaps?.isDown(time.nowMillis()) == true

    /** A connection on this radio died; its unsent bytes no longer occupy either direction. */
    fun connectionDropped() {
        uplink.releaseQueued()
        downlink.releaseQueued()
    }

    @Synchronized
    fun drawReset(): Boolean = config.resetRate > 0 && resets.nextDouble() < config.resetRate

    private companion object {
        const val PRIME = 1_000_003L
    }
}
