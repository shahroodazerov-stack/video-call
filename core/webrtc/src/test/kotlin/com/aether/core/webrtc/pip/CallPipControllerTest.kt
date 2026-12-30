package com.aether.core.webrtc.pip

import android.app.Activity
import android.app.PictureInPictureParams
import android.content.Context
import android.content.pm.PackageManager
import android.util.Rational
import androidx.test.core.app.ApplicationProvider
import com.aether.core.webrtc.R
import com.aether.core.webrtc.notification.CallActivityContract
import com.aether.core.webrtc.notification.CallIntents
import com.aether.core.webrtc.notification.CallNotificationFactory
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CallPipControllerTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val notifications = CallNotificationFactory(
        context,
        object : CallActivityContract {
            override val callActivity: Class<out Activity> = Activity::class.java
        },
    )
    private val controller = CallPipController(context, notifications)
    private val spec = CallPipSpec(
        callId = "call-1",
        aspectNumerator = 9,
        aspectDenominator = 16,
        actions = listOf(
            PipActionSpec(CallIntents.ACTION_TOGGLE_MUTE, R.string.webrtc_mute, PipIcons.DEFAULT.mic),
            PipActionSpec(CallIntents.ACTION_HANG_UP, R.string.webrtc_hang_up, PipIcons.DEFAULT.hangUp),
        ),
        autoEnter = true,
    )

    private fun setPipSupported(supported: Boolean) {
        shadowOf(context.packageManager).setSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE, supported)
    }

    @Test
    fun paramsCarryRatioActionsAndAutoEnter() {
        val params = controller.params(spec)
        assertEquals(Rational(9, 16), params.aspectRatio)
        assertEquals(listOf("بی‌صدا", "قطع تماس"), params.actions.map { it.title.toString() })
        assertTrue(params.isAutoEnterEnabled)
        assertTrue(params.isSeamlessResizeEnabled)
    }

    @Test
    fun unsupportedDevicesNeverTouchTheActivity() {
        setPipSupported(false)
        val activity = mockk<Activity>(relaxed = true)
        assertFalse(controller.supported)
        controller.update(activity, spec)
        assertFalse(controller.enter(activity, spec))
        verify(exactly = 0) { activity.setPictureInPictureParams(any()) }
    }

    @Test
    fun supportedDevicesApplyClearAndEnterPip() {
        setPipSupported(true)
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        controller.update(activity, spec)
        controller.update(activity, null)
        assertTrue(controller.enter(activity, spec))
        assertFalse(controller.enter(activity, null))
    }

    @Test
    fun refusedEntryReturnsFalse() {
        setPipSupported(true)
        val activity = mockk<Activity> {
            every { enterPictureInPictureMode(any<PictureInPictureParams>()) } throws IllegalStateException("not allowed")
        }
        assertFalse(controller.enter(activity, spec))
    }
}
