package com.aether.app.net

import com.aether.core.common.dispatchers.AetherDispatchers
import com.aether.core.common.id.Ulid
import com.aether.core.common.time.Clock
import com.aether.core.database.dao.AttachmentDao
import com.aether.core.database.model.TransferState
import com.aether.core.media.transfer.upload.MediaUploadScheduler
import com.aether.core.sync.chat.AttachmentUploads
import java.time.Instant
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.withContext

/**
 * Retried media messages upload again through WorkManager. The rows go back to PENDING_UPLOAD before the work is
 * enqueued, so the failed-upload watcher cannot fail the message again while the new upload waits for a network.
 */
@Singleton
class ScheduledAttachmentUploads @Inject constructor(
    private val attachments: AttachmentDao,
    private val scheduler: MediaUploadScheduler,
    private val clock: Clock,
    private val dispatchers: AetherDispatchers,
) : AttachmentUploads {
    override suspend fun restart(attachmentIds: List<Ulid>) {
        withContext(dispatchers.io) {
            val at = Instant.ofEpochMilli(clock.nowMillis())
            attachmentIds.forEach { attachments.updateTransfer(it, TransferState.PENDING_UPLOAD, 0, at) }
        }
        attachmentIds.forEach { scheduler.enqueue(it) }
    }
}
