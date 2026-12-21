package com.aether.app.startup

import android.content.Context
import com.aether.app.BuildConfig
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions

/** The public identifiers of the Firebase project this build receives pushes from (see app/build.gradle.kts). */
data class FirebaseSettings(val projectId: String, val appId: String, val apiKey: String, val senderId: String) {
    fun toOptions(): FirebaseOptions? {
        if (listOf(projectId, appId, apiKey, senderId).any { it.isBlank() }) return null
        return FirebaseOptions.Builder()
            .setProjectId(projectId)
            .setApplicationId(appId)
            .setApiKey(apiKey)
            .setGcmSenderId(senderId)
            .build()
    }

    companion object {
        val OF_BUILD = FirebaseSettings(
            BuildConfig.FIREBASE_PROJECT_ID,
            BuildConfig.FIREBASE_APP_ID,
            BuildConfig.FIREBASE_API_KEY,
            BuildConfig.FIREBASE_SENDER_ID,
        )
    }
}

object PushSetup {
    /**
     * Makes Firebase usable for `FcmPushProvider`. Runs in `Application.onCreate`: a push may be what started the
     * process. False when this build has no Firebase project; the app then uses UnifiedPush or periodic checks.
     */
    fun initialize(context: Context, settings: FirebaseSettings = FirebaseSettings.OF_BUILD): Boolean {
        if (FirebaseApp.getApps(context).isNotEmpty()) return true
        val options = settings.toOptions() ?: return false
        FirebaseApp.initializeApp(context, options)
        return true
    }
}
