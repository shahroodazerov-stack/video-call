package com.aether.feature.auth.testing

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

/**
 * Snapshot matrix shared by every auth screen: light, dark and 200 % font scale. The app runs right-to-left; [Light]
 * is laid out the other way round to prove that nothing depends on a side.
 */
enum class SnapshotVariant(val palette: AetherPalette, val rtl: Boolean, val fontScale: Float) {
    Light(AetherPalette.Day, false, 1f),
    Dark(AetherPalette.Night, true, 1f),
    Rtl(AetherPalette.Day, true, 1f),
    FontScale200(AetherPalette.Night, true, 2f),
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
    if (!variant.rtl) {
        CompositionLocalProvider(LocalDensity provides density, content = content)
        return
    }
    val localized = remember(baseConfiguration) {
        val config = Configuration(baseConfiguration).apply { setLayoutDirection(Locale.forLanguageTag("fa-IR")) }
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
