package com.aether.feature.chat.theme

import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.lifecycle.SavedStateHandle
import com.aether.core.database.prefs.BubbleGradient
import com.aether.core.database.prefs.ChatAppearance
import com.aether.core.database.prefs.ChatAppearanceRepository
import com.aether.core.designsystem.theme.AetherColorSchemes
import com.aether.core.designsystem.theme.AetherPalette
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.designsystem.wallpaper.MeshWallpaperPreset
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Phase 171 — a chat's own palette and wallpaper re-colour its screens, live, without rebuilding them. */
@RunWith(RobolectricTestRunner::class)
class ChatThemedTest {
    @get:Rule
    val rule = createComposeRule()

    private val chatId = "01HZZZZZZZZZZZZZZZZZZZZZZZ"

    @Test
    fun keysMapToTheDesignSystemOverride() {
        val override = ChatThemeViewModel.toOverride(
            ChatAppearance(
                paletteKey = AetherPalette.BotanicalDusk.name,
                outgoingGradient = BubbleGradient(Color.Red.toArgb(), Color.Blue.toArgb()),
                wallpaperKey = MeshWallpaperPreset.Orchid.name,
            ),
        )
        assertEquals(AetherPalette.BotanicalDusk, override.palette)
        assertEquals(MeshWallpaperPreset.Orchid, override.wallpaper)
        assertNotNull(override.outgoingStart)
        assertNull(ChatThemeViewModel.toOverride(ChatAppearance()).palette)
    }

    @Test
    fun theChatPaletteAppliesWhenItArrivesAndKeepsTheScreenState() {
        val appearance = MutableStateFlow(ChatAppearance())
        val repo = mockk<ChatAppearanceRepository> { every { observe(chatId) } returns appearance }
        val vm = ChatThemeViewModel(SavedStateHandle(mapOf(ChatThemeViewModel.ARG_CHAT_ID to chatId)), repo)
        val seen = mutableListOf<Color>()
        var compositions = 0
        rule.setContent {
            AetherTheme(palette = AetherPalette.ObsidianVelvet) {
                ChatThemed(vm) {
                    remember { compositions++ }
                    seen += AetherTheme.colors.canvas
                }
            }
        }
        rule.waitForIdle()
        appearance.value = ChatAppearance(paletteKey = AetherPalette.BotanicalDusk.name)
        rule.waitForIdle()
        assertEquals(AetherColorSchemes.forPalette(AetherPalette.BotanicalDusk).canvas, seen.last())
        assertEquals("the content was re-coloured, not rebuilt", 1, compositions)
    }
}
