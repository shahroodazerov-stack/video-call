package com.aether.core.webrtc.notification

import android.Manifest
import android.app.Activity
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.graphics.Bitmap
import android.media.AudioManager
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.aether.core.webrtc.session.CallDirectionKind
import com.aether.core.webrtc.session.CallEndReason
import com.aether.core.webrtc.session.CallPeer
import com.aether.core.webrtc.session.CallQualitySummary
import com.aether.core.webrtc.session.EndedCall
import dagger.hilt.android.EntryPointAccessors
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CallNotificationAndroidTest {

    class CallScreen : Activity()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val contract = object : CallActivityContract {
        override val callActivity: Class<out Activity> = CallScreen::class.java
    }
    private val factory = CallNotificationFactory(context, contract)

    private fun model(kind: CallNotificationKind, muted: Boolean = false) = CallNotificationModel(
        callId = "call-1",
        peerName = "Ada",
        kind = kind,
        video = kind != CallNotificationKind.OUTGOING,
        connectedAtMillis = if (kind == CallNotificationKind.ONGOING) 1_000L else null,
        muted = muted,
        avatar = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888),
    )

    @After
    fun tearDown() = unmockkAll()

    @Test
    fun onlyAMissedIncomingCallLeavesANotification() {
        val notifier = MissedCallNotifier(context)
        val manager = shadowOf(context.getSystemService(NotificationManager::class.java))
        val missed = EndedCall(
            callId = "call-2",
            peer = CallPeer(byteArrayOf(1), "Ada"),
            direction = CallDirectionKind.INCOMING,
            video = true,
            reason = CallEndReason.MISSED,
            startedAtMillis = 1_000,
            connectedAtMillis = null,
            endedAtMillis = 2_000,
            quality = CallQualitySummary(null, null, null, null, null, bytesSent = 0, bytesReceived = 0, relayed = false),
        )
        notifier.onCallEnded(missed.copy(callId = "call-3", reason = CallEndReason.ANSWERED_ELSEWHERE))
        notifier.onCallEnded(missed.copy(callId = "call-4", direction = CallDirectionKind.OUTGOING))
        assertEquals(0, manager.size())
        notifier.onCallEnded(missed)
        val shown = manager.getNotification("call-2", MissedCallNotifier.ID)
        assertEquals("تماس تصویری بی‌پاسخ", shown.extras.getString(Notification.EXTRA_TITLE))
        assertEquals("Ada", shown.extras.getString(Notification.EXTRA_TEXT))
        assertNull(shown.publicVersion.extras.getString(Notification.EXTRA_TEXT))
        notifier.clearAll()
        assertEquals(0, manager.size())
    }

    @Test
    fun channelsAreCreatedSilentWithTheRightImportance() {
        factory.ensureChannels()
        val manager = context.getSystemService(NotificationManager::class.java)
        val incoming = manager.getNotificationChannel(CallNotificationFactory.CHANNEL_INCOMING)
        assertEquals(NotificationManager.IMPORTANCE_HIGH, incoming.importance)
        assertNull(incoming.sound)
        assertEquals(NotificationManager.IMPORTANCE_LOW, manager.getNotificationChannel(CallNotificationFactory.CHANNEL_ONGOING).importance)
    }

    @Test
    fun incomingCallStyleHasFullScreenIntentOnTheIncomingChannel() {
        val n = factory.build(model(CallNotificationKind.INCOMING))
        assertEquals(CallNotificationFactory.CHANNEL_INCOMING, n.channelId)
        assertEquals(Notification.CATEGORY_CALL, n.category)
        assertNotNull(n.fullScreenIntent)
        val intent = shadowOf(n.fullScreenIntent).savedIntent
        assertEquals(CallIntents.ACTION_SHOW_INCOMING, intent.action)
        assertEquals("call-1", intent.getStringExtra(CallIntents.EXTRA_CALL_ID))
        assertTrue(intent.getBooleanExtra(CallIntents.EXTRA_WITH_VIDEO, false))
        assertTrue(n.flags and Notification.FLAG_ONGOING_EVENT != 0)
    }

    @Test
    fun ongoingCallHasMuteActionAndChronometer() {
        val n = factory.build(model(CallNotificationKind.ONGOING, muted = true))
        assertEquals(CallNotificationFactory.CHANNEL_ONGOING, n.channelId)
        assertNull(n.fullScreenIntent)
        assertTrue(n.actions.any { it.title == "وصل صدا" })
        assertEquals(1_000L, n.`when`)
        val outgoing = factory.build(model(CallNotificationKind.OUTGOING))
        assertTrue(outgoing.actions.any { it.title == "بی‌صدا" })
    }

    @Test
    fun broadcastIntentsTargetTheReceiver() {
        val pi = factory.broadcast("call-9", CallIntents.ACTION_HANG_UP)
        val intent = shadowOf(pi).savedIntent
        assertEquals(CallIntents.ACTION_HANG_UP, intent.action)
        assertEquals(CallActionReceiver::class.java.name, intent.component?.className)
        assertEquals("call-9", intent.getStringExtra(CallIntents.EXTRA_CALL_ID))
    }

    @Test
    fun ringerPlaysAndVibratesInNormalMode() {
        val audio = context.getSystemService(AudioManager::class.java)
        audio.ringerMode = AudioManager.RINGER_MODE_NORMAL
        val ringer = CallRinger(context)
        ringer.start(Uri.parse("content://settings/system/ringtone"))
        val vibrator = shadowOf(context.getSystemService(android.os.VibratorManager::class.java).defaultVibrator)
        assertTrue(vibrator.isVibrating)
        ringer.silence()
        assertFalse(vibrator.isVibrating)
        ringer.stop()
    }

    @Test
    fun ringerOnlyVibratesInVibrateModeAndStaysQuietWhenSilent() {
        val audio = context.getSystemService(AudioManager::class.java)
        val vibrator = shadowOf(context.getSystemService(android.os.VibratorManager::class.java).defaultVibrator)
        audio.ringerMode = AudioManager.RINGER_MODE_VIBRATE
        val ringer = CallRinger(context)
        ringer.start()
        assertTrue(vibrator.isVibrating)
        ringer.stop()
        audio.ringerMode = AudioManager.RINGER_MODE_SILENT
        ringer.start()
        assertFalse(vibrator.isVibrating)
        ringer.stop()
    }

    @Test
    fun foregroundControllerStartsAndStopsTheService() = runTest {
        val controller = CallForegroundController(context, factory)
        val app = shadowOf(context as Application)
        controller.show(model(CallNotificationKind.INCOMING))
        assertEquals(CallForegroundService::class.java.name, app.nextStartedService.component?.className)
        controller.show(model(CallNotificationKind.ONGOING))
        assertEquals(CallForegroundService::class.java.name, app.nextStartedService.component?.className)
        assertEquals(CallNotificationKind.ONGOING, controller.current.value?.kind)

        controller.onForegroundStarted(CallServiceTypes.PHONE_CALL or CallServiceTypes.MEDIA_PROJECTION)
        assertTrue(controller.awaitMediaProjectionType(timeoutMs = 10))
        controller.stop("the call before")
        assertEquals(CallNotificationKind.ONGOING, controller.current.value?.kind)
        controller.stop("call-1")
        assertNull(controller.current.value)
        assertFalse(controller.awaitMediaProjectionType(timeoutMs = 10))
        assertEquals(CallForegroundService::class.java.name, app.nextStoppedService.component?.className)
    }

    @Test
    fun serviceStartsInForegroundWithGrantedTypesOrStopsWithoutACall() {
        shadowOf(context as Application).grantPermissions(Manifest.permission.RECORD_AUDIO, Manifest.permission.CAMERA)
        val controller = CallForegroundController(context, factory)
        val entryPoint = mockk<CallForegroundService.ServiceEntryPoint> { every { callForegroundController() } returns controller }
        mockkStatic(EntryPointAccessors::class)
        every { EntryPointAccessors.fromApplication(any(), CallForegroundService.ServiceEntryPoint::class.java) } returns entryPoint

        val idle = Robolectric.buildService(CallForegroundService::class.java, Intent()).create().startCommand(0, 1).get()
        assertTrue(shadowOf(idle).isStoppedBySelf)
        assertNull(idle.onBind(null))

        controller.show(model(CallNotificationKind.ONGOING).copy(screenSharing = true))
        val service = Robolectric.buildService(CallForegroundService::class.java, Intent()).create().startCommand(0, 2).get()
        val shadow = shadowOf(service)
        assertEquals(CallNotificationFactory.NOTIFICATION_ID, shadow.lastForegroundNotificationId)
        assertEquals(CallNotificationFactory.CHANNEL_ONGOING, shadow.lastForegroundNotification.channelId)
    }

    @Test
    fun aCallCancelledBeforeItsServiceStartsStillEntersTheForegroundBeforeStopping() {
        val controller = CallForegroundController(context, factory)
        val entryPoint = mockk<CallForegroundService.ServiceEntryPoint> { every { callForegroundController() } returns controller }
        mockkStatic(EntryPointAccessors::class)
        every { EntryPointAccessors.fromApplication(any(), CallForegroundService.ServiceEntryPoint::class.java) } returns entryPoint
        val app = shadowOf(context as Application)

        controller.show(model(CallNotificationKind.INCOMING))
        assertEquals(CallForegroundService::class.java.name, app.nextStartedService.component?.className)
        // Ringing is cancelled before the service ran: stopping it now would crash the app, so it stops itself.
        controller.stop("call-1")
        assertNull(app.nextStoppedService)
        val service = Robolectric.buildService(CallForegroundService::class.java, Intent()).create().startCommand(0, 1).get()
        val shadow = shadowOf(service)
        assertEquals(CallNotificationFactory.NOTIFICATION_ID, shadow.lastForegroundNotificationId)
        assertTrue(shadow.isForegroundStopped)
        assertTrue(shadow.isStoppedBySelf)
        assertFalse(runBlocking { controller.awaitMediaProjectionType(timeoutMs = 10) })

        // With the start handled, a later call stops its running service directly again.
        controller.show(model(CallNotificationKind.ONGOING))
        Robolectric.buildService(CallForegroundService::class.java, Intent()).create().startCommand(0, 2).get()
        controller.stop("call-1")
        assertEquals(CallForegroundService::class.java.name, app.nextStoppedService.component?.className)
    }

    @Test
    fun aRefusedServiceStillShowsTheIncomingCallAndTakesItDownAfterwards() {
        val refusing = object : ContextWrapper(context) {
            override fun startForegroundService(service: Intent): ComponentName = error("background start")
        }
        val controller = CallForegroundController(refusing, factory)
        val manager = shadowOf(context.getSystemService(NotificationManager::class.java))

        controller.show(model(CallNotificationKind.INCOMING))
        val posted = manager.getNotification(CallNotificationFactory.NOTIFICATION_ID)
        assertNotNull(posted.fullScreenIntent)
        controller.stop("call-1")
        assertEquals(0, manager.size())

        // Only a ringing call can be shown without the service; other refusals are the caller's to handle.
        assertThrows(IllegalStateException::class.java) { controller.show(model(CallNotificationKind.ONGOING)) }
    }

    @Test
    fun aSharedScreenCanBeStoppedFromTheNotification() {
        fun stopActions(model: CallNotificationModel) = factory.build(model).actions.orEmpty()
            .filter { shadowOf(it.actionIntent).savedIntent.action == CallIntents.ACTION_STOP_SHARING }
        val ongoing = model(CallNotificationKind.ONGOING)
        assertEquals(0, stopActions(ongoing).size)
        val stop = stopActions(ongoing.copy(screenSharing = true)).single()
        assertEquals("call-1", shadowOf(stop.actionIntent).savedIntent.getStringExtra(CallIntents.EXTRA_CALL_ID))
    }
}
