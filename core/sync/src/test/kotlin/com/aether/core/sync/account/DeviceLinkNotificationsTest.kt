package com.aether.core.sync.account

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import androidx.core.app.NotificationCompat
import androidx.test.core.app.ApplicationProvider
import com.aether.core.crypto.device.DevicePlatformKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowBuild

@RunWith(RobolectricTestRunner::class)
class DeviceLinkNotificationsTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private val manager = app.getSystemService(NotificationManager::class.java)

    @Test
    fun `posts a high importance alert naming the new device`() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        DeviceLinkNotifications(app).deviceLinked(3, "Galaxy Tab")

        val channel = manager.getNotificationChannel(DeviceLinkNotifications.CHANNEL_ID)
        assertNotNull(channel)
        assertEquals(NotificationManager.IMPORTANCE_HIGH, channel.importance)
        val posted = shadowOf(manager).allNotifications.single()
        assertEquals(DeviceLinkNotifications.CHANNEL_ID, posted.channelId)
        assertEquals(NotificationCompat.CATEGORY_STATUS, posted.category)
        val text = posted.extras.getCharSequence(NotificationCompat.EXTRA_TEXT).toString()
        assertTrue(text.startsWith("دستگاه Galaxy Tab اکنون می‌تواند پیام‌های شما را بخواند"))
    }

    @Test
    fun `an unnamed device gets the generic text and the channel is created once`() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val alerts = DeviceLinkNotifications(app)
        alerts.deviceLinked(4, null)
        alerts.deviceLinked(5, null)
        assertEquals(1, manager.notificationChannels.size)
        val texts = shadowOf(manager).allNotifications.map { it.extras.getCharSequence(NotificationCompat.EXTRA_TEXT).toString() }
        assertEquals(2, texts.size)
        assertTrue(texts.all { it.startsWith("دستگاه تازه‌ای اکنون می‌تواند پیام‌های شما را بخواند") })
    }

    @Test
    fun `nothing is posted without the notification permission`() {
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        DeviceLinkNotifications(app).deviceLinked(3, "Galaxy Tab")
        assertTrue(shadowOf(manager).allNotifications.isEmpty())
        assertNotNull(manager.getNotificationChannel(DeviceLinkNotifications.CHANNEL_ID))
    }

    @Test
    fun `self label combines maker and model without repeating the maker`() {
        ShadowBuild.setManufacturer("google")
        ShadowBuild.setModel("Pixel 9")
        assertEquals("Google Pixel 9", DeviceLinkNotifications.selfLabel().name)
        assertEquals(DevicePlatformKind.Android, DeviceLinkNotifications.selfLabel().platform)

        ShadowBuild.setManufacturer("samsung")
        ShadowBuild.setModel("Samsung Galaxy S25")
        assertEquals("Samsung Galaxy S25", DeviceLinkNotifications.selfLabel().name)

        ShadowBuild.setManufacturer("")
        ShadowBuild.setModel("")
        assertEquals("Android", DeviceLinkNotifications.selfLabel().name)
    }
}
