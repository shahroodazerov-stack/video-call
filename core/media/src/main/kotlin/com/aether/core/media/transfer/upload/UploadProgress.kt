package com.aether.core.media.transfer.upload

import com.aether.core.media.transfer.MediaChunking

/** Bound repeated conflicts, checksum retries and expired sessions even if HEAD moves backwards. */
internal class UploadProgress {
    private var highWater = -1
    private var repeats = 0
    private var restarts = 0

    fun completedBatch() {
        repeats = 0
    }

    fun restart() {
        if (++restarts > MAX_REPEATS) throw MediaUploadException("upload session repeatedly expired", permanent = false)
        highWater = -1
        repeats = 0
    }

    fun attempt(firstPending: Int) {
        if (firstPending > highWater) {
            highWater = firstPending
            repeats = 0
        } else if (++repeats > MAX_REPEATS) {
            throw MediaUploadException("upload stopped making progress", permanent = false)
        }
    }

    companion object {
        private const val MAX_REPEATS = 5

        /** The current server commits whole chunks. A non-aligned offset is valid only at EOF. */
        fun completedChunks(offset: Long, length: Long): Int {
            val size = MediaChunking.WIRE_CHUNK
            if (offset !in 0L..length || (offset != length && offset % size != 0L)) {
                throw MediaUploadException("invalid server upload offset", permanent = false)
            }
            return (offset / size).toInt() + if (offset % size == 0L) 0 else 1
        }
    }
}
