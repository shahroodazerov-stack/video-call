package com.aether.core.sync.engine

import com.aether.core.common.log.SafeLogger
import com.aether.core.sync.outbox.OutboxProcessor
import java.io.IOException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/** What [BackgroundCatchUp] needs of the app's relay connection. */
interface RelayLink {
    /** Checks that an open connection still answers and starts a new one at once if not, or if there is none. */
    suspend fun revive()

    /** Suspends until the connection is up. */
    suspend fun awaitUp()
}

/**
 * Brings a phone that was asleep up to date: a push woke it, or the periodic check did. It uses the app's one relay
 * connection rather than a second one, so calls ring, receipts count and messages are stored by the same code as when
 * the app is open. While the phone slept that connection has often died unnoticed, so it is made to prove itself first.
 */
class BackgroundCatchUp(
    private val link: RelayLink,
    private val sync: SyncEngine,
    private val outbox: OutboxProcessor,
    /** Whether this device has an account; suspends until that is known. */
    private val registered: suspend () -> Boolean,
    private val quietMillis: Long = QUIET_MS,
) {
    /**
     * Returns true once everything waiting for this device is stored and what it had to send is sent, or false when
     * that took longer than [maxMillis] (whatever is left continues while the process lives).
     */
    suspend fun run(maxMillis: Long): Boolean = try {
        withTimeout(maxMillis) {
            if (!registered()) return@withTimeout
            link.revive()
            link.awaitUp()
            sync.catchUp()
            settle()
        }
        true
    } catch (e: TimeoutCancellationException) {
        SafeLogger.w(TAG, e) { "still catching up after $maxMillis ms" }
        false
    } catch (e: IOException) {
        SafeLogger.w(TAG, e) { "catch-up interrupted" }
        false
    }

    /** Waits for the connection for at most [maxMillis], without checking one that seems to be up. */
    suspend fun awaitLink(maxMillis: Long): Boolean = withTimeoutOrNull(maxMillis) { link.awaitUp() } != null

    /** The last page's messages are stored a moment after its reply, and what they lead to (receipts) goes out then. */
    private suspend fun settle() {
        do {
            val stored = sync.progress.value.batches
            val sent = outbox.drain()
            delay(quietMillis)
        } while (sent > 0 || !sync.isIdle || sync.progress.value.batches != stored)
    }

    private companion object {
        const val TAG = "BackgroundCatchUp"
        const val QUIET_MS = 700L
    }
}
