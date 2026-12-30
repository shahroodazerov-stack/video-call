package com.aether.feature.settings.appearance

import androidx.compose.runtime.Immutable
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.aether.core.common.id.Ulid
import com.aether.core.database.dao.ChatDao
import com.aether.core.database.prefs.BubbleGradient
import com.aether.core.database.prefs.ChatAppearance
import com.aether.core.database.prefs.ChatAppearanceRepository
import com.aether.core.designsystem.theme.AetherPalette
import com.aether.core.designsystem.wallpaper.FilmWallpaper
import com.aether.feature.settings.ui.displayTitle
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** Curated outgoing-bubble gradients offered per chat (stops are contrast-corrected at render time). */
enum class GradientPreset(val start: Long, val end: Long) {
    Sapphire(0xFF33519C, 0xFF2B4487),
    Jade(0xFF237A5B, 0xFF1C664C),
    Rose(0xFFB23B5C, 0xFF9A304E),
    Amber(0xFFB56A1C, 0xFF9C5916),
    Violet(0xFF694B9B, 0xFF5A3F88),
    Graphite(0xFF3B4250, 0xFF2D333F),
    ;

    fun toGradient() = BubbleGradient(start.toInt(), end.toInt())

    companion object {
        fun of(gradient: BubbleGradient?): GradientPreset? = entries.firstOrNull { it.toGradient() == gradient }
    }
}

@Immutable
data class ChatAppearanceUiState(
    val chatId: String,
    val chatTitle: String? = null,
    val palette: AetherPalette? = null,
    val gradient: GradientPreset? = null,
    val customGradient: BubbleGradient? = null,
    val wallpaper: FilmWallpaper? = null,
) {
    val isDefault: Boolean get() = palette == null && customGradient == null && wallpaper == null
}

@HiltViewModel
class ChatAppearanceViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    private val repository: ChatAppearanceRepository,
    chatDao: ChatDao,
) : ViewModel() {
    /** Type-safe navigation stores `AetherDestination.ChatAppearance.chatId` under its property name. */
    val chatId: String = requireNotNull(savedStateHandle.get<String>(CHAT_ID_ARG)) { "chatId argument missing" }

    private val title = Ulid.parseOrNull(chatId)?.let { id ->
        chatDao.observeListItem(id).map { it?.displayTitle() }
    } ?: flowOf(null)

    val state: StateFlow<ChatAppearanceUiState> = combine(repository.observe(chatId), title) { appearance, title ->
        appearance.toUiState(chatId, title)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS), ChatAppearanceUiState(chatId))

    fun setPalette(palette: AetherPalette?) {
        viewModelScope.launch { repository.setPalette(chatId, palette?.name) }
    }

    fun setGradient(preset: GradientPreset?) {
        viewModelScope.launch { repository.setOutgoingGradient(chatId, preset?.toGradient()) }
    }

    fun setWallpaper(preset: FilmWallpaper?) {
        viewModelScope.launch { repository.setWallpaper(chatId, preset?.name) }
    }

    fun reset() {
        viewModelScope.launch { repository.reset(chatId) }
    }

    companion object {
        const val CHAT_ID_ARG = "chatId"
        private const val STOP_TIMEOUT_MILLIS = 5_000L
    }
}

internal fun ChatAppearance.toUiState(chatId: String, title: String?) = ChatAppearanceUiState(
    chatId = chatId,
    chatTitle = title,
    palette = AetherPalette.entries.firstOrNull { it.name == paletteKey },
    gradient = GradientPreset.of(outgoingGradient),
    customGradient = outgoingGradient,
    wallpaper = FilmWallpaper.entries.firstOrNull { it.name == wallpaperKey },
)
