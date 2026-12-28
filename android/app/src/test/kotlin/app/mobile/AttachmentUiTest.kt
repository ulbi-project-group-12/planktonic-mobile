package app.mobile

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pinch
import androidx.compose.ui.test.swipeRight
import androidx.compose.ui.unit.dp
import app.mobile.data.local.MessageAttachment
import app.mobile.data.local.MessageStatus
import app.mobile.files.AttachmentLinkState
import app.mobile.files.SignedAttachmentLink
import app.mobile.ui.feed.AttachmentActions
import app.mobile.ui.feed.ChannelFeed
import app.mobile.ui.feed.FeedItem
import app.mobile.ui.feed.FeedUi
import app.mobile.ui.feed.attachmentImageBox
import app.mobile.ui.theme.AppTheme
import coil3.ColorImage
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.annotation.DelicateCoilApi
import coil3.decode.DataSource
import coil3.fetch.Fetcher
import coil3.fetch.ImageFetchResult
import coil3.request.Options
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Attachment rows and their full-screen viewer, with a controlled image loader. */
@OptIn(DelicateCoilApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], application = Application::class)
class AttachmentUiTest {
    @get:Rule
    val compose = createComposeRule()

    private val image = MessageAttachment(
        fileId = "00000000-0000-4000-8000-0000000000f1",
        mime = "image/png",
        name = "pic.png",
        size = 10,
        status = "READY",
        width = 200,
        height = 150,
    )
    private var ui by mutableStateOf(FeedUi(emptyList()))
    private var linkCalls = 0
    private var refreshCalls = 0
    private var editCalls = 0

    private fun message(
        seq: Long,
        attachments: List<MessageAttachment> = emptyList(),
        own: Boolean = false,
        deleted: Boolean = false,
    ) = FeedItem(
        authorId = if (own) "me" else "ada",
        clientMsgId = "m$seq",
        authorName = if (own) "Me" else "Ada",
        body = "msg $seq",
        createdAt = 1_765_000_000_000L + seq,
        edited = false,
        deleted = deleted,
        deletedByModerator = false,
        status = MessageStatus.SENT,
        seq = seq,
        own = own,
        attachments = attachments,
    )

    private fun link(variant: String, refreshes: Int = 1, refreshFailed: Boolean = false) = AttachmentLinkState.Signed(
        SignedAttachmentLink(
            url = "https://objects.example/$variant/original",
            thumbUrl = "https://objects.example/$variant/thumb",
            previewUrl = "https://objects.example/$variant/preview",
            freshUntilElapsedRealtimeMs = Long.MAX_VALUE,
            signIn = 1,
        ),
        refreshFailed = refreshFailed,
        refreshes = refreshes,
    )

    private class VariantFetcher(
        private val uri: coil3.Uri,
        private val holdVariant: String?,
        private val release: CompletableDeferred<Unit>,
        private val fails: (String) -> Boolean,
        private val failDelayMs: Long,
        private val fetches: MutableMap<String, Int>,
    ) : Fetcher {
        override suspend fun fetch(): ImageFetchResult {
            val url = uri.toString()
            fetches[url] = (fetches[url] ?: 0) + 1
            if (holdVariant != null && url.contains(holdVariant)) {
                release.await()
            }
            if (fails(url)) {
                if (failDelayMs > 0) kotlinx.coroutines.delay(failDelayMs)
                throw java.io.IOException("storage answered 403")
            }
            return ImageFetchResult(ColorImage(0xFFFF0000.toInt(), 200, 150), false, DataSource.NETWORK)
        }

        class Factory(
            private val holdVariant: String?,
            private val release: CompletableDeferred<Unit>,
            private val fails: (String) -> Boolean,
            private val failDelayMs: Long,
            private val fetches: MutableMap<String, Int>,
        ) : Fetcher.Factory<coil3.Uri> {
            override fun create(data: coil3.Uri, options: Options, imageLoader: ImageLoader): Fetcher =
                VariantFetcher(data, holdVariant, release, fails, failDelayMs, fetches)
        }
    }

    private val fetches = mutableMapOf<String, Int>()

    /** Lets the loads of the held variant go on. */
    private val release = CompletableDeferred<Unit>()

    private fun imageLoader(
        holdVariant: String? = null,
        failVariant: String? = null,
        failDelayMs: Long = 0,
        fails: (String) -> Boolean = { url -> failVariant != null && url.contains(failVariant) },
    ) {
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<Application>()
        SingletonImageLoader.setUnsafe(
            ImageLoader.Builder(context).components {
                add(VariantFetcher.Factory(holdVariant, release, fails, failDelayMs, fetches))
            }.build(),
        )
    }

