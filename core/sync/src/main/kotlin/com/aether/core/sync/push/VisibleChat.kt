package com.aether.core.sync.push

import com.aether.core.common.id.Ulid
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The conversation currently on screen (resumed), if any. The notifier skips posting for it, since the user is
 * already reading it, and plays the in-app sound instead.
 */
@Singleton
class VisibleChat @Inject constructor() {
    @Volatile
    private var current: Ulid? = null

    val chatId: Ulid? get() = current

    @Synchronized
    fun shown(chatId: Ulid) {
        current = chatId
    }

    /**
     * Clears only if [chatId] is still the visible one (a newly opened chat may already have replaced it). Compared by
     * value: [Ulid] is boxed at call sites, so an identity compare-and-set would never match.
     */
    @Synchronized
    fun hidden(chatId: Ulid) {
        if (current == chatId) current = null
    }
}
