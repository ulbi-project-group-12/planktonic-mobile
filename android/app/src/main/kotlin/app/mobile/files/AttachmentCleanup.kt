package app.mobile.files

import java.io.File

/** One file in the downloads folder. [usedAt] is its last modification: stored, or opened again since. */
internal data class StoredDownload(
    val file: File,
    val size: Long,
    val usedAt: Long,
    /** A whole file of the session of now, not a part of one and not of a session that has ended. */
    val current: Boolean = true,
)

/** An app the file was opened in or shared with may still be reading it for this long. */
internal const val DOWNLOAD_IN_USE_MS = 24 * 60 * 60 * 1_000L
internal const val DOWNLOAD_MAX_AGE_MS = 7 * DOWNLOAD_IN_USE_MS
internal const val DOWNLOADS_MAX_BYTES = 200L * 1024 * 1024

/**
 * What to delete: files not used for [DOWNLOAD_MAX_AGE_MS], those that are not [StoredDownload.current], and then the
 * longest unused ones until the rest fits [DOWNLOADS_MAX_BYTES]. A file used within
 * [DOWNLOAD_IN_USE_MS] stays even when that leaves too much.
 */
internal fun downloadsToDelete(files: List<StoredDownload>, now: Long): List<StoredDownload> {
    val (outdated, rest) = files.partition { now - it.usedAt >= if (it.current) DOWNLOAD_MAX_AGE_MS else DOWNLOAD_IN_USE_MS }
    var left = rest.sumOf { it.size }
    return outdated + rest.sortedBy { it.usedAt }.filter { file ->
        val delete = left > DOWNLOADS_MAX_BYTES && now - file.usedAt >= DOWNLOAD_IN_USE_MS
        if (delete) left -= file.size
        delete
    }
}
