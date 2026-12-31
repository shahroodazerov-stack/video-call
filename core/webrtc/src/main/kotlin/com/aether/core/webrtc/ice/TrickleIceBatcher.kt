package com.aether.core.webrtc.ice

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Native-free ICE candidate (`CallSignal.IceCandidate`). */
data class IceCandidateSpec(val candidate: String, val sdpMid: String?, val sdpMLineIndex: Int)

/**
 * Trickle ICE with coalescing: candidates gathered within [windowMs] travel in one `IceCandidates` signal. On 2G every
 * signal costs a round trip of framing, so the window grows to 250 ms there; on good links it is 50 ms.
 */
class TrickleIceBatcher(
    private val scope: CoroutineScope,
    private val windowMs: Long,
    private val flush: suspend (List<IceCandidateSpec>) -> Unit,
) {
    private val mutex = Mutex()
    private val pending = ArrayList<IceCandidateSpec>()
    private var timer: Job? = null

    fun add(candidate: IceCandidateSpec) {
        scope.launch {
            mutex.withLock {
                pending += candidate
                if (timer?.isActive != true) {
                    timer = scope.launch {
                        delay(windowMs)
                        flushNow()
                    }
                }
            }
        }
    }

    /** Sends whatever is pending immediately (end-of-candidates, call teardown). */
    suspend fun flushNow() {
        val batch = mutex.withLock {
            // Sending can take longer than the window. What is gathered meanwhile needs a timer of its own, or it stays here.
            timer = null
            if (pending.isEmpty()) return
            pending.toList().also { pending.clear() }
        }
        flush(batch)
    }

    companion object {
        const val WINDOW_DEFAULT_MS = 50L
        const val WINDOW_2G_MS = 250L
    }
}
