package com.aether.core.webrtc.group

import java.nio.ByteBuffer

/**
 * Finds out how fast our link is without filling it. A group call shows a slow phone nothing of that: the server keeps its
 * own estimate of our downlink to itself, and WebRTC's probes of the uplink take a slow line several seconds to digest.
 *
 * Two packets go to another member back to back. A slow link pulls them apart, so the time between their arrivals tells
 * its rate, and the member answers with two packets that tell the same about the way back. On 50 kbit/s that is a quarter
 * of a second each way. What comes out is the slowest link on the way: ours can only be faster.
 */
internal class LinkScout {
    private class Speeds(val upBps: Long, val downBps: Long)

    private var last: Speeds? = null
    private var round: Speeds? = null
    private var unconfirmed: Speeds? = null
    private var asked = 0
    private var answered = 0
    private var sinceAsked = Int.MAX_VALUE
    private var countdown = FIRST_COUNTDOWN
    private var wait = FIRST_WAIT

    /** At least so much fits through our uplink, `null` while nobody has answered. */
    val upBps: Long? get() = (round ?: last)?.upBps

    /** At least so much fits through our downlink. */
    val downBps: Long? get() = (round ?: last)?.downBps

    /** The packets are on their way or have just been: what waits in line now is them. */
    val busy: Boolean get() = sinceAsked < ANSWER_SECONDS

    /** Once a second. Whether to send the two packets now; [members] are those who could answer. */
    fun tick(members: Int): Boolean {
        if (sinceAsked < Int.MAX_VALUE) sinceAsked++
        if (members == 0 || --countdown > 0) return false
        if (answered >= minOf(members, ENOUGH_ANSWERS) || asked >= TRIES) {
            finish()
            return false
        }
        asked++
        sinceAsked = 0
        countdown = ANSWER_SECONDS
        return true
    }

    fun onAnswer(upBps: Long, downBps: Long) {
        val speeds = Speeds(upBps, downBps)
        val before = unconfirmed
        // Two packets that something held up arrive together and look fast, so that has to happen twice.
        if (before == null && maxOf(upBps, downBps) >= FAST_BPS) {
            unconfirmed = speeds
            countdown = 1
            return
        }
        unconfirmed = null
        answered++
        val sure = before?.let { Speeds(minOf(it.upBps, upBps), minOf(it.downBps, downBps)) } ?: speeds
        // The other member's link may have been the slow one: the fastest that anybody saw counts.
        round = round?.let { Speeds(maxOf(it.upBps, sure.upBps), maxOf(it.downBps, sure.downBps)) } ?: sure
        if (sure.upBps >= FAST_BPS && sure.downBps >= FAST_BPS) finish()
    }

    private fun finish() {
        last = round ?: last
        round = null
        unconfirmed = null
        asked = 0
        answered = 0
        countdown = wait
        wait = (wait * LATER).coerceAtMost(MAX_WAIT)
    }

    /** Another network: nothing is known about it. */
    fun reset() {
        last = null
        round = null
        unconfirmed = null
        asked = 0
        answered = 0
        countdown = FIRST_COUNTDOWN
        wait = FIRST_WAIT
    }

    companion object {
        /** From here on the size of the pictures is a matter for WebRTC's own estimate. */
        const val FAST_BPS = 250_000L

        // In samples, one a second.
        private const val ANSWER_SECONDS = 3
        private const val FIRST_WAIT = 60
        private const val LATER = 3
        private const val MAX_WAIT = 900

        private const val FIRST_COUNTDOWN = 1
        private const val ENOUGH_ANSWERS = 3
        private const val TRIES = 5
    }
}

/** The two packets of [LinkScout], and what their arrival says. */
internal class LinkPair {
    private class Arrival(val round: Byte, val atMillis: Double)

    private val firsts = HashMap<String, Arrival>()
    private var round: Byte = 0

    class Answer(val upBps: Long, val downBps: Long)

    /** What to send, one right after the other. */
    fun ask(): List<ByteArray> = pair(ASK, ++round, 0)

    /**
     * A packet of [TOPIC] from another member. [reply] is called with what to send back to it. Returns the speeds once
     * both packets of its answer are there.
     */
    fun onPacket(from: String, payload: ByteArray, atMillis: Double, reply: (List<ByteArray>) -> Unit): Answer? {
        if (payload.size != SIZE) return null
        val packet = ByteBuffer.wrap(payload)
        val (kind, id, index) = Triple(packet.get(), packet.get(), packet.get())
        val seenKbps = packet.getInt().toLong()
        val key = "$kind $from"
        if (index == 0.toByte()) {
            firsts[key] = Arrival(id, atMillis)
            return null
        }
        val first = firsts.remove(key)?.takeIf { it.round == id } ?: return null
        val bps = (BITS / (atMillis - first.atMillis).coerceAtLeast(SHORTEST_MS) * MILLIS).toLong()
        if (kind == ASK) reply(pair(ANSWER, id, (bps / MILLIS).toInt()))
        return if (kind == ANSWER && id == round) Answer(seenKbps * MILLIS, bps) else null
    }

    private fun pair(kind: Byte, id: Byte, kbps: Int) = List(2) { index ->
        ByteBuffer.allocate(SIZE).put(kind).put(id).put(index.toByte()).putInt(kbps).array()
    }

    companion object {
        const val TOPIC = "aether.pair"

        /** More than half of what a packet holds, or both would travel in one. */
        private const val SIZE = 700
        private const val OVERHEAD = 130
        private const val BITS = (SIZE + OVERHEAD) * 8
        private const val SHORTEST_MS = 1.0
        private const val MILLIS = 1_000
        private const val ASK: Byte = 0
        private const val ANSWER: Byte = 1
    }
}
