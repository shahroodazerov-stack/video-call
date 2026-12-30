package com.aether.feature.home.testing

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
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import com.aether.core.designsystem.theme.AetherPalette
import com.aether.core.designsystem.theme.AetherTheme
import com.github.takahirom.roborazzi.captureRoboImage
import java.util.Locale

/** Snapshot matrix shared by every home screen: light, dark, right-to-left and 200 % font scale (Pure Persian RTL). */
enum class SnapshotVariant(val palette: AetherPalette, val rtl: Boolean = true, val fontScale: Float = 1f) {
    Light(AetherPalette.PorcelainStudio),
    Dark(AetherPalette.ObsidianVelvet),
    Rtl(AetherPalette.PorcelainStudio),
    FontScale200(AetherPalette.ObsidianVelvet, fontScale = 2f),
}

private const val ROOT = "snapshot-root"
private const val SETTLE_MILLIS = 3_000L
private const val SETTLE_ROUNDS = 8
private const val SETTLE_SLEEP_MILLIS = 40L

/** Renders [content] under [variant], lets springs and background snapshot rendering settle, and records a golden. */
fun ComposeContentTestRule.captureVariant(variant: SnapshotVariant, path: String, content: @Composable () -> Unit) {
    mainClock.autoAdvance = false
    setContent {
        VariantEnvironment(variant) {
            AetherTheme(palette = variant.palette) {
                Box(Modifier.testTag(ROOT).fillMaxSize().background(AetherTheme.colors.canvas)) { content() }
            }
        }
    }
    mainClock.advanceTimeBy(SETTLE_MILLIS)
    repeat(SETTLE_ROUNDS) {
        Thread.sleep(SETTLE_SLEEP_MILLIS)
        mainClock.advanceTimeByFrame()
    }
    waitForIdle()
    onNodeWithTag(ROOT).captureRoboImage(path)
}

@Composable
private fun VariantEnvironment(variant: SnapshotVariant, content: @Composable () -> Unit) {
    val baseContext = LocalContext.current
    val baseConfiguration = LocalConfiguration.current
    val baseDensity = LocalDensity.current
    val density = Density(baseDensity.density, baseDensity.fontScale * variant.fontScale)
    val locale = Locale.forLanguageTag("fa-IR")
    val localized = remember(baseConfiguration) {
        val config = Configuration(baseConfiguration).apply {
            setLocale(locale)
            setLayoutDirection(locale)
        }
        baseContext.createConfigurationContext(config) to config
    }
    CompositionLocalProvider(
        LocalContext provides localized.first,
        LocalConfiguration provides localized.second,
        LocalLayoutDirection provides LayoutDirection.Rtl,
        LocalDensity provides density,
        content = content,
    )
}
