package com.aether.core.webrtc.pip

import android.app.Activity
import android.app.PictureInPictureParams
import android.app.RemoteAction
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.drawable.Icon
import android.os.Build
import android.util.Rational
import com.aether.core.common.log.SafeLogger
import com.aether.core.webrtc.notification.CallNotificationFactory
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Builds and applies `PictureInPictureParams` for the call Activity (Phase 152). The Activity (in `:feature:calls`)
 * must declare `android:supportsPictureInPicture="true"` and `configChanges="screenSize|smallestScreenSize|
 * screenLayout|orientation"`, call [update] whenever [CallPipSpec] changes (so Android 12+ auto-enters PiP on Home) and
 * [enter] from `onUserLeaveHint()` on Android 8–11. The Mute / Hang up actions are broadcasts handled by
 * `CallActionReceiver`, exactly like the notification buttons.
 */
@Singleton
class CallPipController @Inject constructor(
    @ApplicationContext private val context: Context,
    private val notifications: CallNotificationFactory,
) {
    val supported: Boolean
        get() = context.packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)

    fun params(spec: CallPipSpec): PictureInPictureParams {
        val actions = spec.actions.map { action ->
            val icon = Icon.createWithResource(context, action.iconRes)
            val title = context.getString(action.title)
            RemoteAction(icon, title, title, notifications.broadcast(spec.callId, action.action))
        }
        val builder = PictureInPictureParams.Builder()
            .setAspectRatio(Rational(spec.aspectNumerator, spec.aspectDenominator))
            .setActions(actions)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setAutoEnterEnabled(spec.autoEnter)
            builder.setSeamlessResizeEnabled(true)
        }
        return builder.build()
    }

    /** Applies (or clears, when [spec] is `null`) the Activity's PiP params. */
    fun update(activity: Activity, spec: CallPipSpec?) {
        if (!supported) return
        val params = spec?.let(::params) ?: disabledParams()
        activity.setPictureInPictureParams(params)
    }

    /** Explicit entry for Android 8–11 (`onUserLeaveHint`); returns whether the window went into PiP. */
    fun enter(activity: Activity, spec: CallPipSpec?): Boolean {
        if (!supported || spec == null) return false
        return try {
            activity.enterPictureInPictureMode(params(spec))
        } catch (e: IllegalStateException) {
            SafeLogger.w(TAG, e) { "PiP refused" }
            false
        }
    }

    private fun disabledParams(): PictureInPictureParams {
        val builder = PictureInPictureParams.Builder().setActions(emptyList())
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) builder.setAutoEnterEnabled(false)
        return builder.build()
    }

    private companion object {
        const val TAG = "CallPip"
    }
}
