package com.aether.app.net

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.aether.app.MainActivity
import com.aether.app.R
import com.aether.core.common.log.SafeLogger

/**
 * Push-free foreground keepalive service for Stealth / Iran Blackout Mode.
 *
 * Keeps the process eligible to hold its persistent encrypted stealth bridge socket across Doze when
 * Firebase Cloud Messaging (FCM) and UnifiedPush are blocked or unavailable.
 */
class StealthKeepaliveService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        promoteToForeground()
        return START_STICKY
    }

    private fun promoteToForeground() {
        ensureChannel()
        val launchIntent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        val contentIntent = PendingIntent.getActivity(
            this,
            0,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(getString(R.string.stealth_keepalive_title))
            .setContentText(getString(R.string.stealth_keepalive_body))
            .setOngoing(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setContentIntent(contentIntent)
            .build()
        val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING
        } else {
            0
        }
        try {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, fgsType)
        } catch (e: IllegalStateException) {
            SafeLogger.w(TAG, e) { "unable to promote stealth keepalive to foreground" }
            stopSelf()
        } catch (e: SecurityException) {
            SafeLogger.w(TAG, e) { "missing permission for stealth keepalive foreground service" }
            stopSelf()
        }
    }

    private fun ensureChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.stealth_keepalive_channel_name),
            NotificationManager.IMPORTANCE_MIN,
        ).apply {
            setShowBadge(false)
            enableLights(false)
            enableVibration(false)
            setSound(null, null)
        }
        manager.createNotificationChannel(channel)
    }

    companion object {
        private const val TAG = "StealthKeepalive"
        const val CHANNEL_ID = "aether_stealth_keepalive"
        private const val NOTIFICATION_ID = 41_320

        fun start(context: Context) {
            val intent = Intent(context, StealthKeepaliveService::class.java)
            try {
                ContextCompat.startForegroundService(context, intent)
            } catch (e: IllegalStateException) {
                SafeLogger.w(TAG, e) { "deferred stealth keepalive start due to background FGS restriction" }
            } catch (e: SecurityException) {
                SafeLogger.w(TAG, e) { "could not start stealth keepalive service" }
            }
        }

        fun stop(context: Context) {
            runCatching {
                context.stopService(Intent(context, StealthKeepaliveService::class.java))
            }
        }
    }
}
