package com.aether.core.sync.location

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
import com.aether.core.common.log.SafeLogger
import com.aether.core.sync.R
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent

/**
 * Keeps the process (and its location updates) alive while a live share runs with the app in the background. The
 * tracking itself lives in [LiveLocationRepository]; this service only holds the ongoing "Sharing live location"
 * notification that Android requires for background location (`foregroundServiceType="location"`).
 */
class LiveLocationService : Service() {
    /** Resolved only when "Stop sharing" is tapped, so the service itself needs no injection. */
    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface Locations {
        fun liveLocations(): LiveLocationRepository
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP_SHARING) {
            // The user tapped "Stop sharing": end every share for everyone; the keeper then stops this service.
            EntryPointAccessors.fromApplication(applicationContext, Locations::class.java).liveLocations().requestStopAll()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_STOP) {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        ensureChannel(this)
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_live_location)
            .setContentTitle(getString(R.string.live_location_notification_title))
            .setContentText(getString(R.string.live_location_notification_text))
            .setOngoing(true)
            .setCategory(NotificationCompat.CATEGORY_LOCATION_SHARING)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .apply { packageManager.getLaunchIntentForPackage(packageName)?.let { setContentIntent(activity(it)) } }
            .addAction(0, getString(R.string.live_location_stop), stopSharingIntent())
            .build()
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION else 0
        runCatching { ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, type) }
            .onFailure {
                // Android 14+ refuses a location FGS without a location grant: sharing continues while the app is visible.
                SafeLogger.w(TAG, it) { "live location foreground service not started" }
                stopSelf()
            }
        return START_STICKY
    }

    private fun activity(launch: Intent): PendingIntent =
        PendingIntent.getActivity(this, REQUEST_OPEN, launch, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    private fun stopSharingIntent(): PendingIntent = PendingIntent.getService(
        this,
        REQUEST_STOP,
        Intent(this, LiveLocationService::class.java).setAction(ACTION_STOP_SHARING),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    companion object {
        private const val TAG = "LiveLocationService"
        private const val ACTION_STOP_SHARING = "com.aether.core.sync.location.STOP_SHARING"
        private const val REQUEST_OPEN = 1
        private const val REQUEST_STOP = 2
        private const val CHANNEL_ID = "aether.live_location"
        private const val NOTIFICATION_ID = 0x10CA
        private const val ACTION_STOP = "com.aether.core.sync.location.STOP"

        private fun ensureChannel(context: Context) {
            val manager = context.getSystemService(NotificationManager::class.java) ?: return
            if (manager.getNotificationChannel(CHANNEL_ID) != null) return
            val channel = NotificationChannel(
                CHANNEL_ID,
                context.getString(R.string.live_location_channel),
                NotificationManager.IMPORTANCE_LOW,
            )
            manager.createNotificationChannel(channel)
        }

        /** [LiveLocationKeeper] backed by this service. */
        fun keeper(context: Context): LiveLocationKeeper = LiveLocationKeeper { active ->
            val intent = Intent(context, LiveLocationService::class.java)
            runCatching {
                if (active) {
                    ContextCompat.startForegroundService(context, intent)
                } else {
                    context.startService(intent.setAction(ACTION_STOP))
                }
            }.onFailure { SafeLogger.w(TAG, it) { "live location service state change refused" } }
        }
    }
}
