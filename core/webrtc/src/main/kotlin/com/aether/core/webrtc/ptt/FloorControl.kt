package com.aether.core.webrtc.ptt

import java.nio.ByteBuffer

/**
 * Push-to-talk floor messages (Phase 158), sent as E2EE data messages on [TOPIC]:
 * `[version][type][term:u64][stampMillis:u64]`.
 */
sealed interface FloorMessage {
    val term: Long

    data class Take(override val term: Long, val stampMillis: Long) : FloorMessage
    data class Keepalive(override val term: Long) : FloorMessage
    data class Release(override val term: Long) : FloorMessage

    companion object {
        const val TOPIC = "aether.ptt.floor"
        private const val VERSION: Byte = 1
        private const val TAKE: Byte = 1
        private const val KEEPALIVE: Byte = 2
        private const val RELEASE: Byte = 3
        private const val SIZE = 2 + Long.SIZE_BYTES * 2

        fun encode(m: FloorMessage): ByteArray = ByteBuffer.allocate(SIZE).apply {
            put(VERSION)
            put(
                when (m) {
                    is Take -> TAKE
                    is Keepalive -> KEEPALIVE
                    is Release -> RELEASE
                },
            )
            putLong(m.term)
            putLong(if (m is Take) m.stampMillis else 0L)
        }.array()

        fun decode(bytes: ByteArray): FloorMessage? {
            if (bytes.size != SIZE || bytes[0] != VERSION) return null
            val buf = ByteBuffer.wrap(bytes, 2, SIZE - 2)
            val term = buf.long
            val stamp = buf.long
            if (term < 0) return null
            return when (bytes[1]) {
                TAKE -> Take(term, stamp)
                KEEPALIVE -> Keepalive(term)
                RELEASE -> Release(term)
                else -> null
            }
        }
    }
}

data class FloorState(
    /** Participant currently talking, `null` when the channel is free. */
    val holder: String? = null,
    val term: Long = 0,
    val sinceMillis: Long = 0,
) {
    fun heldBy(id: String) = holder == id
}

/** What the channel must do after a floor event. */
data class FloorEffect(val send: FloorMessage? = null, val transmit: Boolean? = null, val denied: Boolean = false)

/**
 * Decentralised, optimistic floor control for walkie-talkie channels (Phase 158). Pressing on a free channel starts
 * transmitting *immediately* (no round trip — essential on 2G) and announces `Take(term = last + 1)`. If two members
 * press at once they announce the same term; every member resolves the race identically — earliest stamp, then
 * lowest participant id wins — and the loser stops transmitting. The holder sends a keepalive every
 * [keepaliveMs]; a floor without keepalives for [timeoutMs] or held longer than [maxTalkMs] is freed.
 */
class FloorControl(
    private val localId: String,
    private val keepaliveMs: Long = KEEPALIVE_MS,
    private val timeoutMs: Long = TIMEOUT_MS,
    private val maxTalkMs: Long = MAX_TALK_MS,
) {
    var state = FloorState()
        private set
    private var holderStamp = 0L
    private var lastHeardMillis = 0L
    private var lastKeepaliveSent = 0L

    fun press(nowMillis: Long): FloorEffect {
        expire(nowMillis)
        val current = state
        if (current.holder != null && !current.heldBy(localId)) return FloorEffect(denied = true)
        if (current.heldBy(localId)) return FloorEffect()
        val term = current.term + 1
        grant(localId, term, nowMillis, nowMillis)
        lastKeepaliveSent = nowMillis
        return FloorEffect(send = FloorMessage.Take(term, nowMillis), transmit = true)
    }

    fun release(nowMillis: Long): FloorEffect {
        if (!state.heldBy(localId)) return FloorEffect()
        val term = state.term
        state = FloorState(holder = null, term = term, sinceMillis = nowMillis)
        return FloorEffect(send = FloorMessage.Release(term), transmit = false)
    }

    fun onMessage(from: String, message: FloorMessage, nowMillis: Long): FloorEffect {
        if (from == localId) return FloorEffect()
        expire(nowMillis)
        val current = state
        return when (message) {
            is FloorMessage.Take -> onTake(from, message, current, nowMillis)
            is FloorMessage.Keepalive -> when {
                // Someone was talking before we joined, or we lost touch with them and freed the floor too early.
                message.term > current.term || (message.term == current.term && current.holder == null) -> {
                    grant(from, message.term, nowMillis, nowMillis)
                    if (current.heldBy(localId)) FloorEffect(transmit = false) else FloorEffect()
                }
                else -> {
                    if (current.holder == from && message.term == current.term) lastHeardMillis = nowMillis
                    FloorEffect()
                }
            }
            is FloorMessage.Release -> {
                if (current.holder == from && message.term == current.term) {
                    state = FloorState(holder = null, term = current.term, sinceMillis = nowMillis)
                }
                FloorEffect()
            }
        }
    }

    private fun onTake(from: String, take: FloorMessage.Take, current: FloorState, nowMillis: Long): FloorEffect {
        val wasLocal = current.heldBy(localId)
        val accept = when {
            // A newer term means the sender saw everything we saw (or we missed a Release): follow it.
            take.term > current.term -> true
            take.term == current.term -> current.holder == null || beats(take.stampMillis, from, holderStamp, current.holder)
            else -> false
        }
        if (!accept) return FloorEffect()
        grant(from, take.term, take.stampMillis, nowMillis)
        return if (wasLocal) FloorEffect(transmit = false) else FloorEffect()
    }

    /** Periodic driver (≈ every 250 ms): keepalives while talking, timeouts and the talk limit. */
    fun tick(nowMillis: Long): FloorEffect {
        if (state.heldBy(localId)) {
            if (nowMillis - state.sinceMillis >= maxTalkMs) return release(nowMillis)
            if (nowMillis - lastKeepaliveSent >= keepaliveMs) {
                lastKeepaliveSent = nowMillis
                return FloorEffect(send = FloorMessage.Keepalive(state.term))
            }
            return FloorEffect()
        }
        expire(nowMillis)
        return FloorEffect()
    }

    private fun expire(nowMillis: Long) {
        val holder = state.holder ?: return
        if (holder == localId) return
        if (nowMillis - lastHeardMillis > timeoutMs || nowMillis - state.sinceMillis > maxTalkMs + timeoutMs) {
            state = FloorState(holder = null, term = state.term, sinceMillis = nowMillis)
        }
    }

    private fun grant(holder: String, term: Long, stamp: Long, nowMillis: Long) {
        state = FloorState(holder = holder, term = term, sinceMillis = nowMillis)
        holderStamp = stamp
        lastHeardMillis = nowMillis
    }

    private fun beats(stamp: Long, id: String, otherStamp: Long, otherId: String?): Boolean =
        stamp < otherStamp || (stamp == otherStamp && id < (otherId ?: ""))

    companion object {
        const val KEEPALIVE_MS = 1_000L
        const val TIMEOUT_MS = 3_000L
        const val MAX_TALK_MS = 60_000L
    }
}
