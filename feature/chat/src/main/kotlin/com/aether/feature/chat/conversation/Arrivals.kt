package com.aether.feature.chat.conversation

import androidx.compose.runtime.Stable
import com.aether.feature.chat.model.TimelineItem

/**
 * Tells the messages that just came in from the ones that were already there, so only those make an entrance.
 * Scrolling, jumping to an old message and opening the chat never count.
 */
@Stable
internal class Arrivals {
    private var newest: String? = null
    private val landing = mutableSetOf<String>()

    /** Looks at the newest rows of a snapshot, newest first. Calling it again with the same rows changes nothing. */
    fun see(rows: List<TimelineItem?>) {
        val ids = rows.take(WINDOW).mapNotNull { (it as? TimelineItem.Message)?.message?.id }
        val first = ids.firstOrNull() ?: return
        val before = ids.indexOf(newest)
        if (before > 0) landing += ids.take(before)
        newest = first
    }

    /** True exactly once for a message that just came in. */
    fun lands(id: String): Boolean = landing.remove(id)

    private companion object {
        const val WINDOW = 8
    }
}