    /** What a refresh answer brings, as the real repository would write it; tests override. */
    private var refreshResult: (Int) -> Unit = {}
    private var downloadCalls = 0

    private fun show(restoration: StateRestorationTester? = null) {
        linkCalls = 0
        refreshCalls = 0
        editCalls = 0
        downloadCalls = 0
        val content: @Composable () -> Unit = {
            AppTheme {
                Box(Modifier.size(400.dp, 600.dp)) {
                    ChannelFeed(
                        ui,
                        onLoadOlder = {},
                        onRefresh = {},
                        onSend = { true },
                        onRetry = {},
                        actions = app.mobile.ui.feed.MessageActions(onEdit = { editCalls++ }),
                        attachmentActions = AttachmentActions(
                            requestLink = { linkCalls++ },
                            refreshLink = {
                                refreshCalls++
                                refreshResult(refreshCalls)
                            },
                            download = { downloadCalls++ },
                        ),
                    )
                }
            }
        }
        if (restoration == null) compose.setContent(content) else restoration.setContent(content)
        compose.waitForIdle()
    }

    @Test
    fun extremeImageBoxesKeepTheirHeightInsideTheFeedBounds() {
        for ((width, height) in listOf(1 to 16_000, 1 to 100_000, 1 to 1_000_000, 100_000 to 1, 1_000_000 to 1)) {
            val box = attachmentImageBox(width, height)
            val derivedHeight = box.widthDp.toFloat() / box.ratio
            assertTrue("height $derivedHeight for $width x $height", derivedHeight in 1f..320f)
        }
    }

    @Test
    fun theViewerStaysOpenWhenNewMessagesArrive() {
        imageLoader()
        ui = FeedUi((1L..20L).map { message(it) } + message(21, listOf(image)), attachmentLinks = mapOf(image.fileId to link("v1")))
        show()

        compose.onNodeWithContentDescription("pic.png").performClick()
        compose.onNodeWithContentDescription("Zoom in").assertExists()
        ui = ui.copy(items = ui.items!! + (22L..45L).map { message(it) })
        compose.waitForIdle()

        compose.onNodeWithContentDescription("Zoom in").assertExists()
    }

    @Test
    fun theViewerSurvivesStateRestoration() {
        imageLoader()
        val restoration = StateRestorationTester(compose)
        ui = FeedUi(listOf(message(1, listOf(image))), attachmentLinks = mapOf(image.fileId to link("v1")))
        show(restoration)

        compose.onNodeWithContentDescription("pic.png").performClick()
        compose.onNodeWithContentDescription("Zoom in").assertExists()
        restoration.emulateSavedInstanceStateRestore()

        compose.onNodeWithContentDescription("Zoom in").assertExists()
    }

    @Test
    fun aRestoredViewerShowsTheSameImageAfterAnotherOneBecameReady() {
        imageLoader()
        val restoration = StateRestorationTester(compose)
        val earlier = image.copy(fileId = "00000000-0000-4000-8000-0000000000e1", name = "earlier.png", status = "PENDING")
        val links = listOf(image, earlier).associate { it.fileId to link("v1") }
        ui = FeedUi(listOf(message(1, listOf(earlier, image))), attachmentLinks = links)
        show(restoration)
        compose.onNodeWithContentDescription("pic.png").performClick()
        compose.onNodeWithText("pic.png").assertExists()

        ui = ui.copy(items = listOf(message(1, listOf(earlier.copy(status = "READY"), image))))
        compose.waitForIdle()
        restoration.emulateSavedInstanceStateRestore()

        compose.onNodeWithText("pic.png").assertExists()
        compose.onNodeWithText("earlier.png").assertDoesNotExist()
    }

    private fun openImage(name: String) {
        compose.onNode(
            androidx.compose.ui.test.SemanticsMatcher("opens $name") {
                it.config.getOrElseNullable(androidx.compose.ui.semantics.SemanticsActions.OnClick) { null }?.label == "Open image $name"
            },
        ).performClick()
        compose.waitForIdle()
    }

