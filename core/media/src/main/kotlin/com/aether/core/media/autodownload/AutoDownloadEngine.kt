package com.aether.core.media.autodownload

import com.aether.core.common.id.Ulid
import com.aether.core.database.dao.AttachmentDao
import com.aether.core.media.network.MediaNetworkProfileSource
import com.aether.core.media.transfer.download.MediaDownloadScheduler
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Applies the auto-download matrix to incoming attachments: called by the sync layer after an incoming message's
 * attachment rows are written. FULL decisions enqueue a resumable background download; MICRO_PREVIEW_ONLY is returned
 * so the caller fetches the < 10 KB preview object; NONE leaves the ThumbHash placeholder. Nothing in a message request
 * downloads on its own: a stranger can't push files onto the device; the user taps to fetch, or accepts the request.
 */
@Singleton
class AutoDownloadEngine @Inject constructor(
    private val dao: AttachmentDao,
    private val settings: MediaSettingsRepository,
    private val network: MediaNetworkProfileSource,
    private val downloads: MediaDownloadScheduler,
) {
    suspend fun onIncoming(attachmentId: Ulid): AutoDownloadDecision {
        val row = dao.get(attachmentId) ?: return AutoDownloadDecision.NONE
        if (row.localPath != null || row.remoteId == null) return AutoDownloadDecision.NONE
        if (dao.isInRequest(attachmentId)) return AutoDownloadDecision.NONE
        val decision = AutoDownloadPolicy.decide(settings.current().matrix, network.state.value, row.kind, row.sizeBytes)
        if (decision == AutoDownloadDecision.FULL) downloads.enqueue(attachmentId)
        return decision
    }
}
