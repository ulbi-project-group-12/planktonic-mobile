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
import app.mobile.files.AttachmentImageCacheSignOut
import app.mobile.files.AttachmentLinkState
import app.mobile.files.AttachmentSessionCleanup
import app.mobile.files.FileLinkRepository
import app.mobile.data.Clock
import coil3.ColorImage
import coil3.SingletonImageLoader
import coil3.memory.MemoryCache
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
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
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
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
        // Two downloads at once: one that hangs must not hold up the other.
        server.executor = Executors.newCachedThreadPool()
        server.start()
    }

    @After
    fun stopServer() {
        server.stop(0)
        (server.executor as ExecutorService).shutdownNow()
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
            assertEquals(emptyList<File>(), storedFiles())
        } finally {
            release?.countDown()
            scope.cancel()
        }
    }

    private fun storedFiles() = File(context.cacheDir, "attachments").walk().filter { it.isFile }.toList()

    private suspend fun AttachmentDownloader.ready(id: UUID): File {
        waitFor("the download to finish") { states.value[id.toString()] is AttachmentDownloadState.Ready }
        return File((states.value[id.toString()] as AttachmentDownloadState.Ready).filePath)
    }

    @Test
    fun aFileNamedLikeATemporaryOneIsStored() = runBlocking {
        answer = 200 to "bytes".toByteArray()
        val store = signedInStore()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val id = UUID.randomUUID()
            for (name in listOf("${store.current.signIn}.download", "$id.download")) {
                val downloader = downloader(store, scope)
                downloader.download(id.toString(), name, "application/octet-stream")
                waitFor("an outcome") { downloader.states.value[id.toString()].let { it != null && it != AttachmentDownloadState.Loading } }
                assertEquals(name, "bytes", downloader.ready(id).readText())
            }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun aLateJobOfAnEndedSignInLeavesTheNextOnesFileAlone() = runBlocking {
        answer = null
        release = CountDownLatch(1)
        val store = signedInStore()
        val job = SupervisorJob()
        val lateJob = SupervisorJob()
        try {
            val id = UUID.randomUUID()
            // Its storage call escapes the sign-out's cancel, as one registered just after it does.
            downloader(store, CoroutineScope(lateJob + Dispatchers.Default)).download(id.toString(), "report.pdf", "application/pdf")
            assertTrue("the storage request started", requested.await(5, TimeUnit.SECONDS))

            store.save(app.mobile.auth.Tokens("next-access", "next-refresh"))
            answer = 200 to "next".toByteArray()
            val next = downloader(store, CoroutineScope(job + Dispatchers.Default))
            next.download(id.toString(), "report.pdf", "application/pdf")
            val file = next.ready(id)
            release?.countDown()
            waitFor("the late job to end") { lateJob.children.none() }

            assertEquals(listOf(file.absoluteFile), storedFiles().map { it.absoluteFile })
            assertEquals("next", file.readText())
        } finally {
            release?.countDown()
            job.cancel()
            lateJob.cancel()
        }
    }

    @Test
    fun aSessionThatEndsOnItsOwnTakesItsAttachmentsAlong() = runBlocking {
        answer = 200 to "bytes".toByteArray()
        val store = signedInStore()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val downloader = downloader(store, scope)
            val links = FileLinkRepository(SessionApi(FakeFilesApi(now = { 0L })), store.signIns, Clock { 0L }, scope)
            val images = SingletonImageLoader.get(context).memoryCache!!
            val image = MemoryCache.Key("1:file:thumb")
            AttachmentSessionCleanup(store.signIns, links, downloader, AttachmentImageCacheSignOut(context), scope).start()
            val id = UUID.randomUUID()
            downloader.download(id.toString(), "report.pdf", "application/pdf")
            val file = downloader.ready(id)
            links.request(id.toString())
            waitFor("the link") { links.states.value[id.toString()] is AttachmentLinkState.Signed }
            images[image] = MemoryCache.Value(ColorImage())

            // The server refused the refresh token: no sign-out, no hooks.
            store.rotate(store.current.tokens.refreshToken, null)

            waitFor("the clean-up") { !file.exists() && images[image] == null && links.states.value.isEmpty() }
            assertTrue(downloader.states.value.isEmpty())
            assertEquals(emptyList<File>(), storedFiles())
        } finally {
            scope.cancel()
        }
    }
}
