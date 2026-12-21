package com.aether.feature.chat.theme

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.aether.core.database.prefs.ChatAppearance
import com.aether.core.database.prefs.ChatAppearanceRepository
import com.aether.core.designsystem.theme.AetherChatThemeOverride
import com.aether.core.designsystem.theme.ChatThemeOverride
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

/** Phase 171 — the chat's own palette, bubble gradient and wallpaper (set in Contact info → Chat appearance). */
@HiltViewModel
class ChatThemeViewModel @Inject constructor(savedStateHandle: SavedStateHandle, appearance: ChatAppearanceRepository) : ViewModel() {
    private val chatId: String = requireNotNull(savedStateHandle.get<String>(ARG_CHAT_ID))

    val override: StateFlow<ChatThemeOverride> = appearance.observe(chatId)
        .map(::toOverride)
        .stateIn(viewModelScope, SharingStarted.Eagerly, ChatThemeOverride())

    companion object {
        const val ARG_CHAT_ID = "chatId"

        fun toOverride(appearance: ChatAppearance): ChatThemeOverride = ChatThemeOverride.fromKeys(
            paletteKey = appearance.paletteKey,
            outgoingStartArgb = appearance.outgoingGradient?.startArgb,
            outgoingEndArgb = appearance.outgoingGradient?.endArgb,
            wallpaperKey = appearance.wallpaperKey,
        )
    }
}

/** Wraps a screen of one chat (conversation, thread) in that chat's appearance override. */
@Composable
fun ChatThemed(viewModel: ChatThemeViewModel = hiltViewModel(), content: @Composable () -> Unit) {
    val override by viewModel.override.collectAsStateWithLifecycle()
    AetherChatThemeOverride(override, content)
}
