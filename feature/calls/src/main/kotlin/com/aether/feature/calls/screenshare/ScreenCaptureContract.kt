package com.aether.feature.calls.screenshare

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import com.aether.core.webrtc.screenshare.ScreenShareRequest

/**
 * Phase 155 entry: the system MediaProjection consent dialog as an Activity Result contract. The output is the
 * consent token (`null` when the user cancels), which [ScreenShareRequest] hands to the capturer.
 */
class ScreenCaptureContract : ActivityResultContract<Unit, Intent?>() {
    override fun createIntent(context: Context, input: Unit): Intent =
        context.getSystemService(MediaProjectionManager::class.java).createScreenCaptureIntent()
            // Opening the dialog is not leaving the call: before Android 12 the call would shrink into its small window.
            .addFlags(Intent.FLAG_ACTIVITY_NO_USER_ACTION)

    override fun parseResult(resultCode: Int, intent: Intent?): Intent? = intent.takeIf { resultCode == Activity.RESULT_OK }
}

/** Whether "share screen and audio" can be offered (other apps' playback capture needs Android 10). */
fun systemAudioShareSupported(sdkInt: Int = Build.VERSION.SDK_INT): Boolean = sdkInt >= Build.VERSION_CODES.Q

/** Launches the consent dialog; [onConsent] receives the request with the user's audio choice. */
class ScreenShareLauncher internal constructor(private val launch: (Boolean) -> Unit) {
    fun launch(withSystemAudio: Boolean) = launch.invoke(withSystemAudio)
}

@Composable
fun rememberScreenShareLauncher(onConsent: (ScreenShareRequest) -> Unit): ScreenShareLauncher {
    val callback by rememberUpdatedState(onConsent)
    var withAudio by rememberSaveable { mutableStateOf(false) }
    val launcher = rememberLauncherForActivityResult(ScreenCaptureContract()) { data ->
        if (data != null) callback(ScreenShareRequest(data, withAudio))
    }
    return remember(launcher) {
        ScreenShareLauncher { audio ->
            withAudio = audio
            launcher.launch(Unit)
        }
    }
}
