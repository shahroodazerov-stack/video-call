package com.aether.core.database.prefs

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.serialization.Serializable

/** Two-stop outgoing-bubble gradient as ARGB colour ints. */
@Serializable
data class BubbleGradient(val startArgb: Int, val endArgb: Int)

/**
 * Per-chat look (Phase 171), stored locally only. Keys are design-system enum names (`AetherPalette`,
 * `FilmWallpaper`) so `:core:database` stays free of UI types; unknown keys are ignored by readers.
 * Every field `null` means "follow the app-wide theme".
 */
@Serializable
data class ChatAppearance(
    val paletteKey: String? = null,
    val outgoingGradient: BubbleGradient? = null,
    val wallpaperKey: String? = null,
) {
    val isDefault: Boolean get() = paletteKey == null && outgoingGradient == null && wallpaperKey == null
}

/** All per-chat overrides keyed by chat id (ULID string). One small file instead of a Room table: no schema churn. */
@Serializable
data class ChatAppearanceStore(val chats: Map<String, ChatAppearance> = emptyMap()) {
    fun sanitized(): ChatAppearanceStore = copy(
        chats = chats.filter { (id, appearance) -> id.isNotBlank() && !appearance.isDefault },
    )
}

/** Read by the chat screen (wallpaper + bubble colours) and written by the Chat Appearance screen. */
class ChatAppearanceRepository(private val store: JsonPreferencesStore<ChatAppearanceStore>) {

    val all: Flow<Map<String, ChatAppearance>> = store.data.map { it.chats }

    /** Emits the chat's override (or the all-null default) and only when it actually changes. */
    fun observe(chatId: String): Flow<ChatAppearance> = store.data.map { it.chats[chatId] ?: ChatAppearance() }.distinctUntilChanged()

    suspend fun update(chatId: String, transform: (ChatAppearance) -> ChatAppearance) {
        require(chatId.isNotBlank()) { "chat id required" }
        store.update { current ->
            val next = transform(current.chats[chatId] ?: ChatAppearance())
            current.copy(chats = if (next.isDefault) current.chats - chatId else current.chats + (chatId to next))
        }
    }

    suspend fun setPalette(chatId: String, paletteKey: String?) = update(chatId) { it.copy(paletteKey = paletteKey) }

    suspend fun setOutgoingGradient(chatId: String, gradient: BubbleGradient?) = update(chatId) { it.copy(outgoingGradient = gradient) }

    suspend fun setWallpaper(chatId: String, wallpaperKey: String?) = update(chatId) { it.copy(wallpaperKey = wallpaperKey) }

    suspend fun reset(chatId: String) = update(chatId) { ChatAppearance() }

    /** Drops overrides of deleted chats. */
    suspend fun retainOnly(chatIds: Set<String>) = store.update { it.copy(chats = it.chats.filterKeys(chatIds::contains)) }

    companion object {
        const val FILE_NAME = "aether_chat_appearance.json"
        const val TAG = "ChatAppearance"
        val DEFAULT = ChatAppearanceStore()
        val sanitize: (ChatAppearanceStore) -> ChatAppearanceStore = ChatAppearanceStore::sanitized
    }
}
