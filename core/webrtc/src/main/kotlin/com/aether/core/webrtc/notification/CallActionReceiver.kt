package com.aether.core.webrtc.notification

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.aether.core.webrtc.group.GroupCallManager
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent

/** Actions from notifications and PiP RemoteActions; implemented by the call managers. */
interface CallActionHandler {
    fun decline(callId: String)
    fun hangUp(callId: String)
    fun toggleMute(callId: String)
    fun stopScreenShare(callId: String)

    /** Ends the running call and takes the one that waits. */
    fun answerWaiting(callId: String) = Unit
}

/** Receives Decline / Hang up / Mute from call notifications and Picture-in-Picture controls. */
class CallActionReceiver : BroadcastReceiver() {
    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface ReceiverEntryPoint {
        fun callActionHandler(): CallActionHandler
        fun groupCalls(): GroupCallManager
    }

    override fun onReceive(context: Context, intent: Intent) {
        val callId = intent.getStringExtra(CallIntents.EXTRA_CALL_ID) ?: return
        val calls = EntryPointAccessors.fromApplication(context.applicationContext, ReceiverEntryPoint::class.java)
        // Each ignores the ids of the other's calls.
        listOf(calls.callActionHandler(), calls.groupCalls()).forEach { handler ->
            when (intent.action) {
                CallIntents.ACTION_ANSWER_WAITING -> handler.answerWaiting(callId)
                CallIntents.ACTION_DECLINE -> handler.decline(callId)
                CallIntents.ACTION_HANG_UP -> handler.hangUp(callId)
                CallIntents.ACTION_TOGGLE_MUTE -> handler.toggleMute(callId)
                CallIntents.ACTION_STOP_SHARING -> handler.stopScreenShare(callId)
            }
        }
    }
}
