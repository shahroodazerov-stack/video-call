package com.aether.core.webrtc.notification

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.media.AudioAttributes
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import androidx.core.app.Person
import androidx.core.graphics.drawable.IconCompat
import com.aether.core.webrtc.R
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Builds call notifications (Phase 148): `Notification.CallStyle` on API 31+ (system-styled Answer/Decline, ranked
 * above everything else, shown as a heads-up on the lock screen), `NotificationCompat.CallStyle` below. Incoming calls
 * carry a full-screen intent into [CallActivityContract.callActivity].
 */
@Singleton
class CallNotificationFactory @Inject constructor(
    @ApplicationContext private val context: Context,
    private val activityContract: CallActivityContract,
) {
    fun ensureChannels() {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val incoming = NotificationChannel(
            CHANNEL_INCOMING,
            context.getString(R.string.webrtc_channel_incoming),
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = context.getString(R.string.webrtc_channel_incoming_description)
            // The ringtone and heartbeat vibration are played by CallRinger, so the channel itself stays silent.
            setSound(null, null)
            enableVibration(false)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            // Calls from starred / repeat callers may ring through Do Not Disturb when the user allows it.
            setBypassDnd(true)
        }
        val ongoing = NotificationChannel(
            CHANNEL_ONGOING,
            context.getString(R.string.webrtc_channel_ongoing),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = context.getString(R.string.webrtc_channel_ongoing_description)
            setSound(null, null as AudioAttributes?)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        manager.createNotificationChannels(listOf(incoming, ongoing))
    }

    fun build(model: CallNotificationModel): Notification =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) buildPlatform(model) else buildCompat(model)

    @RequiresApi(Build.VERSION_CODES.S)
    private fun buildPlatform(model: CallNotificationModel): Notification {
        val person = android.app.Person.Builder()
            .setName(model.peerName)
            .setImportant(true)
            .apply { model.avatar?.let { setIcon(Icon.createWithAdaptiveBitmap(it)) } }
            .build()
        val style = when (model.kind) {
            CallNotificationKind.INCOMING -> Notification.CallStyle.forIncomingCall(person, decline(model), answer(model))
            CallNotificationKind.OUTGOING, CallNotificationKind.ONGOING -> Notification.CallStyle.forOngoingCall(person, hangUp(model))
        }.setIsVideo(model.video)
        val builder = Notification.Builder(context, channelOf(model))
            .setSmallIcon(R.drawable.ic_call_aether)
            .setStyle(style)
            .setCategory(Notification.CATEGORY_CALL)
            .setOngoing(true)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setContentIntent(open(model, CallIntents.ACTION_SHOW_ONGOING))
            .addPerson(person)
        if (model.kind == CallNotificationKind.INCOMING) {
            builder.setFullScreenIntent(open(model, CallIntents.ACTION_SHOW_INCOMING), true)
        } else {
            builder.addAction(Notification.Action.Builder(muteIcon(model), muteLabel(model), toggleMute(model)).build())
            if (model.screenSharing) {
                val icon = Icon.createWithResource(context, R.drawable.ic_call_stop_sharing)
                builder.addAction(Notification.Action.Builder(icon, stopSharingLabel(), stopSharing(model)).build())
            }
            model.connectedAtMillis?.let { builder.setWhen(it).setUsesChronometer(true).setShowWhen(true) }
        }
        return builder.build()
    }

    private fun buildCompat(model: CallNotificationModel): Notification {
        val person = Person.Builder()
            .setName(model.peerName)
            .setImportant(true)
            .apply { model.avatar?.let { setIcon(IconCompat.createWithAdaptiveBitmap(it)) } }
            .build()
        val style = when (model.kind) {
            CallNotificationKind.INCOMING -> NotificationCompat.CallStyle.forIncomingCall(person, decline(model), answer(model))
            else -> NotificationCompat.CallStyle.forOngoingCall(person, hangUp(model))
        }.setIsVideo(model.video)
        val builder = NotificationCompat.Builder(context, channelOf(model))
            .setSmallIcon(R.drawable.ic_call_aether)
            .setStyle(style)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setPriority(priorityOf(model))
            .setOngoing(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setContentIntent(open(model, CallIntents.ACTION_SHOW_ONGOING))
            .addPerson(person)
        if (model.kind == CallNotificationKind.INCOMING) {
            builder.setFullScreenIntent(open(model, CallIntents.ACTION_SHOW_INCOMING), true)
        } else {
            builder.addAction(NotificationCompat.Action(muteIconRes(model), muteLabel(model), toggleMute(model)))
            if (model.screenSharing) {
                builder.addAction(NotificationCompat.Action(R.drawable.ic_call_stop_sharing, stopSharingLabel(), stopSharing(model)))
            }
            model.connectedAtMillis?.let { builder.setWhen(it).setUsesChronometer(true).setShowWhen(true) }
        }
        return builder.build()
    }

    private fun priorityOf(model: CallNotificationModel) =
        if (model.kind == CallNotificationKind.INCOMING) NotificationCompat.PRIORITY_MAX else NotificationCompat.PRIORITY_LOW

    private fun channelOf(model: CallNotificationModel) =
        if (model.kind == CallNotificationKind.INCOMING) CHANNEL_INCOMING else CHANNEL_ONGOING

    /** Answer opens the Activity directly (API 31+ forbids notification trampolines through receivers). */
    private fun answer(model: CallNotificationModel): PendingIntent = open(model, CallIntents.ACTION_ANSWER)

    private fun open(model: CallNotificationModel, action: String): PendingIntent {
        val intent = Intent(context, activityContract.callActivity)
            .setAction(action)
            .putExtra(CallIntents.EXTRA_CALL_ID, model.callId)
            .putExtra(CallIntents.EXTRA_WITH_VIDEO, model.video)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        return PendingIntent.getActivity(context, requestCode(model, action), intent, FLAGS)
    }

    private fun decline(model: CallNotificationModel) = broadcast(model, CallIntents.ACTION_DECLINE)
    private fun hangUp(model: CallNotificationModel) = broadcast(model, CallIntents.ACTION_HANG_UP)
    private fun toggleMute(model: CallNotificationModel) = broadcast(model, CallIntents.ACTION_TOGGLE_MUTE)
    private fun stopSharing(model: CallNotificationModel) = broadcast(model, CallIntents.ACTION_STOP_SHARING)
    private fun stopSharingLabel() = context.getString(R.string.webrtc_stop_sharing)

    fun broadcast(model: CallNotificationModel, action: String): PendingIntent = broadcast(model.callId, action)

    fun broadcast(callId: String, action: String): PendingIntent {
        val intent = Intent(context, CallActionReceiver::class.java).setAction(action).putExtra(CallIntents.EXTRA_CALL_ID, callId)
        return PendingIntent.getBroadcast(context, (callId + action).hashCode(), intent, FLAGS)
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun muteIcon(model: CallNotificationModel) = Icon.createWithResource(context, muteIconRes(model))

    private fun muteIconRes(model: CallNotificationModel) = if (model.muted) R.drawable.ic_call_mic_off else R.drawable.ic_call_mic
    private fun muteLabel(model: CallNotificationModel) =
        context.getString(if (model.muted) R.string.webrtc_unmute else R.string.webrtc_mute)
    private fun requestCode(model: CallNotificationModel, action: String) = (model.callId + action).hashCode()

    companion object {
        const val CHANNEL_INCOMING = "aether_calls_incoming"
        const val CHANNEL_ONGOING = "aether_calls_ongoing"
        const val NOTIFICATION_ID = 0xCA11
        private const val FLAGS = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    }
}
