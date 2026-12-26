package com.aether.feature.chat.data

import com.aether.core.sync.chat.OutgoingLinkPreview

/** Fetches the card for a link being typed; `null` when there is none or the network profile forbids it. */
fun interface LinkPreviewLoader {
    suspend fun load(url: String): OutgoingLinkPreview?
}

private val WEB_URL = Regex("""https?://[^\s<>`]+""", RegexOption.IGNORE_CASE)
private const val TRAILING = ".,;:!?)]}'\"*~|"

/** The first web link in [text], without the punctuation or formatting marker that follows it. */
fun firstUrl(text: String): String? = WEB_URL.find(text)?.value?.trimEnd { it in TRAILING }
