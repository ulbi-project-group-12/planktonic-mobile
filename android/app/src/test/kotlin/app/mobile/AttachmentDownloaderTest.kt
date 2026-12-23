package app.mobile

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import app.mobile.api.apis.FilesApi
import app.mobile.api.models.FileDownloadDisposition
import app.mobile.api.models.FilesCreateUploadUrlRequest
import app.mobile.api.models.FilesDownload200Response
import app.mobile.api.models.FilesSignRequest
import app.mobile.auth.EncryptedTokenStore
import app.mobile.auth.SessionApi
import app.mobile.auth.SignIns
import app.mobile.files.AttachmentDownloadState
import app.mobile.files.AttachmentDownloader
import app.mobile.files.AttachmentImageCacheSignOut
import app.mobile.files.AttachmentLinkState
import app.mobile.files.AttachmentSessionCleanup
import app.mobile.files.AttachmentUploads
import app.mobile.files.DOWNLOAD_IN_USE_MS
import app.mobile.files.DOWNLOAD_MAX_AGE_MS
import app.mobile.files.FileLinkRepository
import app.mobile.files.StoredDownload
import app.mobile.files.UploadFiles
import app.mobile.files.UploadSource
import app.mobile.data.Clock
import coil3.ColorImage
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.annotation.DelicateCoilApi
import coil3.disk.DiskCache
import coil3.disk.directory
import coil3.memory.MemoryCache
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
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
import java.io.IOException
import java.net.InetSocketAddress
import java.net.URI
import java.time.OffsetDateTime
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** The downloader talks to the storage host over real HTTP; a loopback server stands in for it. */
@OptIn(DelicateCoilApi::class)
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
            // Before the signal: the test sets the next answer once it has seen this request.
            val current = answer
            requested.countDown()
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

    private fun uploads(store: MemoryTokenStore, scope: CoroutineScope) =
        AttachmentUploads(SessionApi(FakeFilesApi(now = { 0L })), store.signIns, UploadFiles(context), { _, _, _, _ -> }, Clock { 0L }, scope)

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

            waitFor("the failure") { downloader.states.value[id.toString()] is AttachmentDownloadState.Failed }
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

    @Test
    fun aFileThatArrivesAfterItsSessionEndedIsNotPutInPlace() = runBlocking {
        answer = null
        release = CountDownLatch(1)
        val store = signedInStore()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val id = UUID.randomUUID()
            // Replaced by the new one, if that were put in its place even for a moment.
            val place = stored("${store.current.signIn}/$id/report.pdf", 0)
            downloader(store, scope).download(id.toString(), "report.pdf", "application/pdf")
            assertTrue("the storage request started", requested.await(5, TimeUnit.SECONDS))

            // Its storage call escapes the sign-out's cancel.
            store.save(null)
            release?.countDown()
            waitFor("the job to end") { scope.coroutineContext[Job]!!.children.none() }

            assertEquals(listOf(place), storedFiles())
            assertEquals("bytes", place.readText())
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
            assertTrue("the late job is still out", lateJob.children.any())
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

    private fun stored(path: String, ageMs: Long) = File(context.cacheDir, "attachments/$path").apply {
        parentFile!!.mkdirs()
        writeText("bytes")
        assertTrue(setLastModified(System.currentTimeMillis() - ageMs))
    }

    @Test
    fun aLaunchDropsOldDownloadsAndTheFoldersOfEndedSignIns() = runBlocking {
        val store = signedInStore()
        val signIn = store.current.signIn
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val old = stored("$signIn/${UUID.randomUUID()}/old.pdf", DOWNLOAD_MAX_AGE_MS + 60_000)
            val unfinished = stored("$signIn/${UUID.randomUUID()}.download", DOWNLOAD_MAX_AGE_MS + 60_000)
            val ended = stored("${signIn + 7}/${UUID.randomUUID()}/ended.pdf", DOWNLOAD_IN_USE_MS + 60_000)
            val shared = stored("${signIn + 8}/${UUID.randomUUID()}/shared.pdf", 60_000)
            val recent = stored("$signIn/${UUID.randomUUID()}/recent.pdf", DOWNLOAD_IN_USE_MS + 60_000)
            val links = FileLinkRepository(SessionApi(FakeFilesApi(now = { 0L })), store.signIns, Clock { 0L }, scope)

            AttachmentSessionCleanup(store.signIns, links, downloader(store, scope), AttachmentImageCacheSignOut(context), uploads(store, scope), scope).start()

            waitFor("the clean-up") { !old.parentFile!!.exists() && !unfinished.exists() && !ended.parentFile!!.parentFile!!.exists() }
            assertEquals(setOf(shared, recent), storedFiles().toSet())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun aRestoredSessionKeepsItsFilesOfTheLastProcess() = runBlocking {
        // Signed in by this process, then loaded by the next one.
        val secrets = MemorySecretFile()
        EncryptedTokenStore(FakeCipher(), secrets).save(app.mobile.auth.Tokens("access", "refresh"))
        val restored = EncryptedTokenStore(FakeCipher(), secrets)
        assertEquals(0, restored.session.value?.signIn)
        val kept = stored("1/${UUID.randomUUID()}/report.download", DOWNLOAD_IN_USE_MS + 60_000)
        val old = stored("1/${UUID.randomUUID()}/old.pdf", DOWNLOAD_MAX_AGE_MS + 60_000)
        // Never finished, so nobody can be missing it.
        val part = stored("1/${UUID.randomUUID()}.download", DOWNLOAD_IN_USE_MS + 60_000)

        AttachmentDownloader(SessionApi(FakeFilesApi(now = { 0L })), SignIns(restored), context, this).cleanUp()

        assertEquals(listOf(kept), storedFiles())
        assertTrue(!old.exists() && !part.exists())
    }

    /** Calls [then] with every answer, in the very moment it is published. */
    private fun CoroutineScope.onReady(downloader: AttachmentDownloader, id: UUID, then: (AttachmentDownloadState.Ready) -> Unit) =
        launch(Dispatchers.Unconfined) {
            downloader.states.map { it[id.toString()] }.distinctUntilChanged().collect { if (it is AttachmentDownloadState.Ready) then(it) }
        }

    @Test
    fun aTapInTheMomentOfAnAnswerGetsItsOwn() = runBlocking {
        answer = 200 to "bytes".toByteArray()
        val store = signedInStore()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val downloader = downloader(store, scope)
            val id = UUID.randomUUID()
            val answers = java.util.concurrent.atomic.AtomicInteger()
            // After the downloaded file, and after the one that was there already.
            scope.onReady(downloader, id) {
                if (answers.incrementAndGet() < 3) downloader.download(id.toString(), "report.pdf", "application/pdf")
            }

            downloader.download(id.toString(), "report.pdf", "application/pdf")

            waitFor("three answers") { answers.get() == 3 }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun aJobThatEndsLeavesTheNextOneOfTheSameFileAtWork() = runBlocking {
        answer = 200 to "bytes".toByteArray()
        release = CountDownLatch(1)
        val store = signedInStore()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val downloader = downloader(store, scope)
            val id = UUID.randomUUID()
            val collector = scope.onReady(downloader, id) {
                // Gone at once, so the next ask downloads it again, from a storage that hangs.
                File(it.filePath).delete()
                answer = null
                requested = CountDownLatch(1)
                downloader.download(id.toString(), "report.pdf", "application/pdf")
            }
            downloader.download(id.toString(), "report.pdf", "application/pdf")
            waitFor("the first job to end") { answer == null && scope.coroutineContext[Job]!!.children.count { it != collector } == 1 }
            assertTrue("the second one is out", requested.await(5, TimeUnit.SECONDS))
            val target = stored("${store.current.signIn}/$id/report.pdf", DOWNLOAD_MAX_AGE_MS + 60_000)
            requested = CountDownLatch(1)

            downloader.cleanUp()
            assertTrue("still being downloaded", target.exists())

            collector.cancel()
            val jobs = scope.coroutineContext[Job]!!.children.filter { it != collector }.toList()
            downloader.download(id.toString(), "report.pdf", "application/pdf")
            assertEquals("no second download beside it", jobs, scope.coroutineContext[Job]!!.children.filter { it != collector }.toList())
        } finally {
            release?.countDown()
            scope.cancel()
        }
    }

    @Test
    fun aFileFromTheFutureCountsAsUsedNow() = runBlocking {
        val store = signedInStore()
        val file = stored("${store.current.signIn}/${UUID.randomUUID()}/ahead.pdf", -DOWNLOAD_MAX_AGE_MS)
        val before = System.currentTimeMillis()

        downloader(store, this).cleanUp()

        assertTrue("it is not old", file.exists())
        assertTrue(file.lastModified() in before - 1_000..System.currentTimeMillis())
    }

    @Test
    fun aFileUsedSinceItWasListedIsNotDeleted() = runBlocking {
        val store = signedInStore()
        val downloader = downloader(store, this)
        val file = stored("${store.current.signIn}/${UUID.randomUUID()}/report.pdf", DOWNLOAD_MAX_AGE_MS)
        val listed = StoredDownload(file, file.length(), file.lastModified())
        // A tap whose job is over by now.
        assertTrue(file.setLastModified(System.currentTimeMillis()))

        downloader.deleteUnlessUsed(listed)
        assertTrue(file.exists())

        downloader.deleteUnlessUsed(listed.copy(usedAt = file.lastModified()))
        assertTrue("not used since", !file.exists())
    }

    @Test
    fun aDownloadCleansUpAfterItself() = runBlocking {
        answer = 200 to "bytes".toByteArray()
        val store = signedInStore()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val old = stored("${store.current.signIn}/${UUID.randomUUID()}/old.pdf", DOWNLOAD_MAX_AGE_MS + 60_000)
            val downloader = downloader(store, scope)
            val id = UUID.randomUUID()

            downloader.download(id.toString(), "report.pdf", "application/pdf")

            val file = downloader.ready(id)
            waitFor("the clean-up") { !old.exists() }
            assertTrue(file.exists())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun aFileBeingDownloadedIsNotCleanedUp() = runBlocking {
        answer = null
        release = CountDownLatch(1)
        val store = signedInStore()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val downloader = downloader(store, scope)
            val id = UUID.randomUUID()
            val signIn = store.current.signIn
            // As old as it gets, by a clock that was set forward for one.
            val target = stored("$signIn/$id/report.pdf", DOWNLOAD_MAX_AGE_MS + 60_000)
            val temporary = stored("$signIn/$id.download", DOWNLOAD_MAX_AGE_MS + 60_000)
            downloader.download(id.toString(), "report.pdf", "application/pdf")
            assertTrue("the storage request started", requested.await(5, TimeUnit.SECONDS))

            downloader.cleanUp()

            assertEquals(setOf(target, temporary), storedFiles().toSet())
        } finally {
            release?.countDown()
            scope.cancel()
        }
    }

    @Test
    fun anOldFileAskedForAgainIsAnsweredAnewAndKept() = runBlocking {
        answer = 200 to "bytes".toByteArray()
        val store = signedInStore()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val downloader = downloader(store, scope)
            val id = UUID.randomUUID()
            downloader.download(id.toString(), "report.pdf", "application/pdf")
            val file = downloader.ready(id)
            waitFor("the job to end") { scope.coroutineContext[Job]!!.children.none() }
            val first = downloader.states.value[id.toString()]
            assertTrue(file.setLastModified(System.currentTimeMillis() - DOWNLOAD_MAX_AGE_MS - 60_000))
            // Another download would fail.
            answer = 500 to byteArrayOf()

            downloader.download(id.toString(), "report.pdf", "application/pdf")

            waitFor("another answer") { downloader.states.value[id.toString()].let { it is AttachmentDownloadState.Ready && it != first } }
            downloader.cleanUp()
            assertEquals("bytes", file.readText())
        } finally {
            scope.cancel()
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
            val uploads = uploads(store, scope)
            AttachmentSessionCleanup(store.signIns, links, downloader, AttachmentImageCacheSignOut(context), uploads, scope).start()
            uploads.attach("channel", listOf(UploadSource.Picked(android.net.Uri.parse("content://nowhere/report.pdf"))))
            val id = UUID.randomUUID()
            downloader.download(id.toString(), "report.pdf", "application/pdf")
            val file = downloader.ready(id)
            links.request(id.toString())
            waitFor("the link") { links.states.value[id.toString()] is AttachmentLinkState.Signed }
            images[image] = MemoryCache.Value(ColorImage())

            // The server refused the refresh token: no sign-out, no hooks.
            store.rotate(store.current.tokens.refreshToken, null)

            waitFor("the clean-up") { !file.exists() && images[image] == null && links.states.value.isEmpty() }
            waitFor("the composer's files") { uploads.items.value.isEmpty() }
            assertTrue(downloader.states.value.isEmpty())
            assertEquals(emptyList<File>(), storedFiles())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun aDiskCacheThatCannotBeClearedStopsNothing() = runBlocking {
        val real = DiskCache.Builder().directory(File(context.cacheDir, "full-disk")).build()
        val disk = object : DiskCache by real {
            override fun clear() = throw IOException("no space left on device")
        }
        SingletonImageLoader.setUnsafe(ImageLoader.Builder(context).diskCache(disk).build())
        try {
            val images = SingletonImageLoader.get(context).memoryCache!!
            val image = MemoryCache.Key("1:file:thumb")
            images[image] = MemoryCache.Value(ColorImage())

            AttachmentImageCacheSignOut(context).onSignOut()

            assertEquals(null, images[image])
        } finally {
            SingletonImageLoader.reset()
        }
    }

    @Test
    fun theCleanUpOfAnEndedSessionLeavesTheNextOneAlone() = runBlocking {
        val store = signedInStore()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val links = FileLinkRepository(SessionApi(FakeFilesApi(now = { 0L })), store.signIns, Clock { 0L }, scope)
            AttachmentSessionCleanup(store.signIns, links, downloader(store, scope), AttachmentImageCacheSignOut(context), uploads(store, scope), scope).start()
            val images = SingletonImageLoader.get(context).memoryCache!!
            val image = MemoryCache.Key("2:file:thumb")

            store.signIns.change {
                // Seen by the clean-up, which waits for its turn; by then somebody is signed in again.
                store.rotate(store.current.tokens.refreshToken, null)
                store.save(app.mobile.auth.Tokens("next-access", "next-refresh"))
                images[image] = MemoryCache.Value(ColorImage())
            }
            delay(300)

            assertTrue("the next session's cache stays", images[image] != null)
        } finally {
            scope.cancel()
        }
    }
}