    @Test
    fun aSwipedPageSurvivesRecreation() {
        imageLoader()
        val first = image.copy(fileId = "00000000-0000-4000-8000-0000000000c1", name = "one.png")
        val restoration = StateRestorationTester(compose)
        ui = FeedUi(listOf(message(1, listOf(first, image))), attachmentLinks = listOf(first, image).associate { it.fileId to link("v1") })
        show(restoration)
        openImage("pic.png")
        compose.onNodeWithText("2 of 2").assertExists()
        compose.onNode(androidx.compose.ui.test.hasScrollToIndexAction() and androidx.compose.ui.test.hasAnyAncestor(androidx.compose.ui.test.isDialog()))
            .performTouchInput { swipeRight() }
        compose.waitForIdle()
        compose.onNodeWithText("1 of 2").assertExists()

        restoration.emulateSavedInstanceStateRestore()
        compose.waitForIdle()

        compose.onNodeWithText("1 of 2").assertExists()
    }

    @Test
    fun anImageOpenedAfterTheProcessEndedWithTheViewerOpenIsTheTappedOne() {
        imageLoader()
        fun named(n: Int, name: String) = image.copy(fileId = "00000000-0000-4000-8000-0000000000c$n", name = name)
        val items = listOf(message(1, listOf(named(1, "one.png"), named(2, "two.png"))), message(2, listOf(named(3, "three.png"))))
        val restoration = StateRestorationTester(compose)
        var loaded: () -> Unit = {}
        restoration.setContent {
            // A new composition starts without messages, as the first one of a process does.
            var fresh by androidx.compose.runtime.remember { mutableStateOf(FeedUi(null)) }
            loaded = { fresh = FeedUi(items) }
            AppTheme { ChannelFeed(fresh, onLoadOlder = {}, onRefresh = {}, onSend = { true }, onRetry = {}) }
        }
        compose.runOnIdle { loaded() }
        openImage("two.png")
        compose.onNodeWithText("2 of 2").assertExists()

        restoration.emulateSavedInstanceStateRestore()
        compose.runOnIdle { loaded() }
        compose.waitForIdle()
        compose.onNodeWithText("2 of 2").assertDoesNotExist()

        openImage("three.png")
        compose.onNodeWithText("three.png").assertExists()
        compose.onNodeWithText("two.png").assertDoesNotExist()
    }

    @Test
    fun aRetriedViewerDownloadDoesNotTakeTheLastFailureForItsOwn() {
        imageLoader()
        fun downloads(state: app.mobile.files.AttachmentDownloadState) = mapOf(image.fileId to state)
        ui = FeedUi(
            listOf(message(1, listOf(image))),
            attachmentLinks = mapOf(image.fileId to link("v1")),
            attachmentDownloads = downloads(app.mobile.files.AttachmentDownloadState.Failed()),
        )
        show()
        openImage("pic.png")
        fun tapDownload() {
            compose.onNodeWithContentDescription("Download original").performClick()
            compose.waitForIdle()
        }
        val error = "could not be downloaded"

        // The downloader has not said Loading yet.
        tapDownload()
        assertEquals(1, downloadCalls)
        compose.onNodeWithText(error, substring = true).assertDoesNotExist()
        // This try fails too, so fast that Loading was never seen.
        ui = ui.copy(attachmentDownloads = downloads(app.mobile.files.AttachmentDownloadState.Failed()))
        compose.waitForIdle()
        compose.onNodeWithText(error, substring = true).assertExists()

        tapDownload()
        assertEquals(2, downloadCalls)
        // Still waited for: a file that is gone again by now is asked for once more.
        ui = ui.copy(attachmentDownloads = downloads(app.mobile.files.AttachmentDownloadState.Ready("/no/such/file.png", "pic.png", "image/png")))
        compose.waitForIdle()
        assertEquals(3, downloadCalls)
    }

    @Test
    fun theViewerClosesWhenItsMessageIsDeleted() {
        imageLoader()
        val original = message(1, listOf(image), own = true)
        ui = FeedUi(listOf(original), attachmentLinks = mapOf(image.fileId to link("v1")))
        show()

        compose.onNodeWithContentDescription("pic.png").performClick()
        compose.onNodeWithContentDescription("Zoom in").assertExists()
        ui = ui.copy(items = listOf(original.copy(deleted = true)))
        compose.waitForIdle()

        compose.onNodeWithContentDescription("Zoom in").assertDoesNotExist()
    }

