package com.aether.app.ui

import android.app.Application
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.aether.app.platform.ComposeHostActivityRule
import com.aether.core.database.prefs.AccessibilityPreferences
import com.aether.core.designsystem.controls.LocalAetherHighContrast
import com.aether.core.designsystem.motion.LocalAetherMotion
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class AppAccessibilityTest {
    val compose = createComposeRule()

    @get:Rule
    val rules: RuleChain = RuleChain.outerRule(ComposeHostActivityRule()).around(compose)

    private data class Seen(val reduced: Boolean, val touch: Dp, val outlines: Boolean)

    private fun observe(preferences: AccessibilityPreferences): Seen {
        var seen: Seen? = null
        compose.setContent {
            ProvideAppAccessibility(preferences) {
                seen = Seen(
                    LocalAetherMotion.current.animatorDurationScale == 0f,
                    LocalMinimumInteractiveComponentSize.current,
                    LocalAetherHighContrast.current,
                )
            }
        }
        compose.waitForIdle()
        return checkNotNull(seen)
    }

    @Test
    fun preferencesReachTheWholeApp() {
        val seen = observe(AccessibilityPreferences(highContrastOutlines = true, reduceMotion = true, largeTouchTargets = true))
        assertTrue(seen.reduced)
        assertEquals(56.dp, seen.touch)
        assertTrue(seen.outlines)
    }

    @Test
    fun defaultsLeaveTheSystemBehaviour() {
        val seen = observe(AccessibilityPreferences())
        assertEquals(48.dp, seen.touch)
        assertFalse(seen.outlines)
    }
}
