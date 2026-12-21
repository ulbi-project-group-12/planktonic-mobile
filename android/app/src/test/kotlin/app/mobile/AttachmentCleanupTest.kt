package app.mobile

import app.mobile.files.DOWNLOADS_MAX_BYTES
import app.mobile.files.DOWNLOAD_IN_USE_MS
import app.mobile.files.DOWNLOAD_MAX_AGE_MS
import app.mobile.files.StoredDownload
import app.mobile.files.downloadsToDelete
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

class AttachmentCleanupTest {
    private val now = 100 * DOWNLOAD_MAX_AGE_MS

    private fun file(name: String, unusedFor: Long, size: Long = 1, current: Boolean = true) =
        StoredDownload(File(name), size, now - unusedFor, current)

    private fun deleted(vararg files: StoredDownload) = downloadsToDelete(files.toList(), now).map { it.file.name }

    @Test
    fun aFileGoesOnceItIsTooOld() {
        assertEquals(listOf("old"), deleted(file("new", 0), file("old", DOWNLOAD_MAX_AGE_MS), file("week", DOWNLOAD_MAX_AGE_MS - 1)))
    }

    @Test
    fun tooMuchTakesTheLongestUnusedFirstAndOnlyAsManyAsNeeded() {
        val third = DOWNLOADS_MAX_BYTES / 3
        assertEquals(
            listOf("a"),
            deleted(
                file("c", 2 * DOWNLOAD_IN_USE_MS, third),
                file("a", 4 * DOWNLOAD_IN_USE_MS, third),
                file("d", DOWNLOAD_IN_USE_MS, third),
                file("b", 3 * DOWNLOAD_IN_USE_MS, third),
            ),
        )
    }

    @Test
    fun whatMustGoAnywayMakesRoomFirst() {
        val half = DOWNLOADS_MAX_BYTES / 2
        assertEquals(
            listOf("ended"),
            deleted(file("own", 2 * DOWNLOAD_IN_USE_MS, half), file("ended", DOWNLOAD_IN_USE_MS, half + 1, current = false)),
        )
    }

    @Test
    fun aFileUsedTodayStaysHoweverMuchThereIs() {
        assertEquals(emptyList<String>(), deleted(file("a", DOWNLOAD_IN_USE_MS - 1, DOWNLOADS_MAX_BYTES), file("b", 0, DOWNLOADS_MAX_BYTES)))
    }

    @Test
    fun aFileOfAnotherSignInGoesAsSoonAsNobodyCanBeReadingIt() {
        assertEquals(
            listOf("ended"),
            deleted(file("ended", DOWNLOAD_IN_USE_MS, current = false), file("shared", DOWNLOAD_IN_USE_MS - 1, current = false), file("own", DOWNLOAD_IN_USE_MS)),
        )
    }
}
