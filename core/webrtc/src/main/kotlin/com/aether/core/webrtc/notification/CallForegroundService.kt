package com.aether.core.webrtc.notification

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.aether.core.common.log.SafeLogger
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/** Foreground service types for a call (Phase 148). Pure so the API-level rules are unit-tested. */
object CallServiceTypes {
    const val PHONE_CALL = 0x04 // ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL
    const val CAMERA = 0x40 // ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
    const val MICROPHONE = 0x80 // ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
    const val MEDIA_PROJECTION = 0x20 // ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION

    /**
     * phoneCall is always declared; microphone/camera only once the permission is granted and the call is connected
     * (API 34 rejects types whose runtime permission is missing; API 29 only knows phoneCall).
     */
    fun forCall(
        sdk: Int,
        ringing: Boolean,
        video: Boolean,
        micGranted: Boolean,
        cameraGranted: Boolean,
        screenSharing: Boolean = false,
    ): Int {
        if (sdk < Build.VERSION_CODES.Q) return 0
        var types = PHONE_CALL
        // The projection consent was granted just before; Android 14 requires this type before getMediaProjection().
        if (screenSharing && !ringing) types = types or MEDIA_PROJECTION
        if (sdk >= Build.VERSION_CODES.R && !ringing) {
            if (micGranted) types = types or MICROPHONE
            if (video && cameraGranted) types = types or CAMERA
        }
        return types
    }
}

/** Holds the notification shown by [CallForegroundService] and starts/stops the service. */
@Singleton
class CallForegroundController @Inject constructor(
    @dagger.hilt.android.qualifiers.ApplicationContext private val context: Context,
    private val factory: CallNotificationFactory,
) {
    private val _current = MutableStateFlow<CallNotificationModel?>(null)
    private val activeTypes = MutableStateFlow(0)
    val current: StateFlow<CallNotificationModel?> = _current.asStateFlow()

    fun show(model: CallNotificationModel) {
        factory.ensureChannels()
        val wasRunning = _current.value != null
        _current.value = model
        val intent = Intent(context, CallForegroundService::class.java)
        if (wasRunning) context.startService(intent) else ContextCompat.startForegroundService(context, intent)
    }

    /** Waits until the service runs with the mediaProjection type (needed before screen capture starts). */
    suspend fun awaitMediaProjectionType(timeoutMs: Long = PROJECTION_TIMEOUT_MS): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return true
        return withTimeoutOrNull(timeoutMs) {
            activeTypes.first { it and CallServiceTypes.MEDIA_PROJECTION != 0 }
        } != null
    }

    internal fun onForegroundStarted(types: Int) {
        activeTypes.value = types
    }

    fun stop() {
        activeTypes.value = 0
        _current.value = null
        context.stopService(Intent(context, CallForegroundService::class.java))
    }

    internal fun notificationFor(model: CallNotificationModel) = factory.build(model)

    private companion object {
        const val PROJECTION_TIMEOUT_MS = 2_000L
    }
}

/**
 * Keeps the process alive and the microphone/camera accessible for the duration of a call
 * (`foregroundServiceType="phoneCall|microphone|camera|mediaProjection"`).
 */
class CallForegroundService : Service() {
    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface ServiceEntryPoint {
        fun callForegroundController(): CallForegroundController
    }

    private val controller by lazy {
        EntryPointAccessors.fromApplication(applicationContext, ServiceEntryPoint::class.java).callForegroundController()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val model = controller.current.value
        if (model == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        val types = CallServiceTypes.forCall(
            sdk = Build.VERSION.SDK_INT,
            ringing = model.kind == CallNotificationKind.INCOMING,
            video = model.video,
            micGranted = granted(android.Manifest.permission.RECORD_AUDIO),
            cameraGranted = granted(android.Manifest.permission.CAMERA),
            screenSharing = model.screenSharing,
        )
        if (startForegroundAs(model, types)) return START_NOT_STICKY
        // A type the OS refused (a background start of microphone/camera, a revoked permission): phoneCall alone.
        val fallback = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL else 0
        if (fallback != types && startForegroundAs(model, fallback)) return START_NOT_STICKY
        // Neither was allowed: the call goes on without the service rather than crashing the process.
        stopSelf()
        return START_NOT_STICKY
    }

    /**
     * ForegroundServiceStartNotAllowedException is an IllegalStateException; a type whose while-in-use permission is
     * missing throws SecurityException (Android 14+). Both are refusals of this attempt, not programming errors.
     */
    private fun startForegroundAs(model: CallNotificationModel, types: Int): Boolean = try {
        ServiceCompat.startForeground(this, CallNotificationFactory.NOTIFICATION_ID, controller.notificationFor(model), types)
        controller.onForegroundStarted(types)
        true
    } catch (e: IllegalStateException) {
        SafeLogger.w(TAG, e) { "startForeground with types=$types refused" }
        false
    } catch (e: SecurityException) {
        SafeLogger.w(TAG, e) { "startForeground with types=$types not permitted" }
        false
    }

    private fun granted(permission: String) = checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    private companion object {
        const val TAG = "CallFgs"
    }
}
