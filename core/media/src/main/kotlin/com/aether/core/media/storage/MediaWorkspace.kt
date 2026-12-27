package com.aether.core.media.storage

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Directory layout for media work files (all app-private, never exported):
 *  - `files/media/outgoing`  transcoded uploads, kept until the upload completes (survives cache eviction)
 *  - `cache/media/chunks`    decrypted/encrypted chunk cache for streaming (LRU-capped, Phase 126)
 *  - `files/media/downloads` fully downloaded plaintext files (LRU-capped). Not in the cache directory: Android empties
 *                            that when storage runs low, and the server only keeps a copy for a few weeks
 *  - `files/media/models`    on-demand models (speech recognition)
 *  - `files/media/upload-sessions` tus upload URLs of unfinished uploads (resume across process death)
 */
@Singleton
class MediaWorkspace private constructor(roots: Lazy<Roots>) {
    constructor(filesRoot: File, cacheRoot: File) : this(lazyOf(Roots(filesRoot, cacheRoot)))

    /**
     * `Context.getFilesDir`/`getCacheDir` hit the disk, and this singleton is often created on the main thread while a
     * screen's graph is built: the roots resolve on first use instead, which is always on an IO dispatcher.
     */
    @Inject
    constructor(@ApplicationContext context: Context) : this(
        lazy { Roots(File(context.filesDir, "media"), File(context.cacheDir, "media")) },
    )

    private class Roots(val files: File, val cache: File)

    private val roots by roots
    private val filesRoot: File get() = roots.files
    private val cacheRoot: File get() = roots.cache

    val outgoingDir: File get() = dir(filesRoot, "outgoing")
    val chunkCacheDir: File get() = dir(cacheRoot, "chunks")
    val downloadsDir: File get() = dir(filesRoot, "downloads")
    val modelsDir: File get() = dir(filesRoot, "models")
    val stickersDir: File get() = dir(filesRoot, "stickers")
    val gifCacheDir: File get() = dir(cacheRoot, "gifs")
    val scratchDir: File get() = dir(cacheRoot, "scratch")
    val uploadSessionsDir: File get() = dir(filesRoot, "upload-sessions")

    /** A fresh, unique file in [outgoingDir] with the given extension (no dot). */
    fun newOutgoingFile(extension: String): File = File(outgoingDir, "${UUID.randomUUID()}.$extension")

    fun newScratchFile(extension: String): File = File(scratchDir, "${UUID.randomUUID()}.$extension")

    private fun dir(root: File, name: String): File = File(root, name).also { it.mkdirs() }
}