    /** The server refuses the channel (UL-606): neither its rows nor the open image, and no way to ask for more. */
    @Test
    fun nothingShowsOfALostChannel() {
        imageLoader()
        ui = FeedUi(listOf(message(1, listOf(image))), hasMoreBefore = true, attachmentLinks = mapOf(image.fileId to link("v1")))
        show()

        compose.onNodeWithContentDescription("pic.png").performClick()
        compose.onNodeWithContentDescription("Zoom in").assertExists()
        ui = ui.copy(isLost = true, syncFailed = true)
        compose.waitForIdle()

        compose.onNodeWithContentDescription("Zoom in").assertDoesNotExist()
        compose.onNodeWithContentDescription("pic.png").assertDoesNotExist()
        compose.onNodeWithText("msg 1").assertDoesNotExist()
        compose.onNodeWithText("Try again").assertDoesNotExist()
        compose.onNodeWithText("This conversation was not found, or you no longer have access to it.").assertExists()
    }

    @Test
    fun aReSignedLinkKeepsTheImageOnScreenWhileItLoads() {
        imageLoader(holdVariant = "v2")
        ui = FeedUi(listOf(message(1, listOf(image))), attachmentLinks = mapOf(image.fileId to link("v1")))
        show()

        fun centrePixel() = compose.onNodeWithContentDescription("pic.png").captureToImage().toPixelMap()
            .let { pixels -> pixels[pixels.width / 2, pixels.height / 2] }
        val red = Color(0xFFFF0000)
        settle()
        assertEquals("the first image is on screen", red, centrePixel())
        ui = ui.copy(attachmentLinks = mapOf(image.fileId to link("v2")))
        compose.waitForIdle()

        settle()
        assertEquals("the bytes are here already", null, fetches["https://objects.example/v2/thumb"])
        assertEquals(red, centrePixel())
    }

    @Test
    fun aFailedLinkSaysItCouldNotLoadAndTapRetries() {
        imageLoader()
        ui = FeedUi(
            listOf(message(1, listOf(image))),
            attachmentLinks = mapOf(image.fileId to AttachmentLinkState.Failed),
        )
        show()

        compose.onNodeWithText("could not be loaded", substring = true).assertExists().performClick()
        compose.waitForIdle()
        assertTrue(refreshCalls > 0)
    }

    @Test
    fun aLongPressOnAnImageOpensTheMessageMenu() {
        imageLoader()
        ui = FeedUi(
            listOf(message(1, listOf(image), own = true)),
            attachmentLinks = mapOf(image.fileId to link("v1")),
        )
        show()

        compose.onNodeWithContentDescription("pic.png").performTouchInput { longClick(center) }
        compose.waitForIdle()

        compose.onNodeWithText("Edit").assertExists()
    }

    /** Lets real loader threads run alongside the compose clock, as the reviewer's probes did. */
    private fun settle(rounds: Int = 50) {
        repeat(rounds) {
            compose.mainClock.advanceTimeBy(100)
            compose.waitForIdle()
            Thread.sleep(20)
        }
    }

    private fun failingFeedSetup(variant: String = "v0", refreshes: Int = 1, refreshFailed: Boolean = false) {
        ui = FeedUi(
            listOf(message(1, listOf(image))),
            attachmentLinks = mapOf(image.fileId to link(variant, refreshes = refreshes, refreshFailed = refreshFailed)),
        )
    }

    @Test
    fun aBrokenFeedImageAsksOneRefreshThenShowsFailure() {
        imageLoader(failVariant = "/")
        failingFeedSetup()
        refreshResult = { n -> ui = ui.copy(attachmentLinks = mapOf(image.fileId to link("v$n", refreshes = 1 + n))) }
        show()
        settle()

        assertEquals(1, refreshCalls)
        compose.onNodeWithText("could not be loaded", substring = true).assertExists()
    }

    @Test
    fun aSlowlyBrokenFeedImageDoesNotLoopEither() {
        imageLoader(failVariant = "/", failDelayMs = 50)
        failingFeedSetup()
        refreshResult = { n -> ui = ui.copy(attachmentLinks = mapOf(image.fileId to link("v$n", refreshes = 1 + n))) }
        show()
        settle()

        assertEquals(1, refreshCalls)
        compose.onNodeWithText("could not be loaded", substring = true).assertExists()
    }

    @Test
    fun aRefreshWithTheSameUrlStillShowsFailure() {
        imageLoader(failVariant = "/")
        failingFeedSetup()
        refreshResult = { n -> ui = ui.copy(attachmentLinks = mapOf(image.fileId to link("v0", refreshes = 1 + n))) }
        show()
        settle()

        assertEquals(1, refreshCalls)
        compose.onNodeWithText("could not be loaded", substring = true).assertExists()
    }

    /** The refresh brings a new link: v0 becomes v1, then v2 and so on. */
    private fun refreshBringsNewLinks() {
        refreshResult = { n -> ui = ui.copy(attachmentLinks = mapOf(image.fileId to link("v$n", refreshes = 1 + n))) }
    }

