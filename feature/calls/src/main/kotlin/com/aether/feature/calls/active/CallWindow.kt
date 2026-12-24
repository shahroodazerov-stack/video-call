package com.aether.feature.calls.active

import android.os.PowerManager
import androidx.activity.compose.LocalActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import com.aether.core.webrtc.audio.AudioRoute
import com.aether.core.webrtc.notification.LockScreenCallWindow

/** Held to the ear: the screen goes dark near the face, so a cheek cannot mute or hang up. */
internal fun CallScreenUiModel.atTheEar(): Boolean =
    controlsEnabled && audioRoute == AudioRoute.EARPIECE && !remoteVideoVisible && !localVideoOn

/** Nobody touches the phone during a video call, but it is being watched. */
internal fun CallScreenUiModel.watched(): Boolean = controlsEnabled && (remoteVideoVisible || localVideoOn)

/**
 * How the call screen treats the display: over the lock screen while it is open and never after it (the rest of the app
 * must not stay readable on a locked phone), dark at the ear, awake during video.
 */
@Composable
internal fun CallWindow(model: CallScreenUiModel?) {
    val activity = LocalActivity.current
    DisposableEffect(activity) {
        activity?.let(LockScreenCallWindow::apply)
        onDispose { if (activity != null && !activity.isChangingConfigurations) LockScreenCallWindow.clear(activity) }
    }
    val view = LocalView.current
    val watched = model?.watched() == true
    DisposableEffect(view, watched) {
        view.keepScreenOn = watched
        onDispose { view.keepScreenOn = false }
    }
    val context = LocalContext.current
    val atTheEar = model?.atTheEar() == true
    DisposableEffect(context, atTheEar) {
        val power = context.getSystemService(PowerManager::class.java)
        val lock = power?.takeIf { atTheEar && it.isWakeLockLevelSupported(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK) }
            ?.newWakeLock(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK, "aether:call-proximity")
            ?.apply { acquire(MAX_CALL_MS) }
        onDispose { if (lock?.isHeld == true) lock.release(PowerManager.RELEASE_FLAG_WAIT_FOR_NO_PROXIMITY) }
    }
}

private const val MAX_CALL_MS = 12 * 60 * 60 * 1_000L
