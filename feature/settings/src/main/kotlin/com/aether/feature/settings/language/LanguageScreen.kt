package com.aether.feature.settings.language

import androidx.appcompat.app.AppCompatDelegate
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.core.os.LocaleListCompat
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.aether.core.database.prefs.AppLanguage
import com.aether.core.database.prefs.LanguagePreferencesRepository
import com.aether.feature.settings.R
import com.aether.feature.settings.ui.SettingsRadioRow
import com.aether.feature.settings.ui.SettingsScreenScaffold
import com.aether.feature.settings.ui.SettingsSection
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** Thin seam over AppCompat's per-app locale API (Android 13 platform API, back-ported by AppCompat). Main thread only. */
interface AppLocaleController {
    fun current(): AppLanguage?

    /** `null` follows the system language. */
    fun apply(language: AppLanguage?)
}

class AppCompatLocaleController @Inject constructor() : AppLocaleController {
    override fun current(): AppLanguage? {
        val locales = AppCompatDelegate.getApplicationLocales()
        return if (locales.isEmpty) null else AppLanguage.fromTag(locales[0]?.toLanguageTag())
    }

    override fun apply(language: AppLanguage?) {
        val locales = if (language == null) LocaleListCompat.getEmptyLocaleList() else LocaleListCompat.forLanguageTags(language.tag)
        AppCompatDelegate.setApplicationLocales(locales)
    }
}

@Immutable
data class LanguageUiState(val selected: AppLanguage? = null, val loaded: Boolean = false)

@HiltViewModel
class LanguageViewModel @Inject constructor(
    private val repository: LanguagePreferencesRepository,
    private val controller: AppLocaleController,
) : ViewModel() {
    val state: StateFlow<LanguageUiState> = repository.language
        .map { LanguageUiState(selected = it, loaded = true) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS), LanguageUiState())

    init {
        // The platform may have changed the per-app language (system Settings > Apps > Language): mirror it.
        viewModelScope.launch {
            val runtime = controller.current()
            if (repository.language.first() != runtime) repository.setLanguage(runtime)
        }
    }

    fun select(language: AppLanguage?) {
        viewModelScope.launch {
            repository.setLanguage(language)
            controller.apply(language)
        }
    }

    private companion object {
        const val STOP_TIMEOUT_MILLIS = 5_000L
    }
}

@Composable
fun LanguageRoute(onBack: () -> Unit, viewModel: LanguageViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    LanguageScreen(state = state, onBack = onBack, onSelect = viewModel::select)
}

@Composable
fun LanguageScreen(state: LanguageUiState, onBack: () -> Unit, onSelect: (AppLanguage?) -> Unit) {
    SettingsScreenScaffold(title = stringResource(R.string.settings_language_title), onBack = onBack) {
        item {
            SettingsSection(
                title = stringResource(R.string.settings_language_app),
                footer = stringResource(R.string.settings_language_footer),
            ) {
                AppLanguage.entries.forEach { language ->
                    SettingsRadioRow(
                        label = stringResource(language.endonymRes()),
                        summary = stringResource(language.nameRes()),
                        selected = (state.selected ?: AppLanguage.Persian) == language,
                        onSelect = { onSelect(language) },
                        modifier = Modifier.testTag(LanguageTestTags.language(language)),
                    )
                }
            }
        }
    }
}

/** The language's name in itself; Pure Persian. */
internal fun AppLanguage.endonymRes() = when (this) {
    AppLanguage.Persian -> R.string.settings_language_endonym_fa
}

/** The language's name in the current UI language. */
internal fun AppLanguage.nameRes() = when (this) {
    AppLanguage.Persian -> R.string.settings_language_name_fa
}

object LanguageTestTags {
    const val SYSTEM = "language-system"
    fun language(language: AppLanguage) = "language-${language.tag}"
}
