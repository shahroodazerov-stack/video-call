package com.aether.core.sync.chat

import com.aether.core.common.id.Ulid

/**
 * Restarts uploads of outgoing attachments that did not reach the server (bound in `:app` to the media upload
 * scheduler). [restart] must leave each attachment out of the failed state before it returns, so the failed-upload
 * watcher in [PendingMediaReleaser] does not fail the message again while the new upload is still waiting to run.
 */
fun interface AttachmentUploads {
    suspend fun restart(attachmentIds: List<Ulid>)

    companion object {
        /** No upload machinery (tests and builds without media): a retried media message waits as queued. */
        val NONE = AttachmentUploads { }
    }
}
