package com.aether.core.common.media

import com.aether.core.common.id.Ulid

/**
 * The gateway keeps an upload for [SERVER_RETENTION_MILLIS] after creating it and then deletes it. A media id is a
 * ULID minted by the server at creation, so its timestamp says how long an existing upload has left. An upload is
 * only handed on (forwarded, reused for an identical file) inside [REUSE_WINDOW_MILLIS], leaving the recipient days
 * to fetch it; older content is uploaded again.
 */
object MediaRetention {
    const val SERVER_RETENTION_MILLIS: Long = 30L * 24 * 60 * 60 * 1000
    const val REUSE_WINDOW_MILLIS: Long = 25L * 24 * 60 * 60 * 1000

    /** Whether [remoteId] may still be sent to someone at [nowMillis]; an id that is not a ULID is trusted. */
    fun isReusable(remoteId: String?, nowMillis: Long): Boolean {
        if (remoteId == null) return false
        val created = Ulid.parseOrNull(remoteId)?.timestampMillis ?: return true
        return nowMillis - created < REUSE_WINDOW_MILLIS
    }
}
