package com.aether.core.sync.engine

import com.aether.core.common.log.SafeLogger
import com.aether.core.sync.outbox.OutboxProcessor
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Phase 071 — what happens after every (re)attach, whether after a Wi-Fi↔cellular handover, a NAT rebinding or a
 * cold start: outbox rows waiting out a backoff are expedited (the relay deduplicates anything that was in flight
 * on the old network by message id, so nothing is sent twice end-to-end), then the mailbox is paged from the stored
 * cursor so nothing that arrived during the gap is missed.
 */
class ReattachCoordinator(
    /** Emits once per attached relay session (`RelayClient.session.filterNotNull()`: distinct session objects). */
    private val attachments: Flow<Any>,
    private val outbox: OutboxProcessor,
    private val sync: SyncEngine,
) {
    fun start(scope: CoroutineScope, scarce: () -> Boolean = { false }): Job = scope.launch {
        var attaches = 0
        attachments.collect {
            attaches++
            outbox.expedite()
            if (scarce()) {
                try {
                    awaitOutboxProgress(outbox.pendingCount)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    SafeLogger.w(TAG, e) { "pending count unavailable; continuing mailbox recovery" }
                }
            }
            try {
                sync.catchUp()
            } catch (e: IOException) {
                SafeLogger.w(TAG, e) { "catch-up after attach #$attaches failed; the relay drain still delivers" }
            } catch (e: TimeoutCancellationException) {
                SafeLogger.w(TAG, e) { "catch-up after attach #$attaches timed out" }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // A storage failure while paging (full disk) must not end the coordinator: the next attach retries.
                SafeLogger.w(TAG, e) { "catch-up after attach #$attaches failed" }
            }
        }
    }

    private companion object {
        const val TAG = "Reattach"
    }
}

/**
 * The gateway already drains stored envelopes on attach. Only defer the additional cursor
 * request, never the reader or acknowledgements. Proceed on first progress or a hard deadline.
 */
internal suspend fun awaitOutboxProgress(pending: Flow<Int>) {
    withTimeoutOrNull(MAX_CURSOR_DELAY_MS) {
        var initial: Int? = null
        pending.firstOrNull { depth ->
            val before = initial ?: depth.also { initial = it }
            depth == 0 || depth < before
        }
    }
}

private const val MAX_CURSOR_DELAY_MS = 30_000L
