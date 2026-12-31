package com.aether.feature.chat.conversation

import androidx.compose.runtime.Stable
import com.aether.feature.chat.model.TimelineItem

/**
 * Tells the messages that just came in from the ones that were already there, so only those make an entrance.
 * Scrolling, jumping to an old message and opening the chat never count.
 *
 * [moves] goes up whenever messages came or went at the newest end: the only time the others glide to a new place.
 * When a row merely changes its height, everything above it moves along at once.
 */
@Stable
internal class Arrivals {
    private var newest: List<String> = emptyList()
    private val landing = mutableSetOf<String>()

    var moves: Int = 0
        private set

    /** Looks at the newest rows of a snapshot, newest first. Calling it again with the same rows changes nothing. */
    fun see(rows: List<TimelineItem?>) {
        val ids = rows.take(WINDOW).mapNotNull { (it as? TimelineItem.Message)?.message?.id }
        if (ids.isEmpty() || ids == newest) return
        val before = ids.indexOf(newest.firstOrNull())
        if (before > 0) landing += ids.take(before)
        if (ids.any { it in newest }) moves++
        newest = ids
    }

    /** True exactly once for a message that just came in. */
    fun lands(id: String): Boolean = landing.remove(id)

    private companion object {
        const val WINDOW = 8
    }
}
