package com.aether.feature.settings.appearance

import androidx.lifecycle.SavedStateHandle
import app.cash.turbine.test
import com.aether.core.database.dao.ChatDao
import com.aether.core.database.prefs.ChatAppearanceRepository
import com.aether.core.database.prefs.ChatAppearanceStore
import com.aether.core.designsystem.theme.AetherPalette
import com.aether.core.designsystem.wallpaper.MeshWallpaperPreset
import com.aether.feature.settings.testing.MainDispatcherExtension
import com.aether.feature.settings.testing.TestStores
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith

@ExtendWith(MainDispatcherExtension::class)
class ChatAppearanceViewModelTest {
    private val chatId = "01HZZZZZZZZZZZZZZZZZZZZZZZ"

    @Test
    fun `overrides round-trip through the shared repository`() = runTest {
        val repo = ChatAppearanceRepository(
            TestStores.store(backgroundScope, ChatAppearanceStore.serializer(), ChatAppearanceStore(), ChatAppearanceRepository.sanitize),
        )
        val dao = mockk<ChatDao> { every { observeListItem(any()) } returns flowOf(null) }
        val vm = ChatAppearanceViewModel(SavedStateHandle(mapOf(ChatAppearanceViewModel.CHAT_ID_ARG to chatId)), repo, dao)
        vm.state.test {
            assertTrue(awaitItem().isDefault)
            vm.setPalette(AetherPalette.Pistachio)
            vm.setGradient(GradientPreset.Rose)
            vm.setWallpaper(MeshWallpaperPreset.Orchid)
            var state = awaitItem()
            while (state.wallpaper == null) state = awaitItem()
            assertEquals(AetherPalette.Pistachio, state.palette)
            assertEquals(GradientPreset.Rose, state.gradient)
            val override = state.toOverride()
            assertEquals(MeshWallpaperPreset.Orchid, override.wallpaper)
            vm.reset()
            while (!state.isDefault) state = awaitItem()
            cancelAndIgnoreRemainingEvents()
        }
    }
}
