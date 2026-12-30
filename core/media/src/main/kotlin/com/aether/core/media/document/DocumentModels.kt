package com.aether.core.media.document

import androidx.compose.runtime.Immutable
import java.util.Locale

/** Coarse document families: drive the bubble icon/tint and which inline previewer opens. */
enum class DocumentKind(val label: String) {
    PDF("سند چاپی"),
    TEXT("متن"),
    CODE("برنامه"),
    AUDIO("صدا"),
    IMAGE("نگاره"),
    VIDEO("نماهنگ"),
    ARCHIVE("فشرده"),
    SPREADSHEET("کاربرگ"),
    PRESENTATION("ارائه"),
    WORD("نوشتار"),
    APK("نصب‌کننده"),
    OTHER("پرونده"),
    ;

    val hasInlinePreview: Boolean get() = this == PDF || this == TEXT || this == CODE || this == AUDIO

    companion object {
        private val CODE_EXTENSIONS = setOf(
            "kt", "kts", "java", "c", "h", "cpp", "hpp", "cs", "go", "rs", "py", "rb", "js", "ts", "tsx", "jsx", "swift",
            "m", "php", "sh", "bash", "zsh", "sql", "json", "yaml", "yml", "toml", "xml", "html", "css", "scss", "gradle",
            "proto", "lua", "dart", "scala", "r", "pl", "ini", "cfg",
        )
        private val TEXT_EXTENSIONS = setOf("txt", "md", "markdown", "csv", "tsv", "log", "rst", "srt", "vtt")
        private val ARCHIVES = setOf("zip", "rar", "7z", "tar", "gz", "tgz", "bz2", "xz")

        fun classify(fileName: String, mimeType: String?): DocumentKind {
            val ext = fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)
            val mime = mimeType.orEmpty().lowercase(Locale.ROOT)
            return when {
                mime == "application/pdf" || ext == "pdf" -> PDF
                ext == "apk" || mime == "application/vnd.android.package-archive" -> APK
                ext in CODE_EXTENSIONS -> CODE
                ext in TEXT_EXTENSIONS || mime.startsWith("text/") -> TEXT
                mime.startsWith("audio/") || ext in setOf("mp3", "m4a", "aac", "flac", "ogg", "opus", "wav") -> AUDIO
                mime.startsWith("image/") -> IMAGE
                mime.startsWith("video/") -> VIDEO
                ext in ARCHIVES || mime.contains("zip") || mime.contains("compressed") -> ARCHIVE
                ext in setOf("xls", "xlsx", "ods") || mime.contains("spreadsheet") || mime.contains("excel") -> SPREADSHEET
                ext in setOf("ppt", "pptx", "odp", "key") || mime.contains("presentation") -> PRESENTATION
                ext in setOf("doc", "docx", "odt", "rtf", "pages") || mime.contains("word") -> WORD
                else -> OTHER
            }
        }
    }
}

/** Facts about a picked document. */
@Immutable
data class DocumentInfo(
    val fileName: String,
    val mimeType: String,
    val sizeBytes: Long,
    val kind: DocumentKind,
    val pageCount: Int? = null,
    val durationMs: Long? = null,
)

/** Transfer phase shown on a document bubble. */
enum class DocumentTransfer { NOT_DOWNLOADED, UPLOADING, DOWNLOADING, PAUSED, READY, FAILED }

/** Render model for a document bubble. */
@Immutable
data class DocumentBubbleModel(
    val info: DocumentInfo,
    val transfer: DocumentTransfer,
    val progress: Float = 0f,
) {
    /** Formatted subtitle in Pure Persian (size + optional page count / duration / transfer progress). */
    fun subtitle(pagesLabel: (Int) -> String): String {
        val size = formatBytes(info.sizeBytes)
        if (transfer == DocumentTransfer.UPLOADING || transfer == DocumentTransfer.DOWNLOADING) {
            return "${formatBytes((info.sizeBytes * progress.coerceIn(0f, 1f)).toLong())} / $size"
        }
        val extra = info.pageCount?.let(pagesLabel) ?: info.durationMs?.let(::formatDuration)
        return if (extra != null) "$size · $extra" else size
    }
}

/** Exact-ish human size in Pure Persian. */
fun formatBytes(bytes: Long): String {
    val kb = 1024.0
    val mb = kb * kb
    val gb = mb * kb
    return when {
        bytes < kb -> "$bytes بایت"
        bytes < mb -> String.format(Locale.ROOT, "%.0f کیلوبایت", bytes / kb)
        bytes < gb -> String.format(Locale.ROOT, "%.1f مگابایت", bytes / mb)
        else -> String.format(Locale.ROOT, "%.2f گیگابایت", bytes / gb)
    }
}

private fun formatDuration(ms: Long): String {
    val s = ms / 1000
    return if (s >= 3600) {
        String.format(Locale.ROOT, "%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60)
    } else {
        String.format(Locale.ROOT, "%d:%02d", s / 60, s % 60)
    }
}
