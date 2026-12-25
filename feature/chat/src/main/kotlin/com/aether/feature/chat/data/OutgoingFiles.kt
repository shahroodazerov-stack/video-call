package com.aether.feature.chat.data

import android.net.Uri
import com.aether.core.common.id.Ulid

/**
 * Sends photos, videos and files the user picked in a conversation through the app's media pipeline (transcode,
 * placeholder, message row, upload), the same path a share from another app takes. Bound in `:app`.
 */
interface OutgoingFiles {
    /** Photos and videos from the gallery as one album message; [hd] keeps more detail at a higher data cost. */
    suspend fun sendGallery(chatId: Ulid, uris: List<Uri>, hd: Boolean, caption: String?): Boolean

    /** Any files, each sent as a document exactly as picked (no recompression). */
    suspend fun sendDocuments(chatId: Ulid, uris: List<Uri>): Boolean
}
