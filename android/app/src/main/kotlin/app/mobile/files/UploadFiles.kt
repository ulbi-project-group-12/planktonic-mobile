package app.mobile.files

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID

/** Where a picked file's bytes come from. */
sealed interface UploadSource {
    /** What a system picker answered; it can be read only for a while, so it is copied at once. */
    class Picked(val uri: Uri) : UploadSource

    /** A photo the camera wrote to a file made by [UploadFiles.newCapture]. */
    class Captured(val file: File) : UploadSource
}

/** The copy to upload: it is what the server will be told, whatever the picker had said. */
class PreparedUpload(val file: File, val name: String, val mime: String) {
    val size: Long = file.length()
}

/**
 * The files being uploaded, on the device: each in a folder of its own in the cache, under a random name.
 * None outlives its use, see [AttachmentUploads].
 */
class UploadFiles(
    private val context: Context,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val toJpeg: (File, File) -> Boolean = ::heifToJpeg,
) {
    private val directory = File(context.cacheDir, DIRECTORY)

    /** A decoded photo takes up to 200 MB, see [sampleSizeOf]. */
    private val converting = Semaphore(1)

    fun newFolder(): File = File(directory, UUID.randomUUID().toString())

    /** An empty place for the camera app to write a photo to, or null when it cannot be made. */
    fun newCapture(): File? {
        val folder = File(directory, CAPTURE_PREFIX + UUID.randomUUID())
        val stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss", Locale.ROOT))
        return if (folder.mkdirs()) File(folder, "photo-$stamp.jpg") else null
    }

    /** The photo at [path], which this app has remembered since [newCapture]; null for any other path. */
    fun capture(path: String): UploadSource.Captured? {
        val file = File(path)
        val folder = file.parentFile
        return if (folder?.parentFile == directory && folder.name.startsWith(CAPTURE_PREFIX)) UploadSource.Captured(file) else null
    }

    /**
     * Copies [source] into [folder] and converts what the server does not take. Throws
     * [UploadRefusedException] when the file cannot be sent. [onNamed] hears its name first.
     */
    suspend fun prepare(source: UploadSource, folder: File, onNamed: (String) -> Unit): PreparedUpload {
        val (name, type) = try {
            withContext(io) { describe(source) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            throw UploadRefusedException(UploadFailureReason.UNREADABLE)
        }
        onNamed(name)
        val convert = UploadRules.isHeif(type)
        if (!convert && !UploadRules.isAllowed(type)) throw UploadRefusedException(UploadFailureReason.TYPE)
        val copy = when (source) {
            is UploadSource.Captured -> source.file
            is UploadSource.Picked -> copy(source.uri, folder)
        }
        if (!convert) return checked(PreparedUpload(copy, name, type))
        val jpeg = File(folder, "converted")
        val converted = converting.withPermit {
            withContext(io) {
                folder.mkdirs()
                try {
                    toJpeg(copy, jpeg).also { if (!it) jpeg.delete() }
                } catch (refused: UploadRefusedException) {
                    jpeg.delete()
                    throw refused
                } finally {
                    // A retry copies the file anew.
                    copy.delete()
                }
            }
        }
        if (!converted) throw UploadRefusedException(UploadFailureReason.TYPE)
        return checked(PreparedUpload(jpeg, UploadRules.jpegName(name), "image/jpeg"))
    }

    private fun checked(prepared: PreparedUpload): PreparedUpload = when {
        prepared.size == 0L -> throw UploadRefusedException(UploadFailureReason.EMPTY)
        prepared.size > FILE_MAX_SIZE_BYTES -> throw UploadRefusedException(UploadFailureReason.TOO_LARGE)
        else -> prepared
    }

    private fun describe(source: UploadSource): Pair<String, String> = when (source) {
        is UploadSource.Captured -> source.file.name to "image/jpeg"
        is UploadSource.Picked -> {
            // Another app's answer: a path of our own must not make us send a private file.
            if (source.uri.scheme != "content") throw IOException("not a content address")
            // With or without a user id before it.
            if (source.uri.authority?.substringAfterLast('@') == context.packageName + ".attachments") throw IOException("our own file")
            val name = context.contentResolver.query(source.uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { rows ->
                val column = rows.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (column >= 0 && rows.moveToFirst()) rows.getString(column) else null
            }
            val clean = UploadRules.uploadName(name)
            clean to UploadRules.typeOf(context.contentResolver.getType(source.uri), clean)
        }
    }

    /** The size a picker tells is a hint: the copy stops one byte past the limit. */
    private suspend fun copy(uri: Uri, folder: File): File {
        val target = File(folder, "content")
        try {
            // A cloud provider may keep a read waiting for long: the interrupt ends it with the upload.
            runInterruptible(io) {
                folder.mkdirs()
                val input = context.contentResolver.openInputStream(uri) ?: throw IOException("nothing to read")
                input.use { copyUpToLimit(it, target) }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (refused: UploadRefusedException) {
            // Its part of the copy is of no use, and there may be no room left.
            withContext(io) { target.delete() }
            throw refused
        } catch (_: Exception) {
            throw UploadRefusedException(UploadFailureReason.UNREADABLE)
        }
        return target
    }

    private fun copyUpToLimit(input: InputStream, target: File) {
        writing { target.outputStream() }.use { output ->
            val buffer = ByteArray(64 * 1024)
            var total = 0L
            while (true) {
                if (Thread.interrupted()) throw InterruptedException()
                val read = input.read(buffer)
                if (read < 0) return
                total += read
                if (total > FILE_MAX_SIZE_BYTES) throw UploadRefusedException(UploadFailureReason.TOO_LARGE)
                writing { output.write(buffer, 0, read) }
            }
        }
    }

    suspend fun delete(folder: File) {
        withContext(io) { folder.deleteRecursively() }
    }

    suspend fun deleteAll() {
        withContext(io) { directory.deleteRecursively() }
    }

    /**
     * Deletes what an ended process left, but for a photo just taken: the system may stop the app while the
     * camera is open, and the photo then comes to the next process. [unlessInUse] is asked about each folder
     * and calls `takeAway` when nobody uses it: the folder is gone from its place when that returns.
     */
    suspend fun deleteLeftovers(unlessInUse: (folder: File, takeAway: () -> Unit) -> Unit) {
        withContext(io) {
            val now = System.currentTimeMillis()
            directory.listFiles().orEmpty()
                .filterNot { it.name.startsWith(CAPTURE_PREFIX) && now - it.lastModified() in 0 until CAPTURE_WAIT_MS }
                .forEach { folder ->
                    // Only the quick rename is under the caller's lock. One that ends half way is left for the next start.
                    val away = File(directory, "old-" + UUID.randomUUID())
                    unlessInUse(folder) { folder.renameTo(away) }
                    away.deleteRecursively()
                }
        }
    }

    private companion object {
        /** Shared with the camera app through `res/xml/file_paths.xml`. */
        const val DIRECTORY = "uploads"
        const val CAPTURE_PREFIX = "capture-"
        const val CAPTURE_WAIT_MS = 60 * 60 * 1_000L
    }
}

/** Tells a full device from a file that cannot be read. */
private inline fun <T> writing(write: () -> T): T = try {
    write()
} catch (_: IOException) {
    throw UploadRefusedException(UploadFailureReason.NO_SPACE)
}

private const val JPEG_QUALITY = 90

/** 200 MB of memory at 4 bytes each. */
private const val DECODED_PIXELS_MAX = 50_000_000L

/** By how much to shrink each side of a photo so that it can be decoded: 1 up to 50 megapixels. */
internal fun sampleSizeOf(width: Int, height: Int): Int {
    var sample = 1
    while (width.toLong() * height / (sample * sample) > DECODED_PIXELS_MAX) sample += 1
    return sample
}

/** The system's decoder applies the photo's rotation. It reads HEIC from Android 9 on; false when it cannot. */
internal fun heifToJpeg(source: File, target: File): Boolean {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return false
    val bitmap = try {
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(source)) { decoder, info, _ ->
            decoder.setTargetSampleSize(sampleSizeOf(info.size.width, info.size.height))
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        }
    } catch (_: IOException) {
        return false
    } catch (_: OutOfMemoryError) {
        return false
    }
    try {
        // compress() reports a failed write as false.
        val written = writing { target.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, it) } }
        if (!written) throw UploadRefusedException(UploadFailureReason.NO_SPACE)
    } catch (_: OutOfMemoryError) {
        return false
    } finally {
        bitmap.recycle()
    }
    return true
}
