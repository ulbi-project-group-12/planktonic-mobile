package app.mobile.files

import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import okio.BufferedSink
import okio.source
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** The PUT of a file straight to the storage. */
fun interface UploadStorage {
    /**
     * Throws [StorageRefusedException] for any answer but a success. [onSent] hears how many bytes have
     * left, on another thread; from the start again when the connection had to be made anew.
     */
    suspend fun put(url: String, contentType: String, file: File, onSent: (Long) -> Unit)
}

/**
 * A bare client, like the one of [AttachmentDownloader]: the session's interceptors are not part of it, so
 * no authorization header can reach the storage host. The link is signed for exactly [put]'s content type
 * and the file's length: the header goes out as it was given, and the body is never chunked.
 */
class OkHttpUploadStorage(
    private val client: OkHttpClient = OkHttpClient.Builder()
        // The storage answers only once it has stored it all.
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        // The link is for this host only.
        .followRedirects(false)
        .build(),
) : UploadStorage {
    override suspend fun put(url: String, contentType: String, file: File, onSent: (Long) -> Unit) {
        val request = Request.Builder().url(url).header("Content-Type", contentType).put(FileBody(file, onSent)).build()
        val status = suspendCancellableCoroutine { waiting ->
            val call = client.newCall(request)
            waiting.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) = waiting.resumeWithException(e)

                override fun onResponse(call: Call, response: Response) = response.use { waiting.resume(it.code) }
            })
        }
        if (status !in 200..299) throw StorageRefusedException(status)
    }

    private class FileBody(private val file: File, private val onSent: (Long) -> Unit) : RequestBody() {
        private val length = file.length()

        /** Null: the request has the header already, and OkHttp leaves that one alone. */
        override fun contentType(): MediaType? = null

        override fun contentLength(): Long = length

        override fun writeTo(sink: BufferedSink) {
            var sent = 0L
            onSent(0)
            file.source().use { source ->
                while (true) {
                    val read = source.read(sink.buffer, CHUNK)
                    if (read < 0) break
                    sink.emitCompleteSegments()
                    sent += read
                    onSent(sent)
                }
            }
        }
    }

    private companion object {
        const val CHUNK = 64L * 1024
    }
}
