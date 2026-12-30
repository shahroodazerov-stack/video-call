package com.aether.feature.auth.screenshots

import androidx.compose.ui.test.junit4.createComposeRule
import com.aether.feature.auth.onboarding.OnboardingScreen
import com.aether.feature.auth.testing.SnapshotVariant
import com.aether.feature.auth.testing.captureVariant
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Goldens: `./gradlew :feature:auth:recordRoborazziDebug`, verified by `verifyRoborazziDebug`. */
@RunWith(ParameterizedRobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w411dp-h891dp-xhdpi")
class OnboardingScreenshotTest(private val variant: SnapshotVariant) {
    @get:Rule
    val rule = createComposeRule()

    @Test
    fun onboarding() = rule.captureVariant(variant, "src/test/snapshots/${variant.name}/Onboarding.png") {
        OnboardingScreen(onGetStarted = {})
    }

    companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun parameters(): List<Array<Any>> = SnapshotVariant.entries.map { arrayOf(it) }
    }
}
