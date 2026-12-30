package com.aether.core.designsystem.catalog

import android.content.res.Configuration
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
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
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.theme.AetherPalette
import com.aether.core.designsystem.theme.AetherTheme
import com.github.takahirom.roborazzi.captureRoboImage
import java.util.Locale
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Rendering variants every component is captured in (Pure Persian RTL with Vazirmatn). */
enum class SnapshotVariant(val palette: AetherPalette, val locale: Locale = Locale.forLanguageTag("fa-IR"), val fontScale: Float = 1f) {
    Light(AetherPalette.PorcelainStudio),
    Dark(AetherPalette.ObsidianVelvet),
    Amoled(AetherPalette.AmoledPitch),
    RtlPersian(AetherPalette.PorcelainStudio),
    FontScale200(AetherPalette.ObsidianVelvet, fontScale = 2f),
}

/**
 * Golden screenshots for every [CatalogComponent] × [SnapshotVariant]. Record with
 * `./gradlew :core:designsystem:recordRoborazziDebug`, verify with `verifyRoborazziDebug`.
 */
@RunWith(ParameterizedRobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w400dp-h1400dp-hdpi")
class DesignSystemScreenshotTest(private val component: CatalogComponent, private val variant: SnapshotVariant) {

    @get:Rule
    val rule = createComposeRule()

    @Test
    fun snapshot() {
        rule.mainClock.autoAdvance = false
        rule.setContent {
            VariantEnvironment(variant) {
                AetherTheme(palette = variant.palette) {
                    Box(
                        Modifier
                            .testTag(TAG)
                            .fillMaxWidth()
                            .background(AetherTheme.colors.canvas)
                            .padding(16.dp),
                    ) { CatalogComponentSample(component) }
                }
            }
        }
        rule.mainClock.advanceTimeBy(SETTLE_MILLIS)
        // Mesh snapshots and ThumbHash bitmaps decode off the main thread (outside Compose's idling); give them
        // real time to land, then pump frames so every golden captures the final bitmap rather than a race.
        repeat(BACKGROUND_SETTLE_ROUNDS) {
            Thread.sleep(BACKGROUND_SETTLE_SLEEP_MILLIS)
            rule.mainClock.advanceTimeByFrame()
        }
        rule.waitForIdle()
        rule.onNodeWithTag(TAG).captureRoboImage("src/test/snapshots/${variant.name}/${component.name}.png")
    }

    companion object {
        private const val TAG = "snapshot-root"
        private const val SETTLE_MILLIS = 3_000L
        private const val BACKGROUND_SETTLE_ROUNDS = 12
        private const val BACKGROUND_SETTLE_SLEEP_MILLIS = 40L

        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}_{1}")
        fun parameters(): List<Array<Any>> = CatalogComponent.entries.flatMap { component ->
            SnapshotVariant.entries.map { arrayOf(component, it) }
        }
    }
}

@Composable
private fun VariantEnvironment(variant: SnapshotVariant, content: @Composable () -> Unit) {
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
