package com.aether.feature.settings.language

import com.aether.core.database.prefs.AppLanguage
import com.aether.core.database.prefs.LanguagePreferences
import com.aether.core.database.prefs.LanguagePreferencesRepository
import com.aether.feature.settings.testing.MainDispatcherExtension
import com.aether.feature.settings.testing.TestStores
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith

@ExtendWith(MainDispatcherExtension::class)
class LanguageViewModelTest {
    private class FakeController(var runtime: AppLanguage?) : AppLocaleController {
        val applied = mutableListOf<AppLanguage?>()
        override fun current() = runtime
        override fun apply(language: AppLanguage?) {
            applied += language
            runtime = language
        }
    }

    private fun repo(scope: kotlinx.coroutines.CoroutineScope) = LanguagePreferencesRepository(
        TestStores.store(scope, LanguagePreferences.serializer(), LanguagePreferences(), LanguagePreferencesRepository.sanitize),
    )

    @Test
    fun `selection is persisted then applied to the platform`() = runTest {
        val repo = repo(backgroundScope)
        val controller = FakeController(runtime = null)
        val vm = LanguageViewModel(repo, controller)
        vm.select(AppLanguage.Persian)
        assertEquals(AppLanguage.Persian, repo.language.first { it != null })
        while (controller.applied.isEmpty()) yield()
        assertEquals(listOf<AppLanguage?>(AppLanguage.Persian), controller.applied)
    }

    @Test
    fun `a language chosen in system settings is mirrored into preferences`() = runTest {
        val repo = repo(backgroundScope)
        LanguageViewModel(repo, FakeController(runtime = AppLanguage.Persian))
        assertEquals(AppLanguage.Persian, repo.language.first { it != null })
    }
}
