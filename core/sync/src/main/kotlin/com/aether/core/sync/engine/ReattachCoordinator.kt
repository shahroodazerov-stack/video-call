package com.aether.core.sync.engine

import com.aether.core.common.log.SafeLogger
import com.aether.core.sync.outbox.OutboxProcessor
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch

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
    fun start(scope: CoroutineScope): Job = scope.launch {
        var attaches = 0
        attachments.collect {
            attaches++
            outbox.expedite()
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
