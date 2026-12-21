package com.aether.feature.chat.conversation

import android.content.ClipData
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard

/** Puts plain [text] on the system clipboard (the suspend [Clipboard] API that replaced `ClipboardManager`). */
internal suspend fun Clipboard.copyText(text: String) = setClipEntry(ClipEntry(ClipData.newPlainText(CLIP_LABEL, text)))

private const val CLIP_LABEL = "Aether"
