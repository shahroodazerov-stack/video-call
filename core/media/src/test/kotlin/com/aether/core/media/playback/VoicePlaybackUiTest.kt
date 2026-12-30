package com.aether.core.media.playback

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorManager
import android.media.AudioManager
import android.net.Uri
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.media3.datasource.FileDataSource
import androidx.test.core.app.ApplicationProvider
import com.aether.core.designsystem.audio.PlaybackSpeed
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.media.testing.TestDispatchers
import io.mockk.every
import io.mockk.mockk
import java.io.File
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.SensorEventBuilder
import org.robolectric.shadows.ShadowLooper
import org.robolectric.shadows.ShadowSensor

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w480dp-h800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class VoicePlaybackUiTest {

    @get:Rule
    val rule = createComposeRule()

    private val context: Context = ApplicationProvider.getApplicationContext()

    private fun track(key: String, sender: String = "Ada") =
        VoiceTrack(key, Uri.fromFile(File(context.cacheDir, "$key.ogg")), 30_000, sender)

    private val run = listOf(track("a"), track("b", "Bob"), track("c", "Cy"))

    private fun controller(): VoicePlaybackController {
        val factory = mockk<AetherMediaDataSource.Factory> { every { createDataSource() } answers { FileDataSource() } }
        return VoicePlaybackController(context, factory, TestDispatchers(Dispatchers.Main))
    }

    @Test
    fun controllerWalksTheQueueAndStops() {
        val c = controller()
        c.play(run, "a")
        assertEquals("a", c.state.value.current?.key)
        assertEquals(30_000L, c.state.value.durationMs)
        c.setSpeed(PlaybackSpeed.Double)
        c.skipNext()
        assertEquals("b", c.state.value.current?.key)
        assertEquals(PlaybackSpeed.Double, c.state.value.speed)
        c.skipPrevious()
        assertEquals("a", c.state.value.current?.key)
        c.skipPrevious()
        c.seekTo(0.5f)
        assertEquals(15_000L, c.state.value.positionMs)
        c.play(run, "a")
        c.togglePlayPause()
        ShadowLooper.idleMainLooper()

        c.retain(setOf("a", "b", "c"))
        assertEquals("a", c.state.value.current?.key)
        c.retain(setOf("b", "c"))
        assertEquals("b", c.state.value.current?.key)
        c.retain(emptySet())
        assertNull(c.state.value.current)
        assertEquals(PlaybackSpeed.Double, c.state.value.speed)

        c.play(run, "c")
        c.skipNext()
        assertFalse(c.state.value.isActive)
        c.release()
        c.togglePlayPause()
        c.seekTo(0.2f)
    }

    @Test
    fun miniPlayerRendersQueueAndRoutesButtons() {
        val calls = mutableListOf<String>()
        var speed: PlaybackSpeed? = null
        val state = VoicePlaybackState(
            queue = VoicePlaybackQueue(persistentListOf(track("a"), track("b")), 0),
            isPlaying = true,
            positionMs = 5_000,
            durationMs = 30_000,
            route = AudioRoute.EARPIECE,
        )
        rule.setContent {
            AetherTheme {
                VoiceMiniPlayer(
                    state = state,
                    onPlayPause = { calls += "toggle" },
                    onNext = { calls += "next" },
                    onSpeedChange = { speed = it },
                    onClose = { calls += "close" },
                )
            }
        }
        rule.onNodeWithText("Ada").assertIsDisplayed()
        rule.onNodeWithText("0:05 / 0:30 · 1 از 2").assertIsDisplayed()
        rule.onNodeWithContentDescription("پخش از بلندگوی گوشی").assertIsDisplayed()
        rule.onNodeWithContentDescription("توقف پیام صوتی").performClick()
        rule.onNodeWithContentDescription("پیام صوتی بعدی").performClick()
        rule.onNodeWithContentDescription("پایان پخش").performClick()
        rule.onNodeWithText("1×").performClick()
        assertEquals(listOf("toggle", "next", "close"), calls)
        assertEquals(PlaybackSpeed.Fast, speed)
    }

    @Test
    fun boundMiniPlayerFollowsTheController() {
        val c = controller()
        rule.setContent { AetherTheme { VoiceMiniPlayer(c) } }
        rule.onNodeWithText("Bob").assertDoesNotExist()
        rule.runOnIdle { c.play(run.drop(1).take(1), "b") }
        rule.waitForIdle()
        rule.onNodeWithText("Bob").assertIsDisplayed()
        rule.onNodeWithText("0:00 / 0:30").assertIsDisplayed()
        rule.onNodeWithContentDescription("پایان پخش").performClick()
        rule.waitForIdle()
        assertFalse(c.state.value.isActive)
        rule.runOnIdle { c.release() }
    }

    @Test
    fun proximityRouterSwitchesToEarpieceWhenNear() {
        val sensors = context.getSystemService(SensorManager::class.java)
        val proximity = ShadowSensor.newInstance(Sensor.TYPE_PROXIMITY)
        shadowOf(proximity).setMaximumRange(5f)
        shadowOf(sensors).addSensor(proximity)
        val routes = mutableListOf<AudioRoute>()
        val router = ProximityAudioRouter(context) { routes += it }
        router.start()
        router.start()
        router.onSensorChanged(SensorEventBuilder.newBuilder().setSensor(proximity).setValues(floatArrayOf(0f)).build())
        val audio = context.getSystemService(AudioManager::class.java)
        assertEquals(AudioManager.MODE_IN_COMMUNICATION, audio.mode)
        router.onSensorChanged(SensorEventBuilder.newBuilder().setSensor(proximity).setValues(floatArrayOf(5f)).build())
        router.onAccuracyChanged(proximity, SensorManager.SENSOR_STATUS_ACCURACY_HIGH)
        router.onSensorChanged(SensorEventBuilder.newBuilder().setSensor(proximity).setValues(floatArrayOf(1f)).build())
        router.stop()
        router.stop()
        assertEquals(listOf(AudioRoute.EARPIECE, AudioRoute.SPEAKER, AudioRoute.EARPIECE, AudioRoute.SPEAKER), routes)
        assertEquals(AudioManager.MODE_NORMAL, audio.mode)
    }

    @Test
    fun routingPolicyPrefersHeadset() {
        assertEquals(AudioRoute.HEADSET, ProximityRoutingPolicy.route(isNear = true, headsetConnected = true))
        assertTrue(ProximityRoutingPolicy.isNear(1f, 8f))
        assertFalse(ProximityRoutingPolicy.isNear(8f, 8f))
    }
}
