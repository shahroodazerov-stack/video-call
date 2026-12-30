package com.aether.core.sync.location

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import android.os.BatteryManager
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

/** The live-location foreground service, its keeper and the low-battery signal that halves the update rate. */
@RunWith(RobolectricTestRunner::class)
class LiveLocationAndroidTest {
    private val app: Application = ApplicationProvider.getApplicationContext()

    @Test
    fun startingTheServicePostsAnOngoingLocationNotification() {
        val controller = Robolectric.buildService(LiveLocationService::class.java, Intent(app, LiveLocationService::class.java)).create()
        val service = controller.get()
        assertEquals(android.app.Service.START_STICKY, service.onStartCommand(Intent(), 0, 1))
        val shadow = shadowOf(service)
        val notification = shadow.lastForegroundNotification
        assertEquals(NotificationCompat.CATEGORY_LOCATION_SHARING, notification.category)
        assertTrue(notification.flags and Notification.FLAG_ONGOING_EVENT != 0)
        assertEquals("توقف هم‌رسانی", notification.actions.single().title.toString())
        val manager = app.getSystemService(NotificationManager::class.java)
        assertEquals(NotificationManager.IMPORTANCE_LOW, manager.getNotificationChannel("aether.live_location").importance)
        assertEquals(null, service.onBind(Intent()))

        val stop = Intent("com.aether.core.sync.location.STOP")
        assertEquals(android.app.Service.START_NOT_STICKY, service.onStartCommand(stop, 0, 2))
        assertTrue(shadow.isStoppedBySelf)
    }

    @Test
    fun keeperStartsAndStopsTheService() {
        val keeper = LiveLocationService.keeper(app)
        keeper.onSharesChanged(true)
        val started = shadowOf(app).nextStartedService
        assertEquals(LiveLocationService::class.java.name, started.component!!.className)
        keeper.onSharesChanged(false)
        val stopped = shadowOf(app).nextStartedService
        assertEquals("com.aether.core.sync.location.STOP", stopped.action)
    }

    @Test
    fun batterySignalFollowsPowerSaverAndCharge(): Unit = runBlocking {
        val power = shadowOf(app.getSystemService(PowerManager::class.java))
        val battery = shadowOf(app.getSystemService(BatteryManager::class.java))
        battery.setIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY, 80)
        battery.setIsCharging(false)
        val values = async(start = CoroutineStart.UNDISPATCHED) { batteryLowSignal(app).take(3).toList() }
        yield()
        battery.setIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY, 10)
        app.sendBroadcast(Intent(Intent.ACTION_BATTERY_LOW).setPackage(app.packageName))
        shadowOf(android.os.Looper.getMainLooper()).idle()
        yield()
        battery.setIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY, 10)
        battery.setIsCharging(true)
        power.setIsPowerSaveMode(false)
        app.sendBroadcast(Intent(Intent.ACTION_POWER_CONNECTED).setPackage(app.packageName))
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals(listOf(false, true, false), values.await())
    }
}
