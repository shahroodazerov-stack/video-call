package com.aether.core.media.transcription

import com.aether.core.common.ConstantTime
import com.aether.core.common.dispatchers.AetherDispatchers
import com.aether.core.common.log.SafeLogger
import com.aether.core.media.storage.MediaWorkspace
import com.aether.core.media.transfer.MediaTransferApi
import com.aether.core.network.nqe.NetworkProfile
import com.aether.core.network.nqe.NetworkQualityEstimator
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.zip.ZipInputStream
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * Downloads speech models on demand into app-private storage, verifies the archive's SHA-256 against the pinned
 * catalog value (constant-time), and unpacks it with zip-slip protection into `models/<id>/` via an atomic rename.
 * Downloads go through the credential-free download client so no account identifier reaches the model host.
 */
@Singleton
class TranscriptionModelManager internal constructor(
    private val workspace: MediaWorkspace,
    private val dispatchers: AetherDispatchers,
    private val client: () -> OkHttpClient,
    private val catalog: List<TranscriptionModel>,
    private val downloadAllowed: () -> Boolean = { true },
) {
    @Inject
    constructor(
        workspace: MediaWorkspace,
        dispatchers: AetherDispatchers,
        api: MediaTransferApi,
        estimator: NetworkQualityEstimator,
    ) : this(workspace, dispatchers, { api.downloadClient }, VoskModelCatalog.models, {
        estimator.profile.value >= NetworkProfile.STANDARD_4G && !estimator.scarce()
    })

    private val mutex = Mutex()
    private val _states = MutableStateFlow(catalog.associate { it.id to initialState(it) })
    val states: StateFlow<Map<String, ModelInstallState>> = _states.asStateFlow()

    val models: List<TranscriptionModel> get() = catalog

    fun modelFor(language: String): TranscriptionModel? = catalog.firstOrNull { it.language == language }

    fun isInstalled(model: TranscriptionModel): Boolean = File(installDir(model), MARKER).readTextOrNull() == model.sha256Hex

    /** The unpacked model root (the directory containing `am/`, `conf/`, …). */
    fun modelRoot(model: TranscriptionModel): File {
        val dir = installDir(model)
        return dir.listFiles()?.singleOrNull { it.isDirectory } ?: dir
    }

    /** Downloads + verifies + installs [model]. Idempotent; concurrent callers wait for the first. */
    suspend fun install(model: TranscriptionModel): File = mutex.withLock {
        if (isInstalled(model)) return@withLock modelRoot(model)
        withContext(dispatchers.io) {
            val archive = workspace.newScratchFile("zip")
            try {
                download(model, archive)
                set(model, ModelInstallState.Installing)
                unpack(model, archive)
                set(model, ModelInstallState.Installed)
                modelRoot(model)
            } catch (e: IOException) {
                set(model, ModelInstallState.Failed(e.message ?: "io"))
                throw e
            } finally {
                archive.delete()
            }
        }
    }

    suspend fun uninstall(model: TranscriptionModel) = withContext(dispatchers.io) {
        installDir(model).deleteRecursively()
        set(model, ModelInstallState.NotInstalled)
    }

    private fun requireDownloadAllowed() {
        if (!downloadAllowed()) throw IOException("speech pack needs a faster connection")
    }

    private suspend fun download(model: TranscriptionModel, target: File) {
        requireDownloadAllowed()
        val request = Request.Builder().url(model.url).get().build()
        client().newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("model download HTTP ${response.code}")
            val body = response.body
            val total = body.contentLength().takeIf { it > 0 } ?: model.archiveBytes
            checkArchiveSize(model, total)
            val digest = MessageDigest.getInstance("SHA-256")
            var written = 0L
            set(model, ModelInstallState.Downloading(0, total))
            body.byteStream().use { input ->
                target.outputStream().buffered().use { out ->
                    val buf = ByteArray(BUFFER)
                    while (true) {
                        coroutineContext.ensureActive()
                        requireDownloadAllowed()
                        val n = input.read(buf)
                        if (n < 0) break
                        written += n
                        checkArchiveSize(model, written)
                        digest.update(buf, 0, n)
                        out.write(buf, 0, n)
                        set(model, ModelInstallState.Downloading(written, total))
                    }
                }
            }
            if (written != model.archiveBytes) throw IOException("model archive size mismatch")
            if (!ConstantTime.equals(digest.digest(), hexToBytes(model.sha256Hex))) {
                SafeLogger.w(TAG) { "model ${model.id} checksum mismatch" }
                throw IOException("model checksum mismatch")
            }
        }
    }

    private fun checkArchiveSize(model: TranscriptionModel, bytes: Long) {
        if (bytes > model.archiveBytes) throw IOException("model archive exceeds pinned size")
    }

    private fun unpack(model: TranscriptionModel, archive: File) {
        val staging = File(workspace.modelsDir, "${model.id}.staging").apply { deleteRecursively() }
        staging.mkdirs()
        archive.inputStream().buffered().use { unzip(it, staging) }
        File(staging, MARKER).writeText(model.sha256Hex)
        val dir = installDir(model)
        dir.deleteRecursively()
        if (!staging.renameTo(dir)) throw IOException("cannot install model")
    }

    private fun installDir(model: TranscriptionModel) = File(workspace.modelsDir, model.id)

    private fun initialState(model: TranscriptionModel) =
        if (isInstalled(model)) ModelInstallState.Installed else ModelInstallState.NotInstalled

    private fun set(model: TranscriptionModel, state: ModelInstallState) = _states.update { it + (model.id to state) }

    internal companion object {
        private const val TAG = "ModelManager"
        private const val MARKER = ".sha256"
        private const val BUFFER = 64 * 1024

        /** Extracts a zip stream under [dest], rejecting entries that would escape it (zip slip). */
        fun unzip(input: InputStream, dest: File) {
            val root = dest.canonicalFile
            ZipInputStream(input).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    val out = File(root, entry.name).canonicalFile
                    if (!out.path.startsWith(root.path + File.separator)) throw IOException("zip entry escapes target")
                    if (entry.isDirectory) {
                        out.mkdirs()
                    } else {
                        out.parentFile?.mkdirs()
                        out.outputStream().use { zip.copyTo(it) }
                    }
                }
            }
        }

        fun hexToBytes(hex: String): ByteArray = ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(HEX).toByte() }

        private const val HEX = 16

        private fun File.readTextOrNull(): String? = if (isFile) readText() else null
    }
}
