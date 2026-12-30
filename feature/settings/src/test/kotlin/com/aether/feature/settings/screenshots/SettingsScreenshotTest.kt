package com.aether.feature.settings.screenshots

import android.content.res.Configuration
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import com.aether.core.designsystem.theme.AetherPalette
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.feature.settings.testing.Render
import com.aether.feature.settings.testing.SettingsScreenSample
import com.github.takahirom.roborazzi.captureRoboImage
import java.util.Locale
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Settings screenshot variants: Pure Persian RTL and 200% font scale (largest Android accessibility size). */
enum class SettingsSnapshotVariant(val palette: AetherPalette, val locale: Locale, val fontScale: Float) {
    RtlPersian(AetherPalette.PorcelainStudio, Locale.forLanguageTag("fa-IR"), 1f),
    FontScale200(AetherPalette.ObsidianVelvet, Locale.forLanguageTag("fa-IR"), 2f),
}

/**
 * Golden screenshots of every settings screen × [SettingsSnapshotVariant]. Record with
 * `./gradlew :feature:settings:recordRoborazziDebug`, verify with `:feature:settings:verifyRoborazziDebug`.
 */
@RunWith(ParameterizedRobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w411dp-h1600dp-xhdpi")
class SettingsScreenshotTest(private val screen: SettingsScreenSample, private val variant: SettingsSnapshotVariant) {
    @get:Rule
    val rule = createComposeRule()

    @Test
    fun snapshot() {
        val previous = Locale.getDefault()
        Locale.setDefault(variant.locale)
        try {
            rule.mainClock.autoAdvance = false
            rule.setContent {
                VariantEnvironment(variant) {
                    AetherTheme(palette = variant.palette) {
                        Box(Modifier.testTag(TAG).fillMaxSize().background(AetherTheme.colors.canvas)) { screen.Render() }
                    }
                }
            }
            rule.mainClock.advanceTimeBy(SETTLE_MILLIS)
            repeat(BACKGROUND_SETTLE_ROUNDS) {
                Thread.sleep(BACKGROUND_SETTLE_SLEEP_MILLIS)
                rule.mainClock.advanceTimeByFrame()
            }
            rule.waitForIdle()
            rule.onNodeWithTag(TAG).captureRoboImage("src/test/snapshots/${variant.name}/${screen.name}.png")
        } finally {
            Locale.setDefault(previous)
        }
    }

    companion object {
        private const val TAG = "settings-snapshot-root"
        private const val SETTLE_MILLIS = 3_000L
        private const val BACKGROUND_SETTLE_ROUNDS = 8
        private const val BACKGROUND_SETTLE_SLEEP_MILLIS = 40L

        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}_{1}")
        fun parameters(): List<Array<Any>> = SettingsScreenSample.entries.flatMap { screen ->
            SettingsSnapshotVariant.entries.map { arrayOf(screen, it) }
        }
    }
}

/** Swaps in a Persian RTL context/configuration and scales fonts. */
@Composable
private fun VariantEnvironment(variant: SettingsSnapshotVariant, content: @Composable () -> Unit) {
    val baseContext = LocalContext.current
    val baseConfiguration = LocalConfiguration.current
    val baseDensity = LocalDensity.current
    val locale = variant.locale
    val localized = remember(locale, baseConfiguration) {
        val config = Configuration(baseConfiguration).apply {
            setLocale(locale)
            setLayoutDirection(locale)
        }
        baseContext.createConfigurationContext(config) to config
    }
    val density = Density(baseDensity.density, baseDensity.fontScale * variant.fontScale)
    CompositionLocalProvider(
        LocalContext provides localized.first,
        LocalConfiguration provides localized.second,
        LocalLayoutDirection provides LayoutDirection.Rtl,
        LocalDensity provides density,
        content = content,
    )
}