    @Test
    fun aRefreshStillOutShowsNoFailureUntilItAnswersWithoutHelp() {
        imageLoader(failVariant = "/")
        failingFeedSetup()
        show()
        settle()

        // The load failed and the new link is on its way: the image may still come.
        assertEquals(1, refreshCalls)
        compose.onNodeWithText("could not be loaded", substring = true).assertDoesNotExist()

        ui = ui.copy(attachmentLinks = mapOf(image.fileId to link("v0", refreshes = 2)))
        settle()

        assertEquals(1, refreshCalls)
        compose.onNodeWithText("could not be loaded", substring = true).assertExists()
    }

    @Test
    fun aNewLinkStillLoadingShowsNoFailure() {
        imageLoader(holdVariant = "v1", failVariant = "v0")
        failingFeedSetup()
        refreshBringsNewLinks()
        show()
        settle()

        assertEquals(1, fetches["https://objects.example/v1/thumb"])
        compose.onNodeWithText("could not be loaded", substring = true).assertDoesNotExist()

        release.complete(Unit)
        settle()
        assertEquals(1, refreshCalls)
        compose.onNodeWithText("could not be loaded", substring = true).assertDoesNotExist()
    }

    @Test
    fun aNewLinkThatFailsAfterAWhileShowsFailure() {
        imageLoader(holdVariant = "v1", failVariant = "/")
        failingFeedSetup()
        refreshBringsNewLinks()
        show()
        settle()
        compose.onNodeWithText("could not be loaded", substring = true).assertDoesNotExist()

        release.complete(Unit)
        settle()

        assertEquals(1, refreshCalls)
        compose.onNodeWithText("could not be loaded", substring = true).assertExists()
    }

    @Test
    fun aNewLinkStillLoadingShowsNoFailureInTheViewer() {
        imageLoader(holdVariant = "v1/preview", failVariant = "v0/preview")
        failingFeedSetup()
        refreshBringsNewLinks()
        show()
        compose.onNodeWithContentDescription("pic.png").performClick()
        settle()

        assertEquals(1, fetches["https://objects.example/v1/preview"])
        compose.onNodeWithText("download the original", substring = true).assertDoesNotExist()

        release.complete(Unit)
        settle()
        assertEquals(1, refreshCalls)
        compose.onNodeWithText("download the original", substring = true).assertDoesNotExist()
    }

    @Test
    fun aSuccessfulLoadGivesTheImageANewBudget() {
        imageLoader(fails = { url -> "v0" in url || "expired" in url })
        failingFeedSetup()
        refreshBringsNewLinks()
        show()
        settle()
        assertEquals(1, refreshCalls)
        compose.onNodeWithText("could not be loaded", substring = true).assertDoesNotExist()

        // Loaded once since, so a later link that fails may ask for one re-sign again.
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<Application>()
        SingletonImageLoader.get(context).memoryCache?.clear()
        ui = ui.copy(attachmentLinks = mapOf(image.fileId to link("expired", refreshes = 3)))
        settle()

        assertEquals(2, refreshCalls)
        compose.onNodeWithText("could not be loaded", substring = true).assertDoesNotExist()
    }

    @Test
    fun aFailedRefreshShowsFailureAndTapRetriesOnceMore() {
        imageLoader(failVariant = "/")
        failingFeedSetup(refreshFailed = true)
        refreshResult = { n -> ui = ui.copy(attachmentLinks = mapOf(image.fileId to link("v$n", refreshes = 1 + n, refreshFailed = true))) }
        show()
        settle()

        // The refresh budget is already used: the failure shows without any further sign request.
        assertEquals(0, refreshCalls)
        compose.onNodeWithText("could not be loaded", substring = true).assertExists().performClick()
        settle()

        assertEquals(1, refreshCalls)
        compose.onNodeWithText("could not be loaded", substring = true).assertExists()
    }

    @Test
    fun aReSignedLinkAfterReconnectIsTriedOnceWithoutNewBudget() {
        imageLoader(failVariant = "/")
        failingFeedSetup()
        refreshResult = { n -> ui = ui.copy(attachmentLinks = mapOf(image.fileId to link("v$n", refreshes = 1 + n))) }
        show()
        settle()
        assertEquals(1, refreshCalls)

        // A reconnect re-signs the link: one new load is allowed, but it must not ask again.
        ui = ui.copy(attachmentLinks = mapOf(image.fileId to link("reconnect", refreshes = 3)))
        settle()

        assertEquals(1, fetches["https://objects.example/reconnect/thumb"] ?: 0)
        assertEquals(1, refreshCalls)
        compose.onNodeWithText("could not be loaded", substring = true).assertExists()
    }

