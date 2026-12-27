package com.aether.core.sync.chat

import com.aether.core.common.dispatchers.AetherDispatchers
import com.aether.core.common.id.Ulid
import com.aether.core.database.dao.AttachmentDao
import com.aether.core.database.dao.MessageDao
import com.aether.core.database.model.MessageStatus
import com.aether.core.database.model.TransferState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Media messages are stored the moment the user taps send (queued clock, local preview) but can only be sealed once
 * every attachment has a remote id. This watcher releases them into the outbox as their uploads finish. Start it from
 * the app's process scope next to `OutboxProcessor.start`. A message whose upload failed for good is marked failed
 * ([failStuck]) so the user can retry it.
 */
class PendingMediaReleaser(
    private val attachments: AttachmentDao,
    private val messages: MessageDao,
    private val dispatcher: MessageDispatcher,
    private val dispatchers: AetherDispatchers,
) {
    fun start(scope: CoroutineScope): Job = scope.launch {
        launch {
            // By attachment, not by message: an album's last upload changes no message id, yet it is the one
            // that makes the message ready.
            var seen = emptySet<Ulid>()
            attachments.observeWithStates(listOf(TransferState.UPLOADED))
                .collect { rows ->
                    val fresh = rows.filterNot { it.id in seen }
                    seen = rows.mapTo(HashSet()) { it.id }
                    releaseReady(fresh.mapTo(HashSet()) { it.messageId })
                }
        }
        launch {
            attachments.observeWithStates(listOf(TransferState.FAILED))
                .map { rows -> rows.map { it.messageId }.toSet() }
                .distinctUntilChanged()
                .collect { ids -> failStuck(ids) }
        }
    }

    /**
     * An upload the server refused for good (or whose file is gone) never reaches UPLOADED, so its message would wait
     * as queued forever. Such queued outgoing messages are marked failed instead: the bubble shows the retry action,
     * which restarts the upload. Returns the ids marked failed.
     */
    suspend fun failStuck(candidates: Set<Ulid>): Set<Ulid> = withContext(dispatchers.io) {
        candidates.filterTo(HashSet()) { id ->
            val message = messages.get(id) ?: return@filterTo false
            val stuck = message.isOutgoing && message.status == MessageStatus.QUEUED && message.scheduledAt == null
            stuck && messages.setStatus(id, MessageStatus.FAILED) > 0
        }
    }

    /** Dispatches every message in [candidates] whose attachments are all uploaded; returns the released ids. */
    suspend fun releaseReady(candidates: Set<Ulid>): Set<Ulid> {
        val ready = withContext(dispatchers.io) {
            candidates.filter { id ->
                val message = messages.getWithRelations(id) ?: return@filter false
                message.message.isOutgoing &&
                    message.message.status == MessageStatus.QUEUED &&
                    message.message.scheduledAt == null &&
                    message.attachments.all { it.remoteId != null && it.transferState == TransferState.UPLOADED }
            }
        }
        ready.forEach { dispatcher.dispatch(it) }
        return ready.toSet()
    }
}
