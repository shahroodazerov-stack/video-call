package com.aether.feature.chat.media.viewer

import android.content.Context
import android.net.Uri
import com.aether.core.common.dispatchers.AetherDispatchers
import com.aether.core.common.log.SafeLogger
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.IOException
import javax.inject.Inject
import kotlinx.coroutines.withContext

/** Copies a received file to a place the user picked with the system's "save as" screen (no permission needed). */
class MediaExporter @Inject constructor(
    @ApplicationContext private val context: Context,
    private val dispatchers: AetherDispatchers,
) {
    /** Returns false if [source] is gone or [target] cannot be written. */
    suspend fun export(source: File, target: Uri): Boolean = withContext(dispatchers.io) {
        try {
            source.inputStream().use { input ->
                val output = context.contentResolver.openOutputStream(target, "wt") ?: throw IOException("no stream")
                output.use { input.copyTo(it) }
            }
            true
        } catch (e: IOException) {
            SafeLogger.w(TAG, e) { "media not saved" }
            false
        } catch (e: SecurityException) {
            SafeLogger.w(TAG, e) { "media not saved" }
            false
        }
    }

    private companion object {
        const val TAG = "MediaExporter"
    }
}
