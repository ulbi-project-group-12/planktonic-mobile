package app.mobile

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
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

    private fun link(variant: String) = AttachmentLinkState.Signed(
        SignedAttachmentLink(
            url = "https://objects.example/$variant/original",
            thumbUrl = "https://objects.example/$variant/thumb",
            previewUrl = "https://objects.example/$variant/preview",
            freshUntilElapsedRealtimeMs = Long.MAX_VALUE,
            signIn = 1,
        ),
    )

    private class VariantFetcher(
        private val uri: coil3.Uri,
        private val holdVariant: String?,
    ) : Fetcher {
        override suspend fun fetch(): ImageFetchResult {
            if (holdVariant != null && uri.toString().contains(holdVariant)) {
                CompletableDeferred<Unit>().await()
            }
            return ImageFetchResult(ColorImage(0xFFFF0000.toInt(), 200, 150), false, DataSource.NETWORK)
        }

        class Factory(private val holdVariant: String?) : Fetcher.Factory<coil3.Uri> {
            override fun create(data: coil3.Uri, options: Options, imageLoader: ImageLoader): Fetcher =
                VariantFetcher(data, holdVariant)
        }
    }

    private fun imageLoader(holdVariant: String? = null) {
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<Application>()
        SingletonImageLoader.setUnsafe(
            ImageLoader.Builder(context).components {
                add(VariantFetcher.Factory(holdVariant))
            }.build(),
        )
    }

    private fun show(restoration: StateRestorationTester? = null) {
        linkCalls = 0
        refreshCalls = 0
        editCalls = 0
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
                            refreshLink = { refreshCalls++ },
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

    @Test
    fun aReSignedLinkKeepsTheImageOnScreenWhileItLoads() {
        imageLoader(holdVariant = "v2")
        ui = FeedUi(listOf(message(1, listOf(image))), attachmentLinks = mapOf(image.fileId to link("v1")))
        show()

        fun centrePixel() = compose.onNodeWithContentDescription("pic.png").captureToImage().toPixelMap()
            .let { pixels -> pixels[pixels.width / 2, pixels.height / 2] }
        val before = centrePixel()
        ui = ui.copy(attachmentLinks = mapOf(image.fileId to link("v2")))
        compose.waitForIdle()

        assertEquals(before, centrePixel())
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
}
