package com.aether.app.network

import android.content.Context
import com.aether.core.common.log.SafeLogger
import java.io.BufferedReader
import java.io.IOException
import kotlin.concurrent.thread

/**
 * The Snowflake client, run by the app itself. Tor is not asked to start it: tor-android checks the configuration and
 * then runs it in the same process, and a plugin Tor starts itself makes the second pass abort the whole app.
 */
internal class SnowflakeClient private constructor(private val process: Process, val port: Int) {
    fun stop() = process.destroy()

    companion object {
        private const val TAG = "Snowflake"
        private const val LISTENING = "CMETHOD snowflake socks5 127.0.0.1:"

        /** Where the Snowflake client built by :core:tor was unpacked. */
        fun program(context: Context): String = "${context.applicationInfo.nativeLibraryDir}/libsnowflake.so"

        /** Starts it and waits until it is listening; `null` if it could not. It ends when the app's process does. */
        fun start(context: Context): SnowflakeClient? = try {
            val builder = ProcessBuilder(program(context)).redirectErrorStream(true)
            builder.environment().putAll(
                mapOf(
                    "TOR_PT_MANAGED_TRANSPORT_VER" to "1",
                    "TOR_PT_CLIENT_TRANSPORTS" to "snowflake",
                    "TOR_PT_STATE_LOCATION" to context.cacheDir.resolve("pt").path,
                    "TOR_PT_EXIT_ON_STDIN_CLOSE" to "1",
                ),
            )
            val process = builder.start()
            val output = process.inputStream.bufferedReader()
            val port = listeningPort(output)
            if (port == null) {
                SafeLogger.w(TAG) { "the Snowflake client did not start listening" }
                process.destroy()
                null
            } else {
                // Whatever it prints later must be read, or it blocks once the pipe is full.
                thread(name = TAG, isDaemon = true) { runCatching { output.forEachLine {} } }
                SnowflakeClient(process, port)
            }
        } catch (e: IOException) {
            SafeLogger.w(TAG, e) { "the Snowflake client could not be run" }
            null
        }

        /** The port it reports in the pluggable transport protocol, read up to the end of its report. */
        internal fun listeningPort(output: BufferedReader): Int? {
            var port: Int? = null
            while (true) {
                val line = output.readLine() ?: return null
                if (line == "CMETHODS DONE") return port
                if (line.startsWith(LISTENING)) port = line.removePrefix(LISTENING).substringBefore(' ').toIntOrNull()
            }
        }
    }
}
