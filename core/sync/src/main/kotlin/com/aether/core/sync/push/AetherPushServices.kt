package com.aether.core.sync.push

import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.runBlocking
import org.unifiedpush.android.connector.FailedReason
import org.unifiedpush.android.connector.PushService
import org.unifiedpush.android.connector.data.PushEndpoint
import org.unifiedpush.android.connector.data.PushMessage

/** FCM entry point: data-only "wake" messages (no content), and token rotation. */
@AndroidEntryPoint
class AetherFirebaseMessagingService : FirebaseMessagingService() {
    @Inject lateinit var wake: PushWakeHandler

    @Inject lateinit var tokens: PushTokens

    /** Runs on Firebase's own thread. Returning would let Android stop the process, so it waits for the catch-up. */
    override fun onMessageReceived(message: RemoteMessage) {
        val job = wake.onWake()
        runBlocking { job.join() }
    }

    override fun onNewToken(token: String) {
        tokens.report(PushRegistration(PushKind.FCM, token))
    }
}

/** UnifiedPush entry point (distributor-delivered wake-ups and endpoint changes). */
@AndroidEntryPoint
class AetherUnifiedPushService : PushService() {
    @Inject lateinit var wake: PushWakeHandler

    @Inject lateinit var tokens: PushTokens

    override fun onMessage(message: PushMessage, instance: String) {
        wake.onWake()
    }

    override fun onNewEndpoint(endpoint: PushEndpoint, instance: String) {
        tokens.report(PushRegistration(PushKind.UNIFIED_PUSH, endpoint.url))
    }

    override fun onRegistrationFailed(reason: FailedReason, instance: String) {
        tokens.report(null)
    }

    override fun onUnregistered(instance: String) {
        tokens.report(null)
    }
}
