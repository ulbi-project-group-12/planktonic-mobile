package app.mobile

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import app.mobile.files.UploadStorage
import org.robolectric.Robolectric
import java.io.File
import java.io.FileNotFoundException

/** The other side of a system picker: files by name, with the type the picker says they have. */
class PickedFilesProvider : ContentProvider() {
    class Served(val file: File, val type: String?)

    val served = mutableMapOf<String, Served>()

    /** Everything that was read, each time. */
    val opened = mutableListOf<String>()

    fun serve(name: String, type: String?, bytes: ByteArray): Uri = serve(name, type) { writeBytes(bytes) }

    /** [size] zeros, which take no room on the disk. */
    fun serve(name: String, type: String?, size: Long): Uri = serve(name, type) { java.io.RandomAccessFile(this, "rw").use { it.setLength(size) } }

    private fun serve(name: String, type: String?, write: File.() -> Unit): Uri {
        val file = File.createTempFile("picked", null).apply { deleteOnExit(); write() }
        served[name] = Served(file, type)
        return Uri.parse("content://$AUTHORITY/").buildUpon().appendPath(name).build()
    }

    override fun onCreate() = true

    override fun query(uri: Uri, projection: Array<String>?, selection: String?, args: Array<String>?, order: String?): Cursor =
        MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME)).apply { addRow(arrayOf(uri.lastPathSegment)) }

    override fun getType(uri: Uri): String? = served[uri.lastPathSegment]?.type

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        opened += uri.lastPathSegment.orEmpty()
        val file = served[uri.lastPathSegment]?.file ?: throw FileNotFoundException()
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, args: Array<String>?) = 0

    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<String>?) = 0

    companion object {
        const val AUTHORITY = "app.mobile.test.picked"

        fun create(): PickedFilesProvider =
            Robolectric.buildContentProvider(PickedFilesProvider::class.java).create(AUTHORITY).get()
    }
}

/** The storage's PUT: what came is kept, and [answer] may hold it, report progress or refuse. */
class FakeUploadStorage : UploadStorage {
    class Put(val url: String, val contentType: String, val bytes: ByteArray, val file: File)

    val puts = mutableListOf<Put>()
    var answer: suspend (put: Put, onSent: (Long) -> Unit) -> Unit = { _, _ -> }

    override suspend fun put(url: String, contentType: String, file: File, onSent: (Long) -> Unit) {
        val put = Put(url, contentType, file.readBytes(), file)
        puts += put
        answer(put, onSent)
    }
}
