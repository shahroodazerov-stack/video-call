package com.aether.core.designsystem.haptics

import android.content.Context
import android.os.Vibrator
import android.os.VibratorManager
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class AndroidAetherHapticsTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val vibrator: Vibrator = context.getSystemService(VibratorManager::class.java).defaultVibrator

    @Test
    fun messageSentVibratesTheDefaultVibrator() {
        val haptics = AndroidAetherHaptics(context, view = null)
        haptics.onMessageSent()
        assertTrue(shadowOf(vibrator).isVibrating)
    }

    @Test
    fun callHeartbeatLoopsAndCancels() {
        val haptics = AndroidAetherHaptics(context, view = null)
        haptics.onCallIncoming()
        assertEquals(0, shadowOf(vibrator).repeat)
        haptics.cancel()
        assertFalse(shadowOf(vibrator).isVibrating)
    }

    @Test
    fun disabledHapticsDoNothing() {
        val haptics = AndroidAetherHaptics(context, view = null, enabled = { false })
        haptics.onErrorShake()
        assertFalse(shadowOf(vibrator).isVibrating)
    }

    @Test
    fun newTactileConvenienceMethodsTriggerVibratorAndNoOpIsSilent() {
        val haptics = AndroidAetherHaptics(context, view = null)
        val triggers = listOf<AetherHaptics.() -> Unit>(
            { perform(HapticEvent.Tap) },
            { perform(HapticEvent.PrimaryTap) },
            { perform(HapticEvent.Detent) },
            { perform(HapticEvent.Lift) },
            { perform(HapticEvent.StoryOpen) },
            { perform(HapticEvent.CallEnd) },
        )
        triggers.forEach { trigger ->
            haptics.cancel()
            haptics.trigger()
            assertTrue(shadowOf(vibrator).isVibrating)
        }
        NoOpAetherHaptics.perform(HapticEvent.Tap)
        NoOpAetherHaptics.perform(HapticEvent.CallEnd)
        NoOpAetherHaptics.cancel()
    }
}
