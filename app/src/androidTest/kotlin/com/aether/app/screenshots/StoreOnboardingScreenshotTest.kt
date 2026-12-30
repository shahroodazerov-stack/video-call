package com.aether.app.screenshots

import android.os.SystemClock
import android.view.ViewTreeObserver
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.aether.app.MainActivity
import com.aether.feature.auth.onboarding.OnboardingTestTags
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Store screenshot of the real app: a fresh install launched through `MainActivity` with the production Hilt graph
 * lands on the cinematic onboarding. `scripts/capture_store_screenshots.sh` clears the app's data first so this is
 * always the first-run experience.
 *
 * The splash screen holds the window's first draw until the start route resolves, and the system only then removes
 * the starting window with its exit animation, so Compose being idle with the onboarding composed does not mean the
 * display shows it. The test waits for the activity window to draw real frames and for the exit animation to end
 * before the capture (which itself retries while the screen is still blank).
 */
@RunWith(AndroidJUnit4::class)
class StoreOnboardingScreenshotTest {
    @get:Rule
    val rule = createAndroidComposeRule<MainActivity>()

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun onboarding() {
        val draws = AtomicInteger()
        val listener = ViewTreeObserver.OnDrawListener { draws.incrementAndGet() }
        rule.runOnUiThread { rule.activity.window.decorView.viewTreeObserver.addOnDrawListener(listener) }
        try {
            rule.waitUntilAtLeastOneExists(hasTestTag(OnboardingTestTags.ROOT), timeoutMillis = LAUNCH_TIMEOUT_MILLIS)
            rule.mainClock.advanceTimeBy(SETTLE_MILLIS)
            rule.waitForIdle()
            // The settled screen may have drawn its last frame before the listener was there: ask for one more.
            rule.runOnUiThread { rule.activity.window.decorView.invalidate() }
            val deadline = SystemClock.uptimeMillis() + LAUNCH_TIMEOUT_MILLIS
            while (draws.get() < MIN_FRAMES && SystemClock.uptimeMillis() < deadline) {
                rule.mainClock.advanceTimeByFrame()
                SystemClock.sleep(FRAME_POLL_MILLIS)
            }
            assertTrue("the activity window drew ${draws.get()} frames", draws.get() >= MIN_FRAMES)
            SystemClock.sleep(SPLASH_EXIT_MILLIS)
        } finally {
            rule.runOnUiThread { rule.activity.window.decorView.viewTreeObserver.removeOnDrawListener(listener) }
        }
        assertTrue(StoreScreenshots.capture(NAME).length() > 0)
    }

    private companion object {
        const val NAME = "01_onboarding"
        const val LAUNCH_TIMEOUT_MILLIS = 15_000L

        /** Lets the hero typography finish its entrance before the capture. */
        const val SETTLE_MILLIS = 1_500L
        const val MIN_FRAMES = 1
        const val FRAME_POLL_MILLIS = 16L

        /** Longer than the system's starting-window exit animation (about 400 ms on API 31+). */
        const val SPLASH_EXIT_MILLIS = 1_000L
    }
}
