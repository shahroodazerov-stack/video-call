package com.aether.app.network

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.SystemClock
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import com.aether.app.BuildConfig
import com.aether.core.common.log.SafeLogger
import com.aether.core.network.server.TorSocks
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import org.torproject.jni.TorService

/**
 * The Tor client inside the app ([TorService], from the Guardian Project). It is bound when a connection first
 * needs it and stays bound while the process lives.
 */
@Singleton
class EmbeddedTor @Inject constructor(@ApplicationContext private val context: Context) : TorSocks {
    private val connected = CountDownLatch(1)

    @Volatile
    private var service: TorService? = null
    private var bound = false

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            service = (binder as TorService.LocalBinder).service
            connected.countDown()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            service = null
        }
    }

    override fun port(waitMillis: Long): Int? {
        val deadline = SystemClock.elapsedRealtime() + waitMillis
        bind()
        if (!connected.await(waitMillis, TimeUnit.MILLISECONDS)) return null
        while (true) {
            val port = service?.socksPort ?: 0
            if (port > 0) return port
            if (SystemClock.elapsedRealtime() >= deadline) return null
            SystemClock.sleep(POLL_MS)
        }
    }

    @Synchronized
    private fun bind() {
        if (bound) return
        // Before Tor starts: it reads this once.
        val torrc = testNetwork() ?: run {
            // Without it there is no way in; the next connection attempt tries again.
            val client = SnowflakeClient.start(context) ?: return
            TorBridges.torrc(client.port)
        }
        val config = TorService.getTorrc(context)
        config.writeText(torrc)
        // This singleton is the only owner of the in-process service. A forced stop or reboot
        // can leave its Unix socket on disk. The binding library would see the old pathname
        // before the new listener exists and never learn the port of the restarted service.
        clearStoppedTorSocket(File(config.parentFile, "data/ControlSocket"))
        bound = context.bindService(Intent(context, TorService::class.java), connection, Context.BIND_AUTO_CREATE)
        if (!bound) SafeLogger.w(TAG) { "the Tor service could not be started" }
    }

    /** Debug builds only: the private Tor network of the connection test (scripts/tor_test_net.sh), if one was left. */
    private fun testNetwork(): String? =
        File(context.filesDir, "test-torrc").takeIf { BuildConfig.DEBUG && it.isFile }?.readText()

    private companion object {
        const val TAG = "EmbeddedTor"
        const val POLL_MS = 200L
    }
}

/** Only called before the first bind, under the owner's lock. Never follow a link or delete Tor state. */
internal fun clearStoppedTorSocket(socket: File) {
    try {
        val path = socket.absolutePath
        if (OsConstants.S_ISSOCK(Os.lstat(path).st_mode)) Os.remove(path)
    } catch (error: ErrnoException) {
        if (error.errno != OsConstants.ENOENT) throw IOException("Cannot prepare the local Tor service socket", error)
    }
}

@Module
@InstallIn(SingletonComponent::class)
abstract class TorClientModule {
    @Binds
    abstract fun torSocks(impl: EmbeddedTor): TorSocks
}
