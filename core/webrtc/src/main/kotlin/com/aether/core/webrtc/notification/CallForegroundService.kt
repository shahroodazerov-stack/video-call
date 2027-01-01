package com.aether.core.webrtc.notification

import android.app.NotificationManager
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
import java.util.concurrent.atomic.AtomicBoolean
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

    /** The last model shown: the notification a service that must still enter the foreground (see [stop]) uses. */
    @Volatile internal var lastShown: CallNotificationModel? = null
        private set

    /** A startForegroundService() whose service has not called startForeground() yet. */
    private val foregroundPending = AtomicBoolean(false)

    /** The OS refused the service, so the incoming call was posted as a plain notification. */
    @Volatile private var postedWithoutService = false

    fun show(model: CallNotificationModel) {
        factory.ensureChannels()
        // A service that was refused is not running: it has to be asked for in the foreground again.
        val wasRunning = _current.value != null && !postedWithoutService
        lastShown = model
        _current.value = model
        val intent = Intent(context, CallForegroundService::class.java)
        if (wasRunning) {
            context.startService(intent)
        } else {
            // The ringing is over (answered, or another call took over); the service posts its own if it starts.
            cancelWithoutService()
            foregroundPending.set(true)
            try {
                ContextCompat.startForegroundService(context, intent)
            } catch (e: IllegalStateException) {
                // Not started (a background start on Android 12+): nothing is pending.
                foregroundPending.set(false)
                SafeLogger.w(TAG, e) { "call service refused" }
                if (!postWithoutService(model)) throw e
            }
        }
    }

    /**
     * The phone has to show a ringing call even when the service may not start (the app is in the background and no
     * high-priority push opened a window for it): the notification and its full-screen intent need no service. Only an
     * incoming call can be posted so, as Android refuses a CallStyle notification that has neither.
     */
    internal fun postWithoutService(model: CallNotificationModel): Boolean {
        if (model.kind != CallNotificationKind.INCOMING) return false
        val manager = context.getSystemService(NotificationManager::class.java) ?: return false
        manager.notify(CallNotificationFactory.NOTIFICATION_ID, factory.build(model))
        postedWithoutService = true
        return true
    }

    private fun cancelWithoutService() {
        if (!postedWithoutService) return
        postedWithoutService = false
        context.getSystemService(NotificationManager::class.java)?.cancel(CallNotificationFactory.NOTIFICATION_ID)
    }

    /** Waits until the service runs with the mediaProjection type (needed before screen capture starts). */
    suspend fun awaitMediaProjectionType(timeoutMs: Long = PROJECTION_TIMEOUT_MS): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return true
        return withTimeoutOrNull(timeoutMs) {
            activeTypes.first { it and CallServiceTypes.MEDIA_PROJECTION != 0 }
        } != null
    }

    internal fun onForegroundStarted(types: Int) {
        foregroundPending.set(false)
        // A service entering the foreground only to stop (the call already ended) leaves no types behind.
        if (_current.value != null) activeTypes.value = types
    }

    /** The service handled its start without entering the foreground (no notification to show, or refused). */
    internal fun onStartHandled() {
        foregroundPending.set(false)
    }

    /**
     * Ends the call notification. A service started with startForegroundService() that is brought down before it
     * called startForeground() crashes the app ("did not then call Service.startForeground()"), which a call
     * cancelled within milliseconds of ringing would do; while that start is pending the service is left to stop
     * itself once it has entered the foreground. Only the call being shown can end it: when one call replaces another,
     * the old one may finish after the new one took over the notification.
     */
    fun stop(callId: String) {
        if (_current.value?.callId != callId) return
        activeTypes.value = 0
        _current.value = null
        cancelWithoutService()
        if (!foregroundPending.get()) context.stopService(Intent(context, CallForegroundService::class.java))
    }

    internal fun notificationFor(model: CallNotificationModel) = factory.build(model)

    private companion object {
        const val TAG = "CallFgs"
        /** A busy or slow phone takes several seconds to restart the service; giving up early loses the share. */
        const val PROJECTION_TIMEOUT_MS = 15_000L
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
            // The call ended before this start was handled: the OS still requires startForeground() first.
            controller.lastShown?.let { startForegroundAs(it, phoneCallType()) }
            controller.onStartHandled()
            stopInForeground(startId)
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
        // A type the OS refused (a background start of microphone/camera, a revoked permission): phoneCall alone.
        val fallback = phoneCallType()
        SafeLogger.i(TAG) { "call service entering the foreground, types=$types sharing=${model.screenSharing}" }
        val started = startForegroundAs(model, types) || fallback != types && startForegroundAs(model, fallback)
        if (!started) {
            // Neither was allowed: the call goes on without the service rather than crashing the process.
            controller.onStartHandled()
            stopSelf(startId)
            controller.postWithoutService(model)
        } else if (controller.current.value == null) {
            // stop() ran while the start was pending and left the stopping to this service.
            stopInForeground(startId)
        }
        return START_NOT_STICKY
    }

    private fun phoneCallType(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL else 0

    /** Leaves the foreground and stops, unless a newer start (another call) is queued behind [startId]. */
    private fun stopInForeground(startId: Int) {
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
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
