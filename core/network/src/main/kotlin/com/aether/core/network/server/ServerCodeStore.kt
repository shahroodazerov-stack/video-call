package com.aether.core.network.server

import android.content.Context
import androidx.core.content.edit
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The self-hosted gateway this install talks to, if it was given one. Read once while the network stack is built,
 * so a change takes effect when the process restarts. Nothing in it is secret.
 */
@Singleton
class ServerCodeStore @Inject constructor(@ApplicationContext private val context: Context) {
    private val preferences by lazy { context.getSharedPreferences(FILE, Context.MODE_PRIVATE) }

    fun load(): ServerCode? = preferences.getString(KEY, null)?.let(ServerCode::parse)

    /** Written before returning: the caller restarts the process right after. */
    fun save(code: ServerCode) {
        preferences.edit(commit = true) { putString(KEY, code.encoded) }
    }

    /**
     * "Maximum privacy": nothing leaves the phone except through Tor, so there are no calls. Read at process start,
     * like the code. No screen turns it on yet.
     */
    var maxPrivacy: Boolean
        get() = preferences.getBoolean(MAX_PRIVACY, false)
        set(on) = preferences.edit(commit = true) { putBoolean(MAX_PRIVACY, on) }

    private companion object {
        const val MAX_PRIVACY = "max_privacy"
        const val FILE = "aether_server"
        const val KEY = "code"
    }
}
