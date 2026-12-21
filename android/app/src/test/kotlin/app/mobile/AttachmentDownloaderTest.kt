package app.mobile

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import app.mobile.api.apis.FilesApi
import app.mobile.api.models.FileDownloadDisposition
import app.mobile.api.models.FilesCreateUploadUrlRequest
import app.mobile.api.models.FilesDownload200Response
import app.mobile.api.models.FilesSignRequest
import app.mobile.auth.SessionApi
import app.mobile.files.AttachmentDownloadState
import app.mobile.files.AttachmentDownloader
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.net.InetSocketAddress
import java.net.URI
import java.time.OffsetDateTime
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** The downloader talks to the storage host over real HTTP; a loopback server stands in for it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class AttachmentDownloaderTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private lateinit var server: HttpServer

    /** null means hang until [release] is opened, as a slow storage host would. */
    private var answer: Pair<Int, ByteArray>? = null
    private var release: CountDownLatch? = null
    private lateinit var requested: CountDownLatch

    @Before
    fun startServer() {
        File(context.cacheDir, "attachments").deleteRecursively()
        requested = CountDownLatch(1)
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            requested.countDown()
            val current = answer
            if (current == null) {
                release?.await(10, TimeUnit.SECONDS)
                exchange.sendResponseHeaders(200, 0)
                exchange.responseBody.use { it.write(byteArrayOf(1)) }
            } else {
                exchange.sendResponseHeaders(current.first, current.second.size.toLong())
                exchange.responseBody.use { it.write(current.second) }
            }
            exchange.close()
        }
        server.start()
    }

    @After
    fun stopServer() {
        server.stop(0)
    }

    private fun downloader(store: MemoryTokenStore, scope: CoroutineScope): AttachmentDownloader {
        val api = object : FilesApi {
            override suspend fun filesDownload(fileId: UUID, `as`: FileDownloadDisposition?) = FilesDownload200Response(
                expiresAt = OffsetDateTime.now().plusMinutes(10),
                url = URI("http://127.0.0.1:${server.address.port}/$fileId"),
            )

            override suspend fun filesSign(filesSignRequest: FilesSignRequest) = throw UnsupportedOperationException()
            override suspend fun filesComplete(fileId: UUID) = throw UnsupportedOperationException()
            override suspend fun filesCreateUploadUrl(filesCreateUploadUrlRequest: FilesCreateUploadUrlRequest) = throw UnsupportedOperationException()
        }
        return AttachmentDownloader(SessionApi(api), store.signIns, context, scope)
    }

    private suspend fun waitFor(what: String, condition: () -> Boolean) {
        val end = System.currentTimeMillis() + 5_000
        while (!condition()) {
            check(System.currentTimeMillis() < end) { "timed out waiting for $what" }
            delay(10)
        }
    }

    @Test
    fun aDownloadStoresTheBytesUnderTheSanitisedName() = runBlocking {
        answer = 200 to "pdf-bytes".toByteArray()
        val store = signedInStore()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val downloader = downloader(store, scope)
            val id = UUID.randomUUID()

            downloader.download(id.toString(), "../evil report.pdf", "application/pdf")

            waitFor("the download to finish") {
                downloader.states.value[id.toString()] is AttachmentDownloadState.Ready
            }
            val ready = downloader.states.value[id.toString()] as AttachmentDownloadState.Ready
            assertEquals("_evil report.pdf", ready.fileName)
            assertEquals("pdf-bytes", File(ready.filePath).readText())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun aRefusedDownloadReportsFailed() = runBlocking {
        answer = 500 to byteArrayOf()
        val store = signedInStore()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val downloader = downloader(store, scope)
            val id = UUID.randomUUID()

            downloader.download(id.toString(), "report.pdf", "application/pdf")

            waitFor("the failure") { downloader.states.value[id.toString()] == AttachmentDownloadState.Failed }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun signOutDuringADownloadLeavesNoStateAndNoFile() = runBlocking {
        answer = null
        release = CountDownLatch(1)
        val store = signedInStore()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val downloader = downloader(store, scope)
            val id = UUID.randomUUID()

            downloader.download(id.toString(), "report.pdf", "application/pdf")
            assertTrue("the storage request started", requested.await(5, TimeUnit.SECONDS))

            // The session ends first, then the hook runs, as in AuthRepository.
            store.save(null)
            downloader.onSignOut()
            release?.countDown()
            delay(500)

            assertTrue(downloader.states.value.isEmpty())
            assertFalse(File(context.cacheDir, "attachments/$id/report.pdf").exists())
        } finally {
            release?.countDown()
            scope.cancel()
        }
    }
}
