package app.mobile.files

import java.io.File

/** One file in the downloads folder. [usedAt] is its last modification: stored, or opened again since. */
internal data class StoredDownload(
    val file: File,
    val size: Long,
    val usedAt: Long,
    /** In the folder of the sign-in of now; the app never opens a file of another one again. */
    val current: Boolean = true,
)

/** An app the file was opened in or shared with may still be reading it for this long. */
internal const val DOWNLOAD_IN_USE_MS = 24 * 60 * 60 * 1_000L
internal const val DOWNLOAD_MAX_AGE_MS = 7 * DOWNLOAD_IN_USE_MS
internal const val DOWNLOADS_MAX_BYTES = 200L * 1024 * 1024

/**
 * What to delete: files not used for [DOWNLOAD_MAX_AGE_MS], those of another sign-in, and then the
 * longest unused ones until the rest fits [DOWNLOADS_MAX_BYTES]. A file used within
 * [DOWNLOAD_IN_USE_MS] stays even when that leaves too much.
 */
internal fun downloadsToDelete(files: List<StoredDownload>, now: Long): List<StoredDownload> {
    var left = files.sumOf { it.size }
    return files.sortedBy { it.usedAt }.filter { file ->
        val unusedFor = now - file.usedAt
        val delete = unusedFor >= DOWNLOAD_IN_USE_MS &&
            (!file.current || unusedFor >= DOWNLOAD_MAX_AGE_MS || left > DOWNLOADS_MAX_BYTES)
        if (delete) left -= file.size
        delete
    }
}