    /** The feed uses the thumb (small box at the test density), the viewer the preview: fail that only. */
    private fun openViewerWithBrokenPreview() {
        imageLoader(failVariant = "preview")
        failingFeedSetup()
        show()
        compose.onNodeWithContentDescription("pic.png").performClick()
        compose.waitForIdle()
    }

    @Test
    fun aBrokenViewerImageAsksOneRefreshThenShowsFailure() {
        refreshResult = { n -> ui = ui.copy(attachmentLinks = mapOf(image.fileId to link("v$n", refreshes = 1 + n))) }
        openViewerWithBrokenPreview()
        settle()

        assertEquals(1, refreshCalls)
        compose.onNodeWithText("download the original", substring = true).assertExists()
    }

    @Test
    fun aViewerRefreshWithTheSameUrlStillShowsFailure() {
        refreshResult = { n -> ui = ui.copy(attachmentLinks = mapOf(image.fileId to link("v0", refreshes = 1 + n))) }
        openViewerWithBrokenPreview()
        settle()

        assertEquals(1, refreshCalls)
        compose.onNodeWithText("download the original", substring = true).assertExists()
    }

    @Test
    fun aViewerFailureRetriedByTapAsksOnceMore() {
        imageLoader(failVariant = "preview")
        failingFeedSetup(refreshFailed = true)
        refreshResult = { n -> ui = ui.copy(attachmentLinks = mapOf(image.fileId to link("v$n", refreshes = 1 + n, refreshFailed = true))) }
        show()
        compose.onNodeWithContentDescription("pic.png").performClick()
        settle()

        assertEquals(0, refreshCalls)
        compose.onNodeWithText("download the original", substring = true).assertExists()
        compose.onNodeWithText("Try again").performClick()
        settle()

        assertEquals(1, refreshCalls)
        compose.onNodeWithText("download the original", substring = true).assertExists()
    }

    @Test
    fun aLongPressOnAnImageWithoutAMenuIsNotOffered() {
        imageLoader()
        ui = FeedUi(
            listOf(message(1, listOf(image), own = false)),
            attachmentLinks = mapOf(image.fileId to link("v1")),
        )
        show()

        val config = compose.onNodeWithContentDescription("pic.png").fetchSemanticsNode().config
        assertTrue(
            "an empty long-click action must not be offered to TalkBack",
            config.none { it.key == androidx.compose.ui.semantics.SemanticsActions.OnLongClick },
        )
    }

    @Test
    fun aLongPressOnAnImageWithAMenuIsLabelled() {
        imageLoader()
        ui = FeedUi(
            listOf(message(1, listOf(image), own = true)),
            attachmentLinks = mapOf(image.fileId to link("v1")),
        )
        show()

        val config = compose.onNodeWithContentDescription("pic.png").fetchSemanticsNode().config
        val action = config.firstOrNull { it.key == androidx.compose.ui.semantics.SemanticsActions.OnLongClick }
            ?.value as? androidx.compose.ui.semantics.AccessibilityAction<*>
        assertTrue("the long press opens the message menu here, so it is offered", action != null)
        assertTrue("and TalkBack can say what it does", !action?.label.isNullOrEmpty())
    }

    @Test
    fun aViewerFileThatVanishedFromTheCacheDownloadsAgain() {
        imageLoader()
        ui = FeedUi(
            listOf(message(1, listOf(image))),
            attachmentLinks = mapOf(image.fileId to link("v0")),
            attachmentDownloads = mapOf(
                image.fileId to app.mobile.files.AttachmentDownloadState.Ready("/no/such/file.png", "pic.png", "image/png"),
            ),
        )
        show()
        compose.onNodeWithContentDescription("pic.png").performClick()
        compose.waitForIdle()

        compose.onNodeWithContentDescription("Download original").performClick()
        compose.waitForIdle()

        assertTrue("an evicted file is downloaded again rather than opened as a hole", downloadCalls > 0)
    }

