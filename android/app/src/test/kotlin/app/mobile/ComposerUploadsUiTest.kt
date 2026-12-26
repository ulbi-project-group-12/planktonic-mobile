package app.mobile

import android.app.Application
import android.content.ActivityNotFoundException
import android.content.pm.PackageManager
import android.net.Uri
import android.os.SystemClock
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.core.app.ActivityOptionsCompat
import androidx.core.content.FileProvider
import androidx.test.core.app.ApplicationProvider
import app.mobile.data.local.MessageAttachment
import app.mobile.data.local.MessageStatus
import app.mobile.files.UploadFailure
import app.mobile.files.UploadFailureReason
import app.mobile.files.UploadItem
import app.mobile.files.UploadState
import app.mobile.ui.feed.AttachButton
import app.mobile.ui.feed.AttachmentActions
import app.mobile.ui.feed.ChannelFeed
import app.mobile.ui.feed.FeedItem
import app.mobile.ui.feed.FeedUi
import app.mobile.ui.feed.MessageActions
import app.mobile.ui.feed.MessageEdit
import app.mobile.ui.feed.SkippedUploads
import app.mobile.ui.feed.UploadActions
import app.mobile.ui.theme.AppTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowSystemClock
import org.robolectric.util.ReflectionHelpers
import java.io.File
import java.time.Duration

