package com.aether.core.webrtc.screenshare

import android.content.Context
import android.content.Intent
import android.hardware.display.VirtualDisplay
import android.os.Handler
import android.os.Looper
import android.view.Surface
import androidx.test.core.app.ApplicationProvider
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkStatic
import io.mockk.slot
import io.mockk.unmockkAll
import io.mockk.verify
import java.time.Duration
import livekit.org.webrtc.CapturerObserver
import livekit.org.webrtc.EglBase
import livekit.org.webrtc.ScreenCapturerAndroid
import livekit.org.webrtc.SurfaceTextureHelper
import livekit.org.webrtc.VideoFrame
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

/** The capture of a phone of 800 x 1600 pixels, from the consent to its end. Only libwebrtc's own capturer is mocked. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w400dp-h800dp-xhdpi")
class SharedScreenTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val helper = mockk<SurfaceTextureHelper>(relaxed = true) { every { handler } returns Handler(Looper.getMainLooper()) }
    private val first = mockk<CapturerObserver>(relaxed = true)
    private val second = mockk<CapturerObserver>(relaxed = true)

    @Before
    fun setUp() {
        mockkStatic(SurfaceTextureHelper::class)
        every { SurfaceTextureHelper.create(any(), any()) } returns helper
        mockkConstructor(ScreenCapturerAndroid::class)
        every { anyConstructed<ScreenCapturerAndroid>().initialize(any(), any(), any()) } returns Unit
        every { anyConstructed<ScreenCapturerAndroid>().startCapture(any(), any(), any()) } returns Unit
        every { anyConstructed<ScreenCapturerAndroid>().changeCaptureFormat(any(), any(), any()) } returns Unit
        every { anyConstructed<ScreenCapturerAndroid>().stopCapture() } returns Unit
        every { anyConstructed<ScreenCapturerAndroid>().dispose() } returns Unit
        every { anyConstructed<ScreenCapturerAndroid>().mediaProjection } returns null
    }

    @After
    fun tearDown() = unmockkAll()

    private fun screen() =
        SharedScreen(context, ScreenShareRequest(Intent(), withSystemAudio = true), egl = { mockk<EglBase.Context>() }, onStopped = {})

    private fun SharedScreen.room(observer: CapturerObserver) = source().also { it.initialize(null, null, observer) }

    @Test
    fun oneCaptureServesEveryRoomUntilItIsClosed() {
        val screen = screen()
        assertFalse(screen.running)
        assertNull(screen.captureSize)
        val lost = screen.room(first)
        lost.startCapture(0, 0, 0)
        assertTrue(screen.running)
        assertEquals(800 to 1600, screen.captureSize)
        verify(exactly = 1) { anyConstructed<ScreenCapturerAndroid>().startCapture(800, 1600, ScreenCaptureGeometry.FPS) }

        lost.stopCapture()
        assertTrue("the consent is good for one capture only", screen.running)
        verify { first.onCapturerStopped() }
        screen.room(second).startCapture(0, 0, 0)
        verify { second.onCapturerStarted(true) }
        verify(exactly = 1) { anyConstructed<ScreenCapturerAndroid>().startCapture(any(), any(), any()) }

        screen.close()
        screen.close()
        assertFalse(screen.running)
        verify(exactly = 1) { anyConstructed<ScreenCapturerAndroid>().stopCapture() }
        verify(exactly = 1) { helper.dispose() }
        assertThrows(IllegalStateException::class.java) { screen.room(first).startCapture(0, 0, 0) }
    }

    @Test
    fun aDisplayThatGivesNoPictureIsSwitchedOffAndOnUntilItDoes() {
        val surface = mockk<Surface>()
        var drawnOn: Surface? = surface
        val switches = mutableListOf<Boolean>()
        val display = mockk<VirtualDisplay> {
            every { getSurface() } answers { drawnOn }
            every { setSurface(any()) } answers {
                drawnOn = firstArg()
                switches += drawnOn != null
            }
        }
        mockkStatic(ScreenCapturerAndroid::virtualDisplay)
        every { any<ScreenCapturerAndroid>().virtualDisplay() } returns display
        val capture = slot<CapturerObserver>()
        every { anyConstructed<ScreenCapturerAndroid>().initialize(any(), any(), capture(capture)) } returns Unit
        every { anyConstructed<ScreenCapturerAndroid>().startCapture(any(), any(), any()) } answers {
            capture.captured.onCapturerStarted(true)
        }
        val screen = screen()
        screen.room(first).startCapture(0, 0, 0)
        val looper = shadowOf(Looper.getMainLooper())
        looper.idleFor(Duration.ofMillis(999))
        assertEquals("most captures start by themselves", emptyList<Boolean>(), switches)
        looper.idleFor(Duration.ofMillis(1))
        assertEquals(listOf(false), switches)
        looper.idleFor(Duration.ofMillis(250))
        assertEquals(listOf(false, true), switches)
        assertSame(surface, drawnOn)

        looper.idleFor(Duration.ofMillis(1_000))
        assertEquals("still nothing", listOf(false, true, false), switches)
        capture.captured.onFrameCaptured(VideoFrame(mockk<VideoFrame.Buffer>(relaxed = true), 0, 0))
        looper.idleFor(Duration.ofSeconds(20))
        assertEquals("a late picture does not leave it off", listOf(false, true, false, true), switches)
        assertSame(surface, drawnOn)
        verify { first.onFrameCaptured(any()) }
        screen.close()
    }

    /** Fails when libwebrtc renames the field that the app reads. */
    @Test
    fun theDisplayOfACaptureCanBeReached() {
        val capturer = ScreenCapturerAndroid(Intent(), mockk(relaxed = true))
        assertNull("nothing is captured yet", capturer.virtualDisplay())
        val display = mockk<VirtualDisplay>()
        ScreenCapturerAndroid::class.java.getDeclaredField("virtualDisplay").apply { isAccessible = true }.set(capturer, display)
        assertSame(display, capturer.virtualDisplay())
    }

    @Test
    fun aCaptureThatEndedIsNotSwitchedOnAgain() {
        val display = mockk<VirtualDisplay>(relaxed = true)
        val looper = Handler(Looper.getMainLooper())
        val starter = CaptureStarter(first, looper::postDelayed, looper::removeCallbacks) { on ->
            display.surface = mockk<Surface>().takeIf { on }
        }
        starter.onCapturerStarted(true)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(CaptureStarter.PATIENCE_MS))
        starter.onCapturerStopped()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(20))
        verify(exactly = 1) { display.surface = null }
        verify(exactly = 1) { display.surface = any() }
        verify { first.onCapturerStopped() }
    }

    @Test
    fun aRefusedCaptureLeavesNothingBehind() {
        every { anyConstructed<ScreenCapturerAndroid>().startCapture(any(), any(), any()) } throws SecurityException("consent used")
        val screen = screen()
        assertThrows(SecurityException::class.java) { screen.room(first).startCapture(0, 0, 0) }
        assertFalse(screen.running)
        verify { helper.dispose() }
        verify(exactly = 0) { first.onCapturerStarted(true) }
    }

    @Test
    fun theCaptureTurnsWithThePhone() {
        val screen = screen()
        screen.room(first).startCapture(0, 0, 0)
        RuntimeEnvironment.setQualifiers("+land")
        // The change is announced on the capture's own thread, which then resizes in a task of its own.
        val sizing = ShadowLooper.getAllLoopers().filter { it.thread.name == "AetherScreenSize" && it.thread.isAlive }
        repeat(2) { sizing.forEach { looper -> shadowOf(looper).idle() } }
        verify(timeout = 5_000) { anyConstructed<ScreenCapturerAndroid>().changeCaptureFormat(1600, 800, ScreenCaptureGeometry.FPS) }
        assertEquals(1600 to 800, screen.captureSize)
        screen.close()
    }
}
