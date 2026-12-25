package com.aether.app.platform.share

import android.content.Context
import android.net.Uri
import com.aether.core.common.dispatchers.AetherDispatchers
import com.aether.core.common.id.Ulid
import com.aether.core.media.image.ImageSendQuality
import com.aether.feature.chat.data.OutgoingFiles
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.withContext

/** The composer's Gallery and Document actions, delivered through [SharedContentSender] like a share from another app. */
@Singleton
class PickedFilesSender @Inject constructor(
    @ApplicationContext private val context: Context,
    private val sender: SharedContentSender,
    private val dispatchers: AetherDispatchers,
) : OutgoingFiles {
    override suspend fun sendGallery(chatId: Ulid, uris: List<Uri>, hd: Boolean, caption: String?): Boolean {
        val quality = if (hd) ImageSendQuality.HD else ImageSendQuality.STANDARD
        return sender.deliver(chatId, contentOf(uris, caption), quality = quality) == ShareDelivery.SENT
    }

    override suspend fun sendDocuments(chatId: Ulid, uris: List<Uri>): Boolean =
        sender.deliver(chatId, contentOf(uris), asDocuments = true) == ShareDelivery.SENT

    private suspend fun contentOf(uris: List<Uri>, caption: String? = null): SharedContent = withContext(dispatchers.io) {
        val items = uris.take(SharedContent.MAX_ITEMS).map { uri -> SharedItem(uri.toString(), context.contentResolver.getType(uri)) }
        SharedContent(text = caption, items = items.toImmutableList())
    }
}
