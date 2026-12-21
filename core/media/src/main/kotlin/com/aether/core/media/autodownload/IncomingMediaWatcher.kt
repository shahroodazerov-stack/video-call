package com.aether.core.media.autodownload

import com.aether.core.common.id.Ulid
import com.aether.core.common.log.SafeLogger
import com.aether.core.common.time.Clock
import com.aether.core.database.dao.AttachmentDao
import com.aether.core.database.model.TransferState
import java.time.Instant
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Runs the auto-download policy ([AutoDownloadEngine]) once for every attachment that arrives: the sync layer writes
 * incoming attachment rows as REMOTE, and this watcher hands each new one to the engine, which enqueues a download
 * when the user's matrix allows it on the current network. Rows written shortly before the watcher started (a push
 * that woke the process) are included; older undownloaded media is left alone, so opening the app on Wi-Fi does not
 * fetch the whole history.
 */
class IncomingMediaWatcher(
    private val attachments: AttachmentDao,
    private val clock: Clock,
    private val decide: suspend (Ulid) -> Unit,
) {
    @Inject
    constructor(attachments: AttachmentDao, clock: Clock, engine: AutoDownloadEngine) :
        this(attachments, clock, { id -> engine.onIncoming(id) })

    private val decided = HashSet<Ulid>()

    fun start(scope: CoroutineScope): Job = scope.launch {
        val since = Instant.ofEpochMilli(clock.nowMillis() - LOOKBACK_MS)
        attachments.observeIdsInStateSince(TransferState.REMOTE, since)
            .map { it.toSet() }
            .distinctUntilChanged()
            .collect { ids -> (ids - decided).forEach { id -> decideOnce(id) } }
    }

    private suspend fun decideOnce(id: Ulid) {
        decided += id
        try {
            decide(id)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            SafeLogger.w(TAG, e) { "auto-download decision failed; the attachment stays tap-to-download" }
        }
    }

    companion object {
        /** How far back a fresh process looks for media that arrived just before it started watching. */
        const val LOOKBACK_MS = 10 * 60 * 1000L
        private const val TAG = "AutoDownload"
    }
}
