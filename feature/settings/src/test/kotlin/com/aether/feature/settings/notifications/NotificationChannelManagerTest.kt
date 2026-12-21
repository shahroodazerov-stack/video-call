package com.aether.feature.settings.notifications

import android.app.NotificationManager
import android.content.Context
import android.media.AudioAttributes
import androidx.test.core.app.ApplicationProvider
import com.aether.core.database.prefs.NotificationPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** The planned channels reach the system with notification (not deprecated "instant communication") audio usage. */
@RunWith(RobolectricTestRunner::class)
class NotificationChannelManagerTest {
    @Test
    fun channelsAreCreatedWithNotificationAudio() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        NotificationChannelManager(context).sync(NotificationPreferences(), emptyMap())
        val channels = context.getSystemService(NotificationManager::class.java).notificationChannels
        assertTrue(channels.isNotEmpty())
        channels.filter { it.sound != null }.forEach { channel ->
            assertEquals(channel.id, AudioAttributes.USAGE_NOTIFICATION, channel.audioAttributes.usage)
        }
    }
}
