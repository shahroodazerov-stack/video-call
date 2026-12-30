package com.aether.core.media.sticker

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import com.aether.core.common.dispatchers.AetherDispatchers
import com.aether.core.common.log.SafeLogger
import com.aether.core.media.storage.MediaWorkspace
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.UUID
import java.util.zip.ZipInputStream
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * Installed sticker packs under `files/stickers/<packId>/` (a `manifest.json` plus `.webp`/`.json` files). Packs are
 * imported from zip archives with strict validation (size caps, 512×512 WebP, Lottie shape, zip-slip and entry-count
 * limits) and installed atomically. Stickers the user cuts out land in the [MY_PACK] pack.
 */
@Singleton
class StickerPackStore @Inject constructor(
    private val workspace: MediaWorkspace,
    private val dispatchers: AetherDispatchers,
) {
    private val mutex = Mutex()
    private val _packs = MutableStateFlow<List<StickerPack>>(emptyList())
    val packs: StateFlow<List<StickerPack>> = _packs.asStateFlow()

    private val root: File get() = workspace.stickersDir

    suspend fun refresh(): List<StickerPack> = withContext(dispatchers.io) {
        mutex.withLock {
            val loaded = root.listFiles { f -> f.isDirectory && !f.name.endsWith(STAGING) }.orEmpty()
                .sortedBy { it.lastModified() }
                .mapNotNull(::readPackOrNull)
            _packs.value = loaded
            loaded
        }
    }

    fun find(stickerId: String): Sticker? = _packs.value.firstNotNullOfOrNull { p -> p.stickers.firstOrNull { it.id == stickerId } }

    /** Validates and installs a pack zip; replaces an installed pack with the same id. */
    suspend fun importPack(zip: InputStream): StickerPack = withContext(dispatchers.io) {
        val entries = readZip(zip)
        val manifest = entries[MANIFEST] ?: throw StickerPackException("missing manifest")
        val parsed = parseManifest(String(manifest, Charsets.UTF_8))
        if (parsed.id == MY_PACK) throw StickerPackException("reserved pack id")
        parsed.files.forEach { (name, _) -> validateSticker(name, entries[name] ?: throw StickerPackException("missing $name")) }
        mutex.withLock {
            val staging = File(root, parsed.id + STAGING).apply { deleteRecursively() }
            staging.mkdirs()
            File(staging, MANIFEST).writeBytes(manifest)
            parsed.files.forEach { (name, _) -> File(staging, name).writeBytes(checkNotNull(entries[name])) }
            val target = File(root, parsed.id)
            target.deleteRecursively()
            if (!staging.renameTo(target)) throw IOException("cannot install pack")
        }
        refresh().first { it.id == parsed.id }
    }

    suspend fun delete(packId: String) {
        require(ID_PATTERN.matches(packId)) { "bad id" }
        withContext(dispatchers.io) { mutex.withLock { File(root, packId).deleteRecursively() } }
        refresh()
    }

    /** Saves a user-made sticker (already 512×512 with alpha) into the personal pack. */
    suspend fun addCreated(bitmap: Bitmap, emoji: String): Sticker = withContext(dispatchers.io) {
        val name = "${UUID.randomUUID()}.webp"
        mutex.withLock {
            val dir = File(root, MY_PACK).apply { mkdirs() }
            File(dir, name).outputStream().use { out ->
                if (!bitmap.compress(losslessWebp(), LOSSLESS_QUALITY, out)) throw IOException("encode failed")
            }
            val manifestFile = File(dir, MANIFEST)
            val json = if (manifestFile.isFile) JSONObject(manifestFile.readText()) else newManifest()
            json.getJSONArray("stickers").put(JSONObject().put("file", name).put("emoji", emoji))
            manifestFile.writeText(json.toString())
        }
        refresh().first { it.id == MY_PACK }.stickers.first { it.file.name == name }
    }

    private fun newManifest() = JSONObject()
        .put("id", MY_PACK)
        .put("title", "برچسب‌های من")
        .put("author", "")
        .put("stickers", JSONArray())

    private fun readPackOrNull(dir: File): StickerPack? = try {
        readPack(dir)
    } catch (e: IOException) {
        SafeLogger.w(TAG, e) { "skipping unreadable pack" }
        null
    }

    private fun readPack(dir: File): StickerPack {
        val parsed = parseManifest(File(dir, MANIFEST).readText())
        val stickers = parsed.files.mapNotNull { (name, emoji) ->
            val file = File(dir, name)
            val format = StickerFormat.forFile(name)
            if (file.isFile && format != null) Sticker("${parsed.id}/$name", parsed.id, emoji, file, format) else null
        }
        return StickerPack(parsed.id, parsed.title, parsed.author, stickers.toImmutableList(), isUserCreated = parsed.id == MY_PACK)
    }

    internal class ParsedManifest(val id: String, val title: String, val author: String, val files: List<Pair<String, String>>)

    internal companion object {
        private const val TAG = "StickerPacks"
        const val MY_PACK = "my-stickers"
        const val MANIFEST = "manifest.json"
        private const val STAGING = ".staging"
        const val MAX_STICKERS = 120
        const val MAX_WEBP_BYTES = 512 * 1024
        const val MAX_LOTTIE_BYTES = 1024 * 1024
        const val STICKER_EDGE = 512
        private const val MAX_ZIP_BYTES = 64L * 1024 * 1024
        private const val MAX_ENTRIES = MAX_STICKERS + 1
        private const val MAX_EMOJI_CHARS = 16
        private const val LOSSLESS_QUALITY = 100
        val ID_PATTERN = Regex("[a-z0-9][a-z0-9_-]{0,63}")
        private val FILE_PATTERN = Regex("[A-Za-z0-9_-]{1,64}\\.(webp|json)")

        fun parseManifest(text: String): ParsedManifest = try {
            val json = JSONObject(text)
            val id = json.getString("id")
            if (!ID_PATTERN.matches(id)) throw StickerPackException("bad pack id")
            val array = json.getJSONArray("stickers")
            if (array.length() > MAX_STICKERS) throw StickerPackException("too many stickers")
            val files = (0 until array.length()).map { i ->
                val s = array.getJSONObject(i)
                val file = s.getString("file")
                if (!FILE_PATTERN.matches(file)) throw StickerPackException("bad file name")
                file to s.optString("emoji").take(MAX_EMOJI_CHARS)
            }
            ParsedManifest(id, json.optString("title", id).take(MAX_TITLE), json.optString("author").take(MAX_TITLE), files)
        } catch (e: JSONException) {
            throw StickerPackException("malformed manifest", e)
        }

        private const val MAX_TITLE = 64

        fun validateSticker(name: String, bytes: ByteArray) {
            when (StickerFormat.forFile(name)) {
                StickerFormat.WEBP -> {
                    if (bytes.size > MAX_WEBP_BYTES) throw StickerPackException("sticker too large")
                    val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
                    val longest = maxOf(opts.outWidth, opts.outHeight)
                    if (longest != STICKER_EDGE || minOf(opts.outWidth, opts.outHeight) <= 0) {
                        throw StickerPackException("sticker must be 512 px on its longest edge")
                    }
                }
                StickerFormat.LOTTIE -> {
                    if (bytes.size > MAX_LOTTIE_BYTES) throw StickerPackException("animation too large")
                    val json = try {
                        JSONObject(String(bytes, Charsets.UTF_8))
                    } catch (e: JSONException) {
                        throw StickerPackException("bad lottie", e)
                    }
                    if (!json.has("v") || !json.has("layers") || json.optInt("w") > STICKER_EDGE || json.optInt("h") > STICKER_EDGE) {
                        throw StickerPackException("bad lottie")
                    }
                }
                null -> throw StickerPackException("unsupported sticker")
            }
        }

        /** Reads a bounded zip into memory, rejecting path components and oversize archives. */
        fun readZip(input: InputStream): Map<String, ByteArray> {
            val out = LinkedHashMap<String, ByteArray>()
            var total = 0L
            ZipInputStream(input).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    if (entry.isDirectory) continue
                    val name = entry.name
                    if (name.contains('/') || name.contains('\\') || name.startsWith(".")) throw StickerPackException("nested entry")
                    if (out.size >= MAX_ENTRIES) throw StickerPackException("too many entries")
                    val buf = ByteArrayOutputStream()
                    val chunk = ByteArray(BUFFER)
                    while (true) {
                        val n = zip.read(chunk)
                        if (n < 0) break
                        total += n
                        if (total > MAX_ZIP_BYTES) throw StickerPackException("pack too large")
                        buf.write(chunk, 0, n)
                    }
                    out[name] = buf.toByteArray()
                }
            }
            return out
        }

        private const val BUFFER = 16 * 1024

        @Suppress("DEPRECATION")
        fun losslessWebp(): Bitmap.CompressFormat =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) Bitmap.CompressFormat.WEBP_LOSSLESS else Bitmap.CompressFormat.WEBP
    }
}

class StickerPackException(message: String, cause: Throwable? = null) : IOException(message, cause)