    @Test
    fun theImageCacheKeyCarriesTheSignInNumber() {
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<Application>()
        val signed = (link("v0") as AttachmentLinkState.Signed).link
        val first = app.mobile.ui.feed.attachmentImageRequest(context, image, signed, "https://objects.example/x", "thumb")
        val second = app.mobile.ui.feed.attachmentImageRequest(context, image, signed.copy(signIn = 2), "https://objects.example/x", "thumb")

        org.junit.Assert.assertNotEquals(first.memoryCacheKey, second.memoryCacheKey)
        org.junit.Assert.assertNotEquals(first.diskCacheKey, second.diskCacheKey)
    }

    @Test
    fun imageLabelsCarryTheSanitisedName() {
        imageLoader()
        val tricky = image.copy(name = "pi\u202Ec.png")
        ui = FeedUi(listOf(message(1, listOf(tricky))), attachmentLinks = mapOf(image.fileId to link("v0")))
        show()

        compose.onNodeWithContentDescription("pi_c.png").assertExists().performClick()
        settle()

        // The viewer caption shows the same cleaned name, never the raw one with its control character.
        compose.onNodeWithText("pi_c.png").assertExists()
        compose.onNodeWithText("pi\u202Ec.png").assertDoesNotExist()
    }

    @Test
    fun aLongPressOnAFileCardOpensTheMessageMenu() {
        val document = MessageAttachment(
            fileId = "00000000-0000-4000-8000-0000000000f2",
            mime = "application/pdf",
            name = "doc.pdf",
            size = 10,
            status = "READY",
        )
        ui = FeedUi(listOf(message(1, listOf(document), own = true)))
        show()

        compose.onNodeWithText("doc.pdf").performTouchInput { longClick(center) }
        compose.waitForIdle()

        compose.onNodeWithText("Edit").assertExists()
    }

    private val document = MessageAttachment(
        fileId = "00000000-0000-4000-8000-0000000000f3",
        mime = "application/pdf",
        name = "report.pdf",
        size = 10,
        status = "READY",
    )

    private val application get() = androidx.test.core.app.ApplicationProvider.getApplicationContext<Application>()

    /** The action of the last started activity; asking takes it off the list. */
    private fun startedAction() = org.robolectric.Shadows.shadowOf(application).nextStartedActivity?.action

    /** [tap] asks for [file], whose copy is gone; the answer comes without Loading ever being seen, and once more. */
    private fun opensEveryAnswer(file: MessageAttachment, tap: () -> Unit) {
        // FileProvider remembers its folders for the process, and every Robolectric test has its own.
        org.robolectric.util.ReflectionHelpers.getStaticField<MutableMap<*, *>>(androidx.core.content.FileProvider::class.java, "sCache").clear()
        val copy = java.io.File(application.cacheDir, "attachments/1/${file.fileId}/${file.name}")
        copy.parentFile!!.mkdirs()
        copy.delete()
        fun answer() {
            ui = ui.copy(attachmentDownloads = mapOf(file.fileId to app.mobile.files.AttachmentDownloadState.Ready(copy.path, file.name, file.mime)))
            compose.waitForIdle()
        }
        answer()
        while (startedAction() != null) Unit

        tap()
        compose.waitForIdle()
        assertEquals(1, downloadCalls)
        assertEquals("the last answer is not this one's", null, startedAction())
        copy.writeText("bytes")
        answer()
        assertEquals(android.content.Intent.ACTION_VIEW, startedAction())

        // The copy is there: asked for all the same, so that the clean-up knows it is in use.
        tap()
        compose.waitForIdle()
        assertEquals(2, downloadCalls)
        assertEquals(null, startedAction())
        answer()
        assertEquals(android.content.Intent.ACTION_VIEW, startedAction())
    }

    @Test
    fun aFileCardOpensAnAnswerEqualToTheLastOne() {
        ui = FeedUi(listOf(message(1, listOf(document))))
        show()
        opensEveryAnswer(document) {
            compose.onNodeWithText("report.pdf").performClick()
        }
    }

    @Test
    fun theViewerOpensAnAnswerEqualToTheLastOne() {
        imageLoader()
        ui = FeedUi(listOf(message(1, listOf(image))), attachmentLinks = mapOf(image.fileId to link("v1")))
        show()
        openImage("pic.png")
        opensEveryAnswer(image) {
            compose.onNodeWithContentDescription("Download original").performClick()
        }
    }

