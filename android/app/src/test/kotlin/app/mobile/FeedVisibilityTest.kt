package app.mobile

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import app.mobile.data.local.MessageStatus
import app.mobile.ui.feed.ChannelFeed
import app.mobile.ui.feed.FeedItem
import app.mobile.ui.feed.FeedUi
import app.mobile.ui.theme.AppTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Which messages the list reports as seen: those are the ones that get marked read (UL-779). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], application = Application::class)
class FeedVisibilityTest {
    @get:Rule
    val compose = createComposeRule()

    private var items by mutableStateOf(emptyList<FeedItem>())
    private var seen = emptySet<Long>()

    private fun message(seq: Long, body: String = "msg $seq") = FeedItem(
        authorId = "ada", clientMsgId = "m$seq", authorName = "Ada", body = body, createdAt = 1_765_000_000_000L + seq,
        edited = false, deleted = false, deletedByModerator = false, status = MessageStatus.SENT, seq = seq,
    )

    private fun show(messages: List<FeedItem>) {
        items = messages
        compose.setContent {
            AppTheme {
                Box(Modifier.size(400.dp, 600.dp)) {
                    ChannelFeed(
                        FeedUi(items), onLoadOlder = {}, onRefresh = {}, onSend = { true }, onRetry = {},
                        onVisibleSeqs = { seen = it },
                    )
                }
            }
        }
        compose.waitForIdle()
    }

    @Test
    fun aMessageThatArrivesBelowTheEdgeIsSeenOnlyOnceScrolledTo() {
        show((1L..40L).map { message(it) })
        assertEquals(40L, seen.max())

        items = items + message(41)
        compose.waitForIdle()
        assertEquals(40L, seen.max())

        compose.onNode(hasScrollToIndexAction()).performScrollToIndex(0)
        compose.waitForIdle()
        assertEquals(41L, seen.max())
    }

    @Test
    fun aMessageScrolledOutByMoreThanHalfIsNotSeen() {
        show((1L..40L).map { message(it) })
        val height = with(compose.density) { compose.onNodeWithText("msg 40", substring = true).getBoundsInRoot().height.toPx() }

        scrollUp(height * 0.25f)
        assertEquals(40L, seen.max())

        scrollUp(height * 0.5f)
        assertEquals(39L, seen.max())
    }

    private fun scrollUp(pixels: Float) {
        compose.onNode(hasScrollToIndexAction()).performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, pixels) }
        compose.waitForIdle()
    }

    @Test
    fun aMessageTallerThanTheListIsSeenWhenItFillsHalfOfIt() {
        show(listOf(message(1), message(2, body = "line\n".repeat(200))))

        assertTrue(2L in seen)
    }
}
