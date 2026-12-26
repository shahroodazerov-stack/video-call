package com.aether.core.webrtc.notification

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.graphics.drawable.Icon
import com.aether.core.webrtc.R
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject

/** Someone calls during a call: a heads-up with its own sound, which leaves the running call's notification alone. */
class CallWaitingNotifier @Inject constructor(
    @ApplicationContext private val context: Context,
    private val factory: CallNotificationFactory,
) {
    private val manager get() = context.getSystemService(NotificationManager::class.java)

    fun show(model: CallNotificationModel) {
        val manager = manager ?: return
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL,
                context.getString(R.string.webrtc_channel_waiting),
                NotificationManager.IMPORTANCE_HIGH,
            ),
        )
        val notification = Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_call_aether)
            .setContentTitle(context.getString(if (model.video) R.string.webrtc_incoming_video else R.string.webrtc_incoming_voice))
            .setContentText(model.peerName)
            .setCategory(Notification.CATEGORY_CALL)
            .setOngoing(true)
            .addAction(action(model, context.getString(R.string.webrtc_decline), CallIntents.ACTION_DECLINE))
            .addAction(action(model, context.getString(R.string.webrtc_end_and_answer), CallIntents.ACTION_ANSWER_WAITING))
            .build()
        manager.notify(model.callId, ID, notification)
    }

    fun clear(callId: String) {
        manager?.cancel(callId, ID)
    }

    private fun action(model: CallNotificationModel, label: String, action: String) = Notification.Action.Builder(
        Icon.createWithResource(context, R.drawable.ic_call_aether),
        label,
        factory.broadcast(model.callId, action),
    ).build()

    companion object {
        const val CHANNEL = "aether_calls_waiting"
        const val ID = 0xCA13
    }
}