    @Test
    fun aRetryLoadsTheSameLinkAgain() {
        var broken = true
        imageLoader(fails = { broken })
        failingFeedSetup()
        refreshResult = { n -> ui = ui.copy(attachmentLinks = mapOf(image.fileId to link("v0", refreshes = 1 + n))) }
        show()
        settle()
        assertEquals(1, fetches["https://objects.example/v0/thumb"])

        // Still broken: tried once, and it says so again.
        compose.onNodeWithText("could not be loaded", substring = true).performClick()
        settle()
        assertEquals(2, fetches["https://objects.example/v0/thumb"])
        assertEquals(2, refreshCalls)

        broken = false
        compose.onNodeWithText("could not be loaded", substring = true).performClick()
        settle()
        assertEquals(3, fetches["https://objects.example/v0/thumb"])
        compose.onNodeWithText("could not be loaded", substring = true).assertDoesNotExist()
    }

    @Test
    fun aRetryInTheViewerLoadsTheSameLinkAgain() {
        var broken = true
        imageLoader(fails = { url -> broken && "preview" in url })
        failingFeedSetup()
        refreshResult = { n -> ui = ui.copy(attachmentLinks = mapOf(image.fileId to link("v0", refreshes = 1 + n))) }
        show()
        openImage("pic.png")
        settle()
        assertEquals(1, fetches["https://objects.example/v0/preview"])

        broken = false
        compose.onNodeWithText("Try again").performClick()
        settle()

        assertEquals(2, fetches["https://objects.example/v0/preview"])
        compose.onNodeWithText("download the original", substring = true).assertDoesNotExist()
    }

    private fun viewerImage() = compose.onNode(
        androidx.compose.ui.test.hasContentDescription("pic.png") and
            androidx.compose.ui.test.hasAnyAncestor(androidx.compose.ui.test.isDialog()),
    )

    private fun openWideImage(known: Boolean = true) {
        imageLoader()
        val shown = if (known) image else image.copy(width = null, height = null)
        ui = FeedUi(listOf(message(1, listOf(shown))), attachmentLinks = mapOf(image.fileId to link("v1")))
        show()
        openImage("pic.png")
        settle(10)
    }

    @Test
    fun aDoubleTapZoomsTheTouchedPlaceAndBack() {
        openWideImage()
        val screen = compose.onNode(androidx.compose.ui.test.isDialog())
        val before = viewerImage().fetchSemanticsNode().positionInRoot
        val width = viewerImage().fetchSemanticsNode().size.width

        screen.performTouchInput { doubleClick(androidx.compose.ui.geometry.Offset(width * 0.25f, centerY)) }
        compose.waitForIdle()

        compose.onNodeWithText("200%").assertExists()
        // At 2x around x the left edge goes left by x.
        assertEquals(before.x - width * 0.25f, viewerImage().fetchSemanticsNode().positionInRoot.x, 2f)

        screen.performTouchInput { doubleClick(center) }
        compose.waitForIdle()
        compose.onNodeWithText("100%").assertExists()
        assertEquals(before, viewerImage().fetchSemanticsNode().positionInRoot)
    }

    @Test
    fun aPinchZoomsAroundTheFingers() {
        openWideImage()
        val screen = compose.onNode(androidx.compose.ui.test.isDialog())
        val before = viewerImage().fetchSemanticsNode().positionInRoot
        val width = viewerImage().fetchSemanticsNode().size.width
        val x = width * 0.25f

        screen.performTouchInput {
            pinch(
                start0 = androidx.compose.ui.geometry.Offset(x, centerY - 20f),
                end0 = androidx.compose.ui.geometry.Offset(x, centerY - 40f),
                start1 = androidx.compose.ui.geometry.Offset(x, centerY + 20f),
                end1 = androidx.compose.ui.geometry.Offset(x, centerY + 40f),
            )
        }
        compose.waitForIdle()

        compose.onNodeWithText("200%").assertExists()
        assertEquals(before.x - x, viewerImage().fetchSemanticsNode().positionInRoot.x, 2f)
    }

    @Test
    fun anImageOfUnknownSizeKeepsToItsEdgesOnceItIsLoaded() {
        openWideImage(known = false)
        val screen = compose.onNode(androidx.compose.ui.test.isDialog())
        val size = viewerImage().fetchSemanticsNode().size
        val before = viewerImage().fetchSemanticsNode().positionInRoot

        screen.performTouchInput { doubleClick(androidx.compose.ui.geometry.Offset(centerX, height * 0.9f)) }
        compose.waitForIdle()

        // 4:3, so at 2x it is at most this much higher than the screen, on each side.
        val over = maxOf(0f, (size.width * 0.75f * 2 - size.height) / 2)
        compose.onNodeWithText("200%").assertExists()
        assertEquals(before.y - size.height / 2f - over, viewerImage().fetchSemanticsNode().positionInRoot.y, 2f)
    }
}
