package com.aether.core.webrtc.notification

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import com.aether.core.webrtc.R
import com.aether.core.webrtc.session.CallDirectionKind
import com.aether.core.webrtc.session.CallEndReason
import com.aether.core.webrtc.session.CallLifecycleListener
import com.aether.core.webrtc.session.EndedCall
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject

/** Leaves "Missed call" behind for a call that rang, or should have, and was not taken on any device. */
class MissedCallNotifier @Inject constructor(@ApplicationContext private val context: Context) : CallLifecycleListener {
    override fun onCallEnded(call: EndedCall) {
        if (call.direction != CallDirectionKind.INCOMING || call.reason != CallEndReason.MISSED) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL,
                context.getString(R.string.webrtc_channel_missed),
                NotificationManager.IMPORTANCE_DEFAULT,
            ),
        )
        val kind = context.getString(
            when {
                call.group -> R.string.webrtc_missed_group
                call.video -> R.string.webrtc_missed_video
                else -> R.string.webrtc_missed_voice
            },
        )
        val builder = Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_call_aether)
            .setContentTitle(kind)
            .setContentText(call.peer.displayName)
            .setCategory(Notification.CATEGORY_MISSED_CALL)
            // A lock screen that hides private content shows that a call was missed, not from whom.
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setPublicVersion(
                Notification.Builder(context, CHANNEL).setSmallIcon(R.drawable.ic_call_aether).setContentTitle(kind).build(),
            )
            .setWhen(call.endedAtMillis)
            .setShowWhen(true)
            .setAutoCancel(true)
        // To the call history, where the call can be returned with one tap.
        context.packageManager.getLaunchIntentForPackage(context.packageName)?.setAction(CallIntents.ACTION_SHOW_HISTORY)?.let {
            builder.setContentIntent(PendingIntent.getActivity(context, 0, it, PendingIntent.FLAG_IMMUTABLE))
        }
        manager.notify(call.callId, ID, builder.build())
    }

    fun clearAll() {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        manager.activeNotifications.filter { it.id == ID }.forEach { manager.cancel(it.tag, ID) }
    }

    companion object {
        const val CHANNEL = "aether_calls_missed"
        const val ID = 0xCA12
    }
}
