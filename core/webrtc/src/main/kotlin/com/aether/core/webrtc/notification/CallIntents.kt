package com.aether.core.webrtc.notification

import android.app.Activity
import android.os.Build

/**
 * Intent contract between the calling engine and the call screens that `:app` / `:feature:calls` host.
 * The engine launches [CallActivityContract.callActivity] with one of the actions below and [EXTRA_CALL_ID].
 */
object CallIntents {
    const val ACTION_SHOW_INCOMING = "com.aether.call.action.SHOW_INCOMING"
    const val ACTION_ANSWER = "com.aether.call.action.ANSWER"
    const val ACTION_SHOW_ONGOING = "com.aether.call.action.SHOW_ONGOING"
    const val ACTION_ANSWER_WAITING = "com.aether.call.action.ANSWER_WAITING"
    const val ACTION_SHOW_HISTORY = "com.aether.call.action.SHOW_HISTORY"
    const val ACTION_DECLINE = "com.aether.call.action.DECLINE"
    const val ACTION_HANG_UP = "com.aether.call.action.HANG_UP"
    const val ACTION_TOGGLE_MUTE = "com.aether.call.action.TOGGLE_MUTE"
    const val ACTION_STOP_SHARING = "com.aether.call.action.STOP_SHARING"
    const val EXTRA_CALL_ID = "com.aether.call.extra.CALL_ID"
    const val EXTRA_WITH_VIDEO = "com.aether.call.extra.WITH_VIDEO"
}

/** Bound in `:app`: the single-task Activity that renders incoming / in-call UI (lock-screen capable). */
interface CallActivityContract {
    val callActivity: Class<out Activity>
}

/**
 * Lock-screen behaviour for the call Activity (Phase 148): call from `onCreate` of the Activity bound in
 * [CallActivityContract]. Shows over the keyguard and turns the screen on for ringing calls.
 */
object LockScreenCallWindow {
    fun apply(activity: Activity) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            activity.setShowWhenLocked(true)
            activity.setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            activity.window.addFlags(
                android.view.WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    android.view.WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON or
                    android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
            )
        }
    }

    /** Asks the keyguard to go away once the user answered (secure keyguards prompt for credentials). */
    fun dismissKeyguard(activity: Activity) {
        val keyguard = activity.getSystemService(android.app.KeyguardManager::class.java) ?: return
        keyguard.requestDismissKeyguard(activity, null)
    }

    /** Restores normal behaviour when the call ends so the Activity does not linger over the keyguard. */
    fun clear(activity: Activity) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            activity.setShowWhenLocked(false)
            activity.setTurnScreenOn(false)
        }
    }
}
