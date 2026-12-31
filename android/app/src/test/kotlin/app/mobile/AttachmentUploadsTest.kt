package app.mobile

import android.app.Application
import android.graphics.Bitmap
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import app.mobile.auth.SessionApi
import app.mobile.chats.ChannelAccess
import app.mobile.chats.ClosedChannels
import app.mobile.auth.Tokens
import app.mobile.data.Clock
import app.mobile.files.AttachmentUploads
import app.mobile.files.FILE_MAX_SIZE_BYTES
import app.mobile.files.MESSAGE_ATTACHMENTS_MAX
import app.mobile.files.StorageRefusedException
import app.mobile.files.UploadFailureReason
import app.mobile.files.UploadFiles
import app.mobile.files.UploadItem
import app.mobile.files.UploadRefusedException
import app.mobile.files.UploadSource
import app.mobile.files.UploadState
import app.mobile.files.heifToJpeg
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowContentResolver
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream

/** From a picked file to one the server has (UL-615), in virtual time and with the real files on the device. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], application = Application::class)
class AttachmentUploadsTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val directory = File(context.cacheDir, "uploads")
    private val channel = CHANNEL.toString()
    private val other = idOf("channel:other").toString()
    private val tokens = signedInStore()
    private val api = FakeFilesApi(now = { 0L })
    private val storage = FakeUploadStorage()
    private val access = ChannelAccess()
    private val closed = ClosedChannels()
    private lateinit var picker: PickedFilesProvider

    @Before
    fun emptyDevice() {
        directory.deleteRecursively()
        picker = PickedFilesProvider.create()
    }

    private fun test(toJpeg: ((File, File) -> Boolean)? = null, io: CoroutineDispatcher? = null, block: suspend TestScope.(AttachmentUploads) -> Unit) = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val clock = object : Clock {
            override fun now() = testScheduler.currentTime
            override fun elapsedRealtime() = testScheduler.currentTime
        }
        val files = if (toJpeg == null) UploadFiles(context, io ?: dispatcher) else UploadFiles(context, io ?: dispatcher, toJpeg)
        block(AttachmentUploads(SessionApi(api), tokens.signIns, files, storage, clock, scope, access = access, closed = closed))
        scope.cancel()
        runCurrent()
    }

    private fun text(name: String = "a.txt") = UploadSource.Picked(picker.serve(name, "text/plain", name.toByteArray()))

    private fun AttachmentUploads.only(): UploadItem = of(channel).single()

    private fun UploadItem.reason() = (state as UploadState.Failed).failure.reason

    private fun stored(): List<File> = directory.walkTopDown().filter { it.isFile }.toList()

    @Test
    fun aFileGoesThroughTheThreeRequests() = test { uploads ->
        val answered = CompletableDeferred<Unit>()
        storage.answer = { put, onSent ->
            onSent(put.bytes.size.toLong())
            answered.await()
        }

        assertEquals(0, uploads.attach(channel.uppercase(), listOf(text("notes.txt"))))
        assertEquals(UploadState.Preparing, uploads.only().state)
        runCurrent()
        assertEquals("never full while the server has not checked it", UploadState.Uploading(95), uploads.only().state)
        assertEquals("notes.txt", uploads.only().name)
        answered.complete(Unit)
        runCurrent()

        val request = api.uploadRequests.single()
        assertEquals(listOf("notes.txt", 9, "text/plain", CHANNEL, null), request.run { listOf(name, propertySize, mime, channelId, taskId) })
        val put = storage.puts.single()
        assertEquals("https://objects.example/put/1", put.url)
        assertEquals("text/plain", put.contentType)
        assertArrayEquals("notes.txt".toByteArray(), put.bytes)
        assertEquals(listOf(api.fileId(1)), api.completed)
        val ready = uploads.only().state as UploadState.Ready
        assertEquals(api.fileId(1).toString(), ready.attachment.fileId)
        assertEquals(9L, uploads.only().size)
    }

    /** What becomes of the bytes says nothing about the channel (UL-889). */
    @Test
    fun aLinkForAnUploadIsASignOfMembershipAndARefusalIsNot() = test { uploads ->
        storage.answer = { _, _ -> throw IOException("connection reset") }
        uploads.attach(channel, listOf(text()))
        runCurrent()
        assertEquals(listOf(1, 0), listOf(access.count(channel), access.count(other)))

        api.createAnswer = { throw httpError(403, """{"code":"channel.forbidden"}""") }
        uploads.attach(other, listOf(text()))
        runCurrent()
        assertEquals(listOf(1, 0), listOf(access.count(channel), access.count(other)))
        assertEquals("a loss of that channel only", listOf(0, 1), listOf(channel, other).map { access.observeLosses(it).first() })

        // Of the account, not of the channel.
        api.createAnswer = { throw httpError(403, """{"code":"auth.email_not_verified"}""") }
        uploads.attach(channel, listOf(text()))
        runCurrent()
        assertEquals(0, access.observeLosses(channel).first())
    }

    /** UL-1077: also once its chip is gone; the right to upload is another matter. */
    @Test
    fun onlyNoSuchChannelClosesTheChannel() = test { uploads ->
        val refused = mutableListOf<String>()
        closed.onRefused = { id, _, _, _ -> refused += id }
        for (code in listOf("channel.forbidden", "file.forbidden")) {
            api.createAnswer = { throw httpError(403, """{"code":"$code"}""") }
            uploads.attach(channel, listOf(text()))
            runCurrent()
        }
        assertEquals(emptyList<String>(), refused)

        api.createAnswer = { throw httpError(404, """{"code":"channel.not_found"}""") }
        uploads.attach(channel, listOf(text()))
        runCurrent()
        assertEquals(listOf(channel), refused)
    }

    @Test
    fun anImageStillBeingPreparedByTheServerIsReadyToSend() = test { uploads ->
        api.completeAnswer = { api.uploadedFile(it, "PENDING") }
        uploads.attach(channel, listOf(UploadSource.Picked(picker.serve("a.png", "image/png", byteArrayOf(1)))))
        runCurrent()

        assertEquals("PENDING", (uploads.only().state as UploadState.Ready).attachment.status)
        assertNotNull("the chip has a preview", uploads.only().previewPath)
        assertNotNull(uploads.take(channel))
    }

    @Test
    fun aFailedPutIsRetriedWithANewLink() = test { uploads ->
        storage.answer = { _, _ -> throw IOException("connection reset") }
        uploads.attach(channel, listOf(text()))
        runCurrent()
        assertEquals(UploadFailureReason.NETWORK, uploads.only().reason())
        assertTrue(api.completed.isEmpty())

        storage.answer = { _, _ -> }
        uploads.retry(channel, uploads.only().id)
        runCurrent()

        assertEquals(listOf("https://objects.example/put/1", "https://objects.example/put/2"), storage.puts.map { it.url })
        assertTrue(uploads.only().state is UploadState.Ready)
        assertEquals("the picker is asked once", 1, picker.opened.size)
    }

    @Test
    fun aLostAnswerOfCompleteCostsNoSecondUpload() = test { uploads ->
        api.completeAnswer = { throw IOException("timeout") }
        uploads.attach(channel, listOf(text()))
        runCurrent()
        assertEquals(UploadFailureReason.NETWORK, uploads.only().reason())

        api.completeAnswer = { api.uploadedFile(it) }
        uploads.retry(channel, uploads.only().id)
        runCurrent()

        assertTrue(uploads.only().state is UploadState.Ready)
        assertEquals(1, api.uploadRequests.size)
        assertEquals(1, storage.puts.size)
        assertEquals(listOf(api.fileId(1), api.fileId(1)), api.completed)
    }

    @Test
    fun aFileTheServerHasNoUseForIsUploadedAnew() {
        for ((status, code) in listOf(404 to "file.not_found", 409 to "file.not_uploaded", 409 to "file.rejected")) {
            api.uploadRequests.clear()
            api.completed.clear()
            test { uploads ->
                api.completeAnswer = { if (it == api.fileId(1)) throw httpError(status, """{"code":"$code"}""") else api.uploadedFile(it) }
                uploads.attach(channel, listOf(text()))
                runCurrent()
                assertEquals(code, (uploads.only().state as UploadState.Failed).failure.code)

                uploads.retry(channel, uploads.only().id)
                runCurrent()

                assertTrue(code, uploads.only().state is UploadState.Ready)
                assertEquals(code, 2, api.uploadRequests.size)
                assertEquals(listOf(api.fileId(1), api.fileId(1), api.fileId(2)), api.completed)
            }
        }
    }

    /** Of a proxy: the file is there, and only its completion is asked for again. */
    @Test
    fun aRefusalWithoutACodeNeedsNoNewUpload() = test { uploads ->
        api.completeAnswer = { throw bareError(404) }
        uploads.attach(channel, listOf(text()))
        runCurrent()
        assertTrue(uploads.only().state is UploadState.Failed)
        api.completeAnswer = { api.uploadedFile(it) }
        uploads.retry(channel, uploads.only().id)
        runCurrent()
        assertTrue(uploads.only().state is UploadState.Ready)
        assertEquals(1, api.uploadRequests.size)
    }

    @Test
    fun aLinkThatRanOutIsReplacedOnceByItself() = test { uploads ->
        storage.answer = { put, _ -> if (put.url.endsWith("/1")) throw StorageRefusedException(403) }
        uploads.attach(channel, listOf(text()))
        runCurrent()
        assertTrue(uploads.only().state is UploadState.Ready)
        assertEquals(2, storage.puts.size)

        storage.answer = { _, _ -> throw StorageRefusedException(403) }
        uploads.attach(channel, listOf(text("b.txt")))
        runCurrent()
        assertEquals(UploadFailureReason.EXPIRED, uploads.of(channel).last().reason())
        assertEquals("not for ever", 4, storage.puts.size)
    }

    @Test
    fun aFileBeingCheckedIsAskedForAgainAfterAPause() = test { uploads ->
        var held = 2
        api.completeAnswer = { if (held-- > 0) throw httpError(409, """{"code":"file.completing"}""") else api.uploadedFile(it) }
        uploads.attach(channel, listOf(text()))
        runCurrent()
        assertEquals(1, api.completed.size)
        advanceTimeBy(3_001)
        assertTrue(uploads.only().state is UploadState.Ready)
        assertEquals(3, api.completed.size)

        held = Int.MAX_VALUE
        uploads.attach(channel, listOf(text("b.txt")))
        advanceTimeBy(60_000)
        assertEquals("file.completing", (uploads.of(channel).last().state as UploadState.Failed).failure.code)
        assertEquals("bounded", 3 + 4, api.completed.size)
    }

    @Test
    fun aRateLimitHoldsRetryUntilTheWaitIsOver() = test { uploads ->
        api.createAnswer = { throw httpError(429, """{"code":"request.rate_limited","retryAfterMs":90000}""") }
        uploads.attach(channel, listOf(text()))
        runCurrent()
        assertEquals(UploadFailureReason.RATE_LIMITED, uploads.only().reason())
        api.createAnswer = { api.issued(it) }

        advanceTimeBy(89_000)
        uploads.retry(channel, uploads.only().id)
        runCurrent()
        assertEquals("too early", 1, api.uploadRequests.size)

        advanceTimeBy(1_001)
        uploads.retry(channel, uploads.only().id)
        uploads.retry(channel, uploads.only().id)
        runCurrent()
        assertTrue(uploads.only().state is UploadState.Ready)
        assertEquals("a second tap starts nothing", 2, api.uploadRequests.size)
    }

    @Test
    fun whatCannotBeSentFailsBeforeAnyRequest() = test { uploads ->
        // Whatever the picker says about it, the copy is measured.
        uploads.attach(
            channel,
            listOf(
                UploadSource.Picked(picker.serve("big.pdf", "application/pdf", FILE_MAX_SIZE_BYTES + 1)),
                UploadSource.Picked(picker.serve("clip.webm", "video/webm", byteArrayOf(1))),
                UploadSource.Picked(picker.serve("empty.txt", "text/plain", ByteArray(0))),
                UploadSource.Picked(Uri.parse("content://${PickedFilesProvider.AUTHORITY}/gone.txt")),
                // Another app's answer must not reach the app's own files.
                UploadSource.Picked(Uri.fromFile(File(context.filesDir, "secret.txt").apply { writeText("secret") })),
            ),
        )
        runCurrent()

        assertEquals(
            listOf(
                UploadFailureReason.TOO_LARGE, UploadFailureReason.TYPE, UploadFailureReason.EMPTY,
                UploadFailureReason.UNREADABLE, UploadFailureReason.UNREADABLE,
            ),
            uploads.of(channel).map { it.reason() },
        )
        assertTrue(api.uploadRequests.isEmpty())
        assertFalse("not even copied", "clip.webm" in picker.opened)
        uploads.of(channel).forEach { uploads.retry(channel, it.id) }
        runCurrent()
        assertTrue("none can be tried again", uploads.of(channel).all { it.state is UploadState.Failed })
    }

    @Test
    fun theCopyStopsAtTheLimit() = test { uploads ->
        var read = 0L
        val endless = object : InputStream() {
            override fun read() = error("in blocks only")

            override fun read(target: ByteArray, offset: Int, length: Int): Int {
                // An end after all, so that the test fails rather than fills the disk.
                if (read > 2 * FILE_MAX_SIZE_BYTES) return -1
                return length.also { read += it }
            }
        }
        val uri = picker.serve("endless.txt", "text/plain", 1L)
        shadowOf(context.contentResolver).registerInputStream(uri, endless)
        uploads.attach(channel, listOf(UploadSource.Picked(uri)))
        runCurrent()

        assertEquals(UploadFailureReason.TOO_LARGE, uploads.only().reason())
        assertTrue("read $read", read in FILE_MAX_SIZE_BYTES + 1..FILE_MAX_SIZE_BYTES + 64 * 1024)
        assertEquals("the part of it is gone", emptyList<File>(), stored())
    }

    @Test
    fun aCopyThatCannotBeWrittenIsNotCalledUnreadable() = test { uploads ->
        // A file where the folder should be: nothing can be written there.
        directory.deleteRecursively()
        directory.writeText("x")
        uploads.attach(channel, listOf(text()))
        runCurrent()
        assertEquals(UploadFailureReason.NO_SPACE, uploads.only().reason())

        directory.delete()
        uploads.retry(channel, uploads.only().id)
        runCurrent()
        assertTrue("there is room again", uploads.only().state is UploadState.Ready)
    }

    @Test
    fun theAppsOwnFilesCannotBePicked() = test { uploads ->
        val own = context.packageName + ".attachments"
        val shadow = shadowOf(context.contentResolver)
        for (address in listOf("content://$own/a.txt", "content://0@$own/a.txt").map(Uri::parse)) {
            ShadowContentResolver.registerProviderInternal(address.authority, picker)
            picker.serve("a.txt", "text/plain", "private".toByteArray())
            shadow.registerInputStream(address, "private".byteInputStream())
            uploads.attach(channel, listOf(UploadSource.Picked(address)))
            runCurrent()
            assertEquals(address.toString(), UploadFailureReason.UNREADABLE, uploads.of(channel).last().let { it.state as? UploadState.Failed }?.failure?.reason)
        }
        assertTrue(api.uploadRequests.isEmpty())
    }

    @Test
    fun aCopyFinishedAfterTheSignOutIsDeleted() {
        lateinit var current: AttachmentUploads
        test(
            // The conversion cannot be interrupted: it writes its file after the clean-up.
            toJpeg = { _, target ->
                runBlocking { current.onSignOut() }
                assertEquals(emptyList<File>(), stored())
                checkNotNull(target.parentFile).mkdirs()
                target.writeText("late")
                true
            },
            io = Dispatchers.Unconfined,
        ) { uploads ->
            current = uploads
            uploads.attach(channel, listOf(UploadSource.Picked(picker.serve("IMG_1.heic", "image/heic", byteArrayOf(1)))))
            runCurrent()

            assertEquals(emptyList<File>(), stored())
            assertTrue(api.uploadRequests.isEmpty())
        }
    }

    @Test
    fun exactlyTheLimitPasses() = test { uploads ->
        uploads.attach(channel, listOf(UploadSource.Picked(picker.serve("big.pdf", "application/pdf", FILE_MAX_SIZE_BYTES))))
        runCurrent()

        assertTrue(uploads.only().state is UploadState.Ready)
        assertEquals(FILE_MAX_SIZE_BYTES.toInt(), api.uploadRequests.single().propertySize)
    }

    @Test
    fun theEleventhFileIsNotAdded() = test { uploads ->
        assertEquals(0, uploads.attach(channel, List(8) { text("$it.txt") }))
        assertEquals(3, uploads.attach(channel, List(5) { text("n$it.txt") }))
        runCurrent()

        assertEquals(MESSAGE_ATTACHMENTS_MAX, uploads.of(channel).size)
        assertEquals("n1.txt", uploads.of(channel).last().name)
        assertEquals("another channel has its own ten", 0, uploads.attach(other, listOf(text())))
    }

    @Test
    fun sendWaitsForEveryFileAndTakesThemOnce() = test { uploads ->
        val held = CompletableDeferred<Unit>()
        storage.answer = { put, _ -> if (put.url.endsWith("/2")) held.await() }
        uploads.attach(channel, listOf(text("1.txt"), text("2.txt")))
        runCurrent()
        assertNull("one is uploading", uploads.take(channel))
        held.completeExceptionally(IOException())
        runCurrent()
        assertNull("one has failed", uploads.take(channel))
        uploads.remove(channel, uploads.of(channel).last().id)

        val taken = checkNotNull(uploads.take(channel))
        assertEquals(listOf("1.txt"), taken.map { it.name })
        assertNull("a second tap", uploads.take(channel))
        uploads.remove(channel, taken.single().id)
        assertEquals("not while it is on its way", 1, uploads.of(channel).size)

        uploads.giveBack(channel, taken)
        assertNotNull(uploads.take(channel))
        uploads.sent(channel, taken)
        runCurrent()
        assertTrue(uploads.of(channel).isEmpty())
        assertEquals("the queue needs only the ids", emptyList<File>(), stored())
    }

    @Test
    fun removeEndsThePutAndDeletesTheCopy() = test { uploads ->
        var cancelled = false
        storage.answer = { _, _ -> try { awaitCancellation() } finally { cancelled = true } }
        uploads.attach(channel, listOf(text()))
        runCurrent()
        assertEquals(1, stored().size)

        uploads.remove(channel, uploads.only().id)
        runCurrent()

        assertTrue(cancelled)
        assertTrue(uploads.of(channel).isEmpty())
        assertTrue(api.completed.isEmpty())
        assertEquals(emptyList<File>(), stored())
    }

    @Test
    fun aChannelsFilesAreItsOwn() = test { uploads ->
        val held = CompletableDeferred<Unit>()
        storage.answer = { put, _ -> if (put.url.endsWith("/1")) held.await() }
        uploads.attach(channel, listOf(text("a.txt")))
        runCurrent()
        uploads.attach(other, listOf(text("b.txt")))
        runCurrent()

        assertEquals("the first one still uploads", listOf("b.txt"), uploads.take(other)?.map { it.name })
        held.complete(Unit)
        runCurrent()
        assertEquals(listOf("a.txt"), uploads.take(channel)?.map { it.name })

        uploads.removeChannels(listOf(channel.uppercase()))
        assertTrue(uploads.of(channel).isEmpty())
        assertEquals(1, uploads.of(other).size)
    }

    @Test
    fun nothingOfASignInOutlivesIt() {
        val ends = listOf<suspend (AttachmentUploads) -> Unit>(
            { uploads ->
                tokens.signIns.change {
                    tokens.save(null)
                    uploads.onSignOut()
                }
            },
            // The next account begins right away.
            { uploads ->
                tokens.signIns.change {
                    uploads.onSignOut()
                    tokens.save(Tokens("next", "next"))
                }
            },
        )
        for (end in ends) {
            tokens.save(Tokens("a", "r"))
            api.uploadRequests.clear()
            api.completed.clear()
            storage.puts.clear()
            test { uploads ->
                var ended = 0
                // One is still on its way, the other waits for Send.
                storage.answer = { put, _ -> if (put.url.endsWith("/1")) try { awaitCancellation() } finally { ended += 1 } }
                uploads.attach(channel, listOf(text()))
                uploads.attach(other, listOf(text("ready.txt")))
                runCurrent()
                assertEquals(2, storage.puts.size)
                api.completed.clear()

                end(uploads)
                assertEquals("gone when the sign-out is over", emptyList<File>(), stored())
                runCurrent()
                assertEquals("the PUT does not go on", 1, ended)

                assertTrue(uploads.items.value.isEmpty())
                assertTrue("no request after it", api.completed.isEmpty())
                assertEquals(emptyList<File>(), stored())
            }
        }
    }

    @Test
    fun aFilePickedWhileTheAccountChangesIsNotTheNextUsers() = test { uploads ->
        tokens.signIns.change {
            uploads.onSignOut()
            uploads.attach(channel, listOf(text()))
            tokens.save(Tokens("next", "next"))
        }
        runCurrent()

        assertTrue(uploads.items.value.isEmpty())
        assertTrue(api.uploadRequests.isEmpty())
        assertEquals(emptyList<File>(), stored())
    }

    @Test
    fun aHeicPhotoGoesOutAsAJpegOfTheDeclaredSize() = test { uploads ->
        // Robolectric has no HEIC codec: the bytes are a PNG, the way through is the same.
        val png = ByteArrayOutputStream().also {
            Bitmap.createBitmap(20, 10, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG, 100, it)
        }.toByteArray()
        uploads.attach(channel, listOf(UploadSource.Picked(picker.serve("IMG_1.heic", "image/heic", png))))
        runCurrent()

        val put = storage.puts.single()
        assertEquals(listOf("IMG_1.jpg", "image/jpeg", put.bytes.size), api.uploadRequests.single().run { listOf(name, mime, propertySize) })
        assertEquals("a JPEG", listOf(0xFF.toByte(), 0xD8.toByte()), put.bytes.take(2))
    }

    @Test
    fun aHeicPhotoTheDeviceCannotReadIsRefused() = test(toJpeg = { _, target -> target.writeText("half"); false }) { uploads ->
        uploads.attach(channel, listOf(UploadSource.Picked(picker.serve("IMG_1.heic", "image/heic", byteArrayOf(1)))))
        runCurrent()

        assertEquals(UploadFailureReason.TYPE, uploads.only().reason())
        assertEquals(emptyList<File>(), stored())
        assertTrue(api.uploadRequests.isEmpty())
    }

    @Test
    fun theCamerasPhotoIsAttachedAndAClosedCameraLeavesNothing() = test { uploads ->
        val closed = checkNotNull(uploads.newPhoto()).apply { writeText("half") }
        uploads.attachPhoto(channel, closed.path, taken = false)
        runCurrent()
        assertTrue(uploads.of(channel).isEmpty())
        assertFalse(checkNotNull(closed.parentFile).exists())

        val photo = checkNotNull(uploads.newPhoto()).apply { writeText("jpeg") }
        uploads.attachPhoto(channel, photo.path, taken = true)
        runCurrent()
        assertEquals("image/jpeg", api.uploadRequests.single().mime)
        assertArrayEquals("jpeg".toByteArray(), storage.puts.single().bytes)

        uploads.attachPhoto(channel, File(context.filesDir, "secret.jpg").apply { writeText("x") }.path, taken = true)
        assertEquals("no other path", 1, uploads.of(channel).size)
    }

    @Test
    fun aStartDeletesWhatAnEndedProcessLeft() = test { uploads ->
        File(directory, "old/content").apply { checkNotNull(parentFile).mkdirs() }.writeText("x")
        val stale = checkNotNull(uploads.newPhoto()).apply { writeText("x") }
        checkNotNull(stale.parentFile).setLastModified(System.currentTimeMillis() - 2 * 60 * 60 * 1_000L)
        val waiting = checkNotNull(uploads.newPhoto()).apply { writeText("x") }
        storage.answer = { _, _ -> awaitCancellation() }
        uploads.attach(channel, listOf(text()))
        runCurrent()
        val current = storage.puts.single().file

        uploads.cleanUp()

        assertEquals("the photo the camera is taking, and the upload", setOf(waiting, current), stored().toSet())
    }

    @Test
    fun aLeftoverIsGoneBeforeAnotherCanAttachIt() = test { _ ->
        val files = UploadFiles(context, StandardTestDispatcher(testScheduler))
        val folders = List(2) { File(directory, "old$it").apply { mkdirs() } }
        folders.forEach { File(it, "content").writeText("x") }

        files.deleteLeftovers { folder, takeAway ->
            if (folder == folders[0]) {
                takeAway()
                assertFalse("while the caller holds its lock", folder.exists())
            }
        }

        assertEquals(listOf(File(folders[1], "content")), stored())
    }

    @Test
    fun aFullDeviceIsNotCalledAWrongType() {
        val png = File(context.cacheDir, "photo").apply {
            outputStream().use { Bitmap.createBitmap(20, 10, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
        val nowhere = File(context.cacheDir, "missing/converted")
        val refused = runCatching { heifToJpeg(png, nowhere) }.exceptionOrNull() as UploadRefusedException
        assertEquals(UploadFailureReason.NO_SPACE, refused.failure.reason)

        val noMemory = object : File(context.cacheDir, "converted") {
            override fun getPath(): String = throw OutOfMemoryError()
        }
        assertFalse("no memory to write it", heifToJpeg(png, noMemory))

        val broken = File(context.cacheDir, "broken").apply { writeText("not a photo") }
        assertFalse("cannot be decoded", heifToJpeg(broken, File(context.cacheDir, "converted")))
    }

    @Test
    fun aConversionWithoutRoomLeavesNothingAndCanBeRetried() {
        var room = false
        test(toJpeg = { _, target ->
            target.writeText("jpeg")
            if (!room) throw UploadRefusedException(UploadFailureReason.NO_SPACE)
            true
        }) { uploads ->
            uploads.attach(channel, listOf(UploadSource.Picked(picker.serve("IMG_1.heic", "image/heic", byteArrayOf(1)))))
            runCurrent()
            assertEquals(UploadFailureReason.NO_SPACE, uploads.only().reason())
            assertEquals("takes no room itself", emptyList<File>(), stored())

            room = true
            uploads.retry(channel, uploads.only().id)
            runCurrent()
            assertTrue(uploads.only().state is UploadState.Ready)
        }
    }

    @Test
    fun aCopyTheSystemDeletedIsNotAnEndlessRetry() = test { uploads ->
        storage.answer = { _, _ -> throw IOException() }
        uploads.attach(channel, listOf(text()))
        runCurrent()
        storage.puts.single().file.delete()

        uploads.retry(channel, uploads.only().id)
        runCurrent()

        assertEquals(UploadFailureReason.UNREADABLE, uploads.only().reason())
        assertEquals(1, api.uploadRequests.size)
    }

    @Test
    fun onlyThreeUploadAtOnceSoThatNoLinkRunsOutWaiting() = test { uploads ->
        val held = CompletableDeferred<Unit>()
        storage.answer = { _, _ -> held.await() }
        uploads.attach(channel, List(5) { text("$it.txt") })
        runCurrent()
        assertEquals(3, api.uploadRequests.size)

        held.complete(Unit)
        runCurrent()
        assertTrue(uploads.of(channel).all { it.state is UploadState.Ready })
    }
}