/** The composer's files, and the rows of messages that wait with theirs (UL-615). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], application = Application::class, qualifiers = "w360dp-h640dp")
class ComposerUploadsUiTest {
    @get:Rule
    val compose = createComposeRule()

    private var ui by mutableStateOf(FeedUi(emptyList()))
    private val sent = mutableListOf<String>()
    private val retried = mutableListOf<String>()
    private val removed = mutableListOf<String>()
    private val resent = mutableListOf<FeedItem>()
    private val deleted = mutableListOf<FeedItem>()
    private val links = mutableListOf<String>()
    private var full = 0
    private var typed = 0

    private val file = MessageAttachment("00000000-0000-4000-8000-0000000000f1", "image/png", "pic.png", 10, "READY", 200, 150)

    private fun upload(n: Int, state: UploadState) = UploadItem("u$n", "file$n.txt", 10, state)

    private fun ready(n: Int) = upload(n, UploadState.Ready(file))

    private fun failed(n: Int, failure: UploadFailure) = upload(n, UploadState.Failed(failure))

    private fun show(state: FeedUi) {
        ui = state
        compose.setContent {
            AppTheme {
                ChannelFeed(
                    ui,
                    onLoadOlder = {},
                    onRefresh = {},
                    onSend = { sent += it.text; true },
                    onRetry = { resent += it },
                    actions = MessageActions(onDelete = { deleted += it }, onDraft = { typed += 1 }),
                    attachmentActions = AttachmentActions(requestLink = { links += it }),
                    uploadActions = UploadActions(full = { full += 1 }, retry = { retried += it }, remove = { removed += it }),
                )
            }
        }
        compose.waitForIdle()
    }

    private fun stateOfSend() =
        compose.onNodeWithContentDescription("Send").fetchSemanticsNode().config.getOrNull(SemanticsProperties.StateDescription)

    @Test
    fun typingADraftIsTold() {
        show(FeedUi(emptyList()))

        compose.onNode(hasSetTextAction()).performTextInput("half a thought")

        assertTrue(typed > 0)
    }

    @Test
    fun sendWaitsAndSaysWhy() {
        show(FeedUi(emptyList(), uploads = listOf(ready(1), upload(2, UploadState.Uploading(40)))))
        compose.onNodeWithContentDescription("Send").assertIsNotEnabled()
        assertEquals("The message can be sent once the files are uploaded", stateOfSend())
        compose.onNodeWithText("Uploading 40%", substring = true).assertExists()

        ui = ui.copy(uploads = listOf(ready(1), failed(2, UploadFailure(UploadFailureReason.NETWORK))))
        compose.onNodeWithContentDescription("Send").assertIsNotEnabled()
        assertEquals("To send, retry or remove the files that did not upload: 1", stateOfSend())

        ui = ui.copy(uploads = listOf(ready(1)))
        compose.onNodeWithContentDescription("Send").assertIsEnabled().performClick()
        assertEquals("files alone are a message", listOf(""), sent)
    }

    @Test
    fun aFailedFileOutOfSightIsNamedUnderTheStrip() {
        val uploads = (1..9).map(::ready) + failed(10, UploadFailure(UploadFailureReason.TOO_LARGE))
        show(FeedUi(emptyList(), uploads = uploads))

        val line = compose.onNode(hasContentDescription("Send waits. Not uploaded (1 of 10): file10.txt. The file is larger than 25 MB"))
        line.assertIsDisplayed()
        compose.onNodeWithContentDescription("Remove file10.txt").assertDoesNotExist()
        line.performClick()
        compose.waitForIdle()
        compose.onNodeWithContentDescription("Remove file10.txt").assertIsDisplayed()
        compose.onNodeWithContentDescription("Retry uploading file10.txt").assertDoesNotExist()
    }

    @Test
    fun aRateLimitNamesTheWaitFirstAndHoldsRetry() {
        val inAnHour = SystemClock.elapsedRealtime() + 57 * 60_000L
        show(FeedUi(emptyList(), uploads = listOf(failed(1, UploadFailure(UploadFailureReason.RATE_LIMITED, retryAt = inAnHour)))))
        compose.onNode(hasContentDescription("Retry in 57 min: too many uploads", substring = true)).assertIsDisplayed()
        compose.onNodeWithContentDescription("Retry uploading file1.txt").assertIsNotEnabled()

        ui = ui.copy(uploads = listOf(failed(1, UploadFailure(UploadFailureReason.RATE_LIMITED, retryAt = 0))))
        compose.onNodeWithContentDescription("Retry uploading file1.txt").assertIsEnabled()
    }

    @Test
    fun aSecondTapOnRetryRemovesNothing() {
        val first = failed(1, UploadFailure(UploadFailureReason.NETWORK))
        // Two reasons make the text above the strip three lines long, and it gets shorter after the tap.
        show(FeedUi(emptyList(), uploads = listOf(first, failed(2, UploadFailure(UploadFailureReason.EXPIRED)))))
        val bounds = compose.onNodeWithContentDescription("Retry uploading file1.txt").fetchSemanticsNode().boundsInRoot
        val before = compose.onNodeWithContentDescription("Remove file1.txt").getUnclippedBoundsInRoot()

        fun tap(at: Offset) = compose.onRoot().performTouchInput { down(at); up() }
        tap(bounds.center)
        ui = ui.copy(uploads = listOf(upload(1, UploadState.Uploading(0)), ready(2)))
        compose.waitForIdle()
        tap(bounds.center)
        compose.waitForIdle()

        assertEquals(listOf("u1"), retried)
        assertEquals(emptyList<String>(), removed)
        val after = compose.onNodeWithContentDescription("Remove file1.txt").getUnclippedBoundsInRoot()
        assertEquals("Remove keeps its place", before, after)
        compose.onNodeWithContentDescription("Remove file1.txt").performClick()
        assertEquals(listOf("u1"), removed)
    }

    @Test
    fun aDoubleTapOnRemoveTakesOneFile() {
        show(FeedUi(emptyList(), uploads = listOf(ready(1), ready(2), ready(3))))
        val place = compose.onNodeWithContentDescription("Remove file1.txt").fetchSemanticsNode().boundsInRoot.center
        fun tap() {
            compose.onRoot().performTouchInput { down(place); up() }
            compose.waitForIdle()
        }
        tap()
        ui = ui.copy(uploads = ui.uploads.drop(1))
        compose.waitForIdle()
        tap()
        assertEquals("the next one slid under the finger", listOf("u1"), removed)

        ShadowSystemClock.advanceBy(Duration.ofMillis(400))
        tap()
        assertEquals("a tap meant for it", listOf("u1", "u2"), removed)
    }

    @Test
    fun talkBackGetsRetryAndRemoveOnTheChip() {
        show(FeedUi(emptyList(), uploads = listOf(failed(1, UploadFailure(UploadFailureReason.NETWORK)))))
        val chip = SemanticsMatcher("has the chip's actions") { node ->
            node.config.getOrNull(SemanticsActions.CustomActions).orEmpty().map { it.label } ==
                listOf("Retry uploading file1.txt", "Remove file1.txt")
        }
        val actions = compose.onNode(chip).fetchSemanticsNode().config[SemanticsActions.CustomActions]
        compose.runOnUiThread { actions.forEach { it.action() } }

        assertEquals(listOf("u1"), retried)
        assertEquals(listOf("u1"), removed)
    }

    @Test
    fun aFullMessageSaysSoInsteadOfOpeningThePickers() {
        show(FeedUi(emptyList(), uploads = (1..10).map(::ready)))
        compose.onNodeWithContentDescription("Attach a file").performClick()
        assertEquals(1, full)
        compose.onNodeWithText("Photos and videos").assertDoesNotExist()

        ui = ui.copy(skippedUploads = SkippedUploads(1, 3))
        compose.onNodeWithText("A message holds up to 10 files. Not added: 3.").assertIsDisplayed()

        ui = ui.copy(uploads = listOf(ready(1)), skippedUploads = null)
        compose.onNodeWithContentDescription("Attach a file").performClick()
        compose.onNodeWithText("Photos and videos").assertIsDisplayed()
        compose.onNodeWithText("Files").assertIsDisplayed()
    }

    /** The other apps: what was launched is kept, and [answer] is their result. */
    private class OtherApps : ActivityResultRegistry(), ActivityResultRegistryOwner {
        override val activityResultRegistry get() = this
        val launched = mutableListOf<Pair<Int, Any?>>()
        var missing = false

        override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?) {
            if (missing) throw ActivityNotFoundException()
            launched += requestCode to input
        }

        fun answer(result: Any?) = dispatchResult(launched.last().first, result)
    }

    private val apps = OtherApps()
    private val picked = mutableListOf<List<Uri>>()
    private val photos = mutableListOf<Pair<String, Boolean>>()

    private var room = true

    /** How many apps were launched when each opening was noted: it comes before its own. */
    private val opening = mutableListOf<Int>()

    private fun attachButton(attached: Int): StateRestorationTester {
        // FileProvider remembers its folders for the process, and every Robolectric test has its own.
        ReflectionHelpers.getStaticField<MutableMap<*, *>>(FileProvider::class.java, "sCache").clear()
        val context = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(context.packageManager).setSystemFeature(PackageManager.FEATURE_CAMERA_ANY, true)
        return StateRestorationTester(compose).apply {
            setContent {
                CompositionLocalProvider(LocalActivityResultRegistryOwner provides apps) {
                    AppTheme {
                        AttachButton(
                            attached,
                            UploadActions(
                                opening = { opening += apps.launched.size },
                                attach = { picked += it },
                                newPhoto = { File(context.cacheDir, "uploads/capture-1/photo.jpg").takeIf { room } },
                                attachPhoto = { path, taken -> photos += path to taken },
                            ),
                        )
                    }
                }
            }
        }
    }

    private fun choose(label: String) {
        compose.onNodeWithContentDescription("Attach a file").performClick()
        compose.onNodeWithText(label).performClick()
        compose.waitForIdle()
    }

    @Test
    fun thePhotoOutlivesTheScreenThatOpenedTheCamera() {
        val screen = attachButton(0)
        choose("Take a photo")
        assertEquals("content", (apps.launched.single().second as Uri).scheme)

        screen.emulateSavedInstanceStateRestore()
        compose.runOnUiThread { apps.answer(true) }

        assertEquals(listOf(true), photos.map { it.second })
        assertTrue(photos.single().first.endsWith("uploads/capture-1/photo.jpg"))

        apps.missing = true
        choose("Take a photo")
        compose.onNodeWithText("No app on this device can do this.").assertIsDisplayed()
        assertEquals("the empty file is let go", listOf(true, false), photos.map { it.second })
    }

    @Test
    fun theCameraAndBothPickersAreNotedAtTheTap() {
        attachButton(0)
        for (label in listOf("Take a photo", "Photos and videos", "Files")) choose(label)
        assertEquals(listOf(0, 1, 2), opening)
        assertEquals(3, apps.launched.size)
    }

    @Test
    fun aDeviceWithoutRoomForAPhotoSaysSo() {
        room = false
        attachButton(0)
        choose("Take a photo")
        compose.onNodeWithText("There is not enough space on the device for a photo.").assertIsDisplayed()
        assertTrue(apps.launched.isEmpty())
    }

    @Test
    fun theGalleryOffersNoMoreThanFits() {
        attachButton(7)
        choose("Photos and videos")
        assertEquals(3, (apps.launched.single().second as PickVisualMediaRequest).maxItems)
        val uri = Uri.parse("content://media/1")
        compose.runOnUiThread { apps.answer(listOf(uri)) }
        assertEquals(listOf(listOf(uri)), picked)
    }

    @Test
    fun theLastFreePlaceOpensThePickerForOne() {
        attachButton(9)
        choose("Photos and videos")
        val uri = Uri.parse("content://media/1")
        // Only the picker for one answers with one.
        compose.runOnUiThread { apps.answer(uri) }
        assertEquals(listOf(listOf(uri)), picked)
    }

    private fun own(status: MessageStatus, invalid: Boolean = false) = FeedItem(
        authorId = "me", clientMsgId = "m1", authorName = "Me", body = "look", createdAt = 1_765_000_000_000L, edited = false, deleted = false,
        deletedByModerator = false, status = status, seq = if (status == MessageStatus.SENT) 1 else null, own = true,
        attachments = listOf(file), filesInvalid = invalid,
    )

    @Test
    fun anEditHidesTheFilesUntilItEnds() {
        show(FeedUi(emptyList(), uploads = listOf(upload(1, UploadState.Uploading(0))), editing = MessageEdit(1, "c1", "me", "m1", "s1", 1, "look", 1, "look")))
        compose.onNodeWithContentDescription("Attach a file").assertDoesNotExist()
        compose.onNodeWithContentDescription("Remove file1.txt").assertDoesNotExist()
        compose.onNodeWithContentDescription("Save").assertIsEnabled()

        ui = ui.copy(editing = null)
        compose.onNodeWithContentDescription("Remove file1.txt").assertIsDisplayed()
    }

    @Test
    fun anUnsentMessageNamesItsFilesAndAsksForNoLink() {
        show(FeedUi(listOf(own(MessageStatus.PENDING))))
        compose.onNodeWithText("pic.png").assertIsDisplayed()
        ui = ui.copy(items = listOf(own(MessageStatus.FAILED)))
        compose.waitForIdle()
        assertEquals(emptyList<String>(), links)

        ui = ui.copy(items = listOf(own(MessageStatus.SENT)))
        compose.waitForIdle()
        assertEquals(listOf(file.fileId), links)
    }

    @Test
    fun aMessageWithRefusedFilesCanOnlyBeDeleted() {
        show(FeedUi(listOf(own(MessageStatus.FAILED, invalid = true))))
        val row = compose.onNodeWithText("The files of this message can no longer be sent.", substring = true)
        row.performClick()
        assertTrue(resent.isEmpty())

        row.performTouchInput { longClick() }
        compose.onNodeWithText("Send again").assertDoesNotExist()
        compose.onNodeWithText("Delete").assertIsDisplayed()
    }
}
